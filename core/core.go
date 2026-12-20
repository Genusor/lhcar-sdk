package core

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"math"
	"net"
	"sync"
	"time"
)

var initPackets = []string{"00", "cc5a0105020107", "cc5a0205020104", "cc5a0305020105"}

// Packet returns a command in the default (slow) speed mode.
func Packet(direction string) []byte {
	return PacketWithSpeedMode(direction, false)
}

// PacketWithSpeedMode encodes the hardware speed flag; axes are unchanged.
func PacketWithSpeedMode(direction string, fast bool) []byte {
	p := []byte{0x7d, 0x9b, 0x9b, 0x9b, 0x1b, 0x1b, 0, 0x82}
	switch direction {
	case "forward":
		p[2] = 0xe2
	case "backward":
		p[2] = 0x52
	case "left":
		p[1] = 0x13
	case "right":
		p[1] = 0xe0
	}
	setSpeedFlag(p, fast)
	return p
}

// setSpeedFlag sets wire byte 4 and recomputes the checksum.
func setSpeedFlag(p []byte, fast bool) {
	p[4] = 0x1b
	if fast {
		p[4] = 0x1a
	}
	p[6] = 0
	for _, b := range p[1:6] {
		p[6] ^= b
	}
}

// AxesPacket maps normalized axes to the observed wire endpoints.
// Intermediate values and simultaneous axes are experimental on hardware.
func AxesPacket(steering, throttle float64) []byte {
	return AxesPacketWithSpeedMode(steering, throttle, false)
}

// AxesPacketWithSpeedMode maps axes as usual and sets the hardware speed flag.
func AxesPacketWithSpeedMode(steering, throttle float64, fast bool) []byte {
	p := PacketWithSpeedMode("neutral", fast)
	axis := func(v float64, low, high int) byte {
		if math.IsNaN(v) || math.IsInf(v, 0) {
			v = 0
		}
		v = math.Max(-1, math.Min(1, v))
		span := float64(high - 128)
		if v < 0 {
			span = float64(128 - low)
		}
		return byte(math.Round(128+v*span)) ^ 0x1b
	}
	p[1] = axis(steering, 0x08, 0xfb)
	p[2] = axis(throttle, 0x49, 0xf9)
	setSpeedFlag(p, fast)
	return p
}

type partial struct {
	parts      map[int][]byte
	last, size int
}
type Assembler struct {
	active                                                                                                                                bool
	newest                                                                                                                                byte
	lastPacket                                                                                                                            time.Time
	slots                                                                                                                                 map[byte]*partial
	finished                                                                                                                              map[byte]bool
	published                                                                                                                             bool
	publishedID                                                                                                                           byte
	Dropped, Duplicates, Late                                                                                                             uint64
	IncompleteFrames, MissingFragments, UnknownTailFrames, InvalidJPEG, OversizeFrames, InvalidPackets, SkippedFrameIDs, SupersededFrames uint64
}

// discard counts only known missing indices; without a final fragment the tail is unknown.
func (a *Assembler) discard(f *partial) {
	a.Dropped++
	a.IncompleteFrames++
	end := f.last
	if end == 0 {
		a.UnknownTailFrames++
		for n := range f.parts {
			if n > end {
				end = n
			}
		}
	}
	for n := 1; n <= end; n++ {
		if _, ok := f.parts[n]; !ok {
			a.MissingFragments++
		}
	}
}

func (a *Assembler) Push(p []byte) []byte {
	if len(p) < 4 || p[1] > 1 {
		a.InvalidPackets++
		return nil
	}
	n := int(binary.LittleEndian.Uint16(p[2:4]))
	if n < 1 || n > 1024 {
		a.InvalidPackets++
		return nil
	}
	now := time.Now()
	id := p[0]
	if !a.active || now.Sub(a.lastPacket) > time.Second {
		for _, f := range a.slots {
			a.discard(f)
		}
		a.active = true
		a.newest = id
		a.slots = make(map[byte]*partial)
		a.finished = make(map[byte]bool)
		a.published = false
	}
	a.lastPacket = now
	if d := int8(id - a.newest); d > 0 {
		if d > 1 {
			a.SkippedFrameIDs += uint64(d - 1)
		}
		a.newest = id
	}
	for k := range a.slots {
		if uint8(a.newest-k) >= 4 {
			a.discard(a.slots[k])
			delete(a.slots, k)
		}
	}
	for k := range a.finished {
		if uint8(a.newest-k) >= 4 {
			delete(a.finished, k)
		}
	}
	if uint8(a.newest-id) >= 4 {
		a.Late++
		return nil
	}
	if a.finished[id] {
		a.Duplicates++
		return nil
	}
	f := a.slots[id]
	if f == nil {
		f = &partial{parts: make(map[int][]byte)}
		a.slots[id] = f
	}
	if _, ok := f.parts[n]; ok {
		a.Duplicates++
		return nil
	}
	q := bytes.Clone(p[4:])
	if len(q) > 0 {
		q[((3<<uint(p[2]%16))+27)%len(q)] ^= 27
	}
	f.parts[n] = q
	f.size += len(q)
	if p[1] == 1 {
		f.last = n
	}
	if f.size > 2*1024*1024 {
		a.OversizeFrames++
		delete(a.slots, id)
		a.finished[id] = true
		a.Dropped++
		return nil
	}
	if f.last == 0 || len(f.parts) < f.last {
		return nil
	}
	for i := 1; i <= f.last; i++ {
		if _, ok := f.parts[i]; !ok {
			return nil
		}
	}
	out := make([]byte, 0, f.size)
	for i := 1; i <= f.last; i++ {
		out = append(out, f.parts[i]...)
	}
	delete(a.slots, id)
	a.finished[id] = true
	end := bytes.LastIndex(out, []byte{255, 217})
	if !bytes.HasPrefix(out, []byte{255, 216}) || end < 2 {
		a.InvalidJPEG++
		a.Dropped++
		return nil
	}
	if a.published && int8(id-a.publishedID) <= 0 {
		a.SupersededFrames++
		a.Late++
		return nil
	}
	a.published = true
	a.publishedID = id
	return out[:end+2]
}

type Stats struct {
	// FastMode is the requested wire mode, not feedback from the car.
	FastMode bool

	ControlError, LastControlError         string
	ControlErrors                          uint64
	LastControlSuccess, LastControlFailure time.Time
	ControlReady                           bool

	Frames, Dropped, Packets, Bytes                                                                                                       uint64
	LastFrame                                                                                                                             time.Time
	Error                                                                                                                                 string
	Armed                                                                                                                                 bool
	VideoBlocked                                                                                                                          bool
	Duplicates, Late                                                                                                                      uint64
	BufferError                                                                                                                           string
	MaxFrameGapMs                                                                                                                         int64
	FrameAgeMs                                                                                                                            int64
	IncompleteFrames, MissingFragments, UnknownTailFrames, InvalidJPEG, OversizeFrames, InvalidPackets, SkippedFrameIDs, SupersededFrames uint64
}
type Client struct {
	mu                 sync.Mutex
	frame              []byte
	stats              Stats
	direction          string
	steering, throttle float64
	analog             bool
	deadline           time.Time
	cancel             context.CancelFunc
	done               chan struct{}
	running            bool
	videoOnly          bool
}

func New() *Client { return &Client{} }
func (c *Client) Snapshot() ([]byte, Stats) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return bytes.Clone(c.frame), c.stats
}
func (c *Client) Statistics() Stats {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.stats
	s.FrameAgeMs = -1
	if !s.LastFrame.IsZero() {
		s.FrameAgeMs = time.Since(s.LastFrame).Milliseconds()
	}
	return s
}
func (c *Client) gate(now time.Time) {
	if !c.stats.Armed {
		return
	}
	age := now.Sub(c.stats.LastFrame)
	if age > 500*time.Millisecond {
		c.stats.VideoBlocked = true
		c.direction = "neutral"
		c.steering, c.throttle = 0, 0
		c.deadline = time.Time{}
		c.stats.Error = "Video stale: return sticks to neutral"
	}
	if age > 2*time.Second {
		c.stats.Armed = false
		c.stats.Error = "Video watchdog: frame timeout"
	}
}
func (c *Client) accept(neutral bool) bool {
	c.gate(time.Now())
	if !c.stats.Armed {
		return false
	}
	if c.stats.VideoBlocked {
		if neutral && time.Since(c.stats.LastFrame) <= 500*time.Millisecond {
			c.stats.VideoBlocked = false
			c.stats.Error = ""
		}
		return false
	}
	return true
}
func (c *Client) Arm(on bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.stats.Armed = on && c.stats.ControlReady && !c.videoOnly && c.running && !c.stats.LastFrame.IsZero() && time.Since(c.stats.LastFrame) <= 500*time.Millisecond
	c.stats.VideoBlocked = false
	c.direction = "neutral"
	c.analog = false
	c.steering, c.throttle = 0, 0
	c.deadline = time.Time{}
	if c.stats.Armed {
		c.stats.Error = ""
		c.deadline = time.Now().Add(250 * time.Millisecond)
	}
}

// SetSpeedMode changes the hardware speed flag. A change disarms control,
// clears pending motion and requires a fresh Arm(true). The same mode is a
// no-op. Slow is the default for a new Client; selection survives Start/Stop.
func (c *Client) SetSpeedMode(fast bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.stats.FastMode == fast {
		return
	}
	c.stats.FastMode = fast
	c.stats.Armed = false
	c.stats.VideoBlocked = false
	c.direction = "neutral"
	c.analog = false
	c.steering, c.throttle = 0, 0
	c.deadline = time.Time{}
}

// controlPacket must be called with mu held.
func (c *Client) controlPacket(now time.Time) []byte {
	c.gate(now)
	if !c.stats.Armed || c.stats.VideoBlocked || !now.Before(c.deadline) {
		return PacketWithSpeedMode("neutral", c.stats.FastMode)
	}
	if c.analog {
		return AxesPacketWithSpeedMode(c.steering, c.throttle, c.stats.FastMode)
	}
	return PacketWithSpeedMode(c.direction, c.stats.FastMode)
}

func (c *Client) Drive(d string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	switch d {
	case "forward", "backward", "left", "right", "neutral":
	default:
		d = "neutral"
	}
	if c.accept(d == "neutral") {
		c.direction = d
		c.analog = false
		c.deadline = time.Now().Add(250 * time.Millisecond)
	}
}

// DriveAxes refreshes the same watchdog as Drive. Values are in [-1,1].
func (c *Client) DriveAxes(steering, throttle float64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.accept(steering == 0 && throttle == 0) {
		c.analog = true
		c.steering = steering
		c.throttle = throttle
		c.deadline = time.Now().Add(250 * time.Millisecond)
	}
}
func (c *Client) Start(host, source string) error          { return c.start(host, source, false, 0) }
func (c *Client) StartVideoOnly(host, source string) error { return c.start(host, source, true, 0) }
func (c *Client) StartOnNetwork(host, source string, videoOnly bool, handle int64) error {
	return c.start(host, source, videoOnly, handle)
}
func (c *Client) start(host, source string, videoOnly bool, handle int64) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.running {
		return fmt.Errorf("already running")
	}
	var local *net.UDPAddr
	if source != "" {
		ip := net.ParseIP(source)
		if ip == nil {
			return fmt.Errorf("invalid source IP")
		}
		local = &net.UDPAddr{IP: ip}
	}
	dial := func(port int) (*net.UDPConn, error) {
		r, e := net.ResolveUDPAddr("udp4", net.JoinHostPort(host, fmt.Sprint(port)))
		if e != nil {
			return nil, e
		}
		if handle == 0 {
			return net.DialUDP("udp4", local, r)
		}
		d := net.Dialer{LocalAddr: local, Control: networkControl(handle)}
		conn, err := d.Dial("udp4", r.String())
		if err != nil {
			return nil, err
		}
		return conn.(*net.UDPConn), nil
	}
	var ctrl *net.UDPConn
	if !videoOnly {
		var e error
		ctrl, e = dial(7080)
		if e != nil {
			return e
		}
	}
	video, e := dial(7070)
	if e != nil {
		if ctrl != nil {
			ctrl.Close()
		}
		return e
	}
	bufferErr := video.SetReadBuffer(4 * 1024 * 1024)
	ctx, cancel := context.WithCancel(context.Background())
	c.cancel = cancel
	c.done = make(chan struct{})
	c.running = true
	c.videoOnly = videoOnly
	c.stats = Stats{FastMode: c.stats.FastMode}
	if bufferErr != nil {
		c.stats.BufferError = bufferErr.Error()
	}
	c.frame = nil
	c.stats.VideoBlocked = false
	c.direction = "neutral"
	c.analog = false
	c.steering, c.throttle = 0, 0
	c.deadline = time.Time{}
	go c.run(ctx, ctrl, video, c.done)
	return nil
}
func (c *Client) Stop() {
	c.mu.Lock()
	cancel, done := c.cancel, c.done
	c.mu.Unlock()
	if cancel != nil {
		cancel()
		<-done
	}
}
func (c *Client) run(ctx context.Context, ctrl, video *net.UDPConn, done chan struct{}) {
	defer close(done)
	defer func() { c.mu.Lock(); c.running = false; c.stats.Armed = false; c.mu.Unlock() }()
	if ctrl != nil {
		defer ctrl.Close()
	}
	defer video.Close()
	defer video.Write([]byte{0x20, 0x37})
	defer func() {
		if ctrl == nil {
			return
		}
		for i := 0; i < 5; i++ {
			ctrl.SetWriteDeadline(time.Now().Add(50 * time.Millisecond))
			c.mu.Lock()
			ctrl.Write(PacketWithSpeedMode("neutral", c.stats.FastMode))
			c.mu.Unlock()
			time.Sleep(70 * time.Millisecond)
		}
	}()
	if ctrl != nil {
		for _, s := range initPackets {
			p, _ := hex.DecodeString(s)
			ctrl.Write(p)
			time.Sleep(50 * time.Millisecond)
		}
	}
	video.Write([]byte{0x20, 0x36, 1})
	var wg sync.WaitGroup
	if ctrl != nil {
		wg.Add(1)
		go func() {
			defer wg.Done()
			t := time.NewTicker(70 * time.Millisecond)
			defer t.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-t.C:
					c.mu.Lock()
					packet := c.controlPacket(time.Now())

					ctrl.SetWriteDeadline(time.Now().Add(50 * time.Millisecond))
					_, e := ctrl.Write(packet)
					if e != nil {
						c.stats.ControlError = e.Error()
						c.stats.LastControlError = e.Error()
						c.stats.ControlErrors++
						c.stats.LastControlFailure = time.Now()
						c.stats.ControlReady = false
						c.stats.Armed = false
						c.direction = "neutral"
						c.steering, c.throttle = 0, 0
						c.deadline = time.Time{}
					} else {
						c.stats.ControlError = ""
						c.stats.LastControlSuccess = time.Now()
						c.stats.ControlReady = true
					}
					c.mu.Unlock()
				}
			}
		}()
	}
	defer wg.Wait()
	a := Assembler{}
	buf := make([]byte, 65535)
	for ctx.Err() == nil {
		video.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		n, e := video.Read(buf)
		if e != nil {
			c.mu.Lock()
			c.gate(time.Now())
			if !c.stats.Armed && c.stats.Error == "" {
				c.stats.Error = e.Error()
			}
			c.mu.Unlock()
			if ctx.Err() == nil {
				video.Write([]byte{0x20, 0x36, 1})
				select {
				case <-ctx.Done():
				case <-time.After(200 * time.Millisecond):
				}
			}
			continue
		}
		f := a.Push(buf[:n])
		c.mu.Lock()
		c.stats.Packets++
		c.stats.Bytes += uint64(n)
		c.stats.Dropped = a.Dropped
		c.stats.Duplicates = a.Duplicates
		c.stats.Late = a.Late
		c.stats.IncompleteFrames = a.IncompleteFrames
		c.stats.MissingFragments = a.MissingFragments
		c.stats.UnknownTailFrames = a.UnknownTailFrames
		c.stats.InvalidJPEG = a.InvalidJPEG
		c.stats.OversizeFrames = a.OversizeFrames
		c.stats.InvalidPackets = a.InvalidPackets
		c.stats.SkippedFrameIDs = a.SkippedFrameIDs
		c.stats.SupersededFrames = a.SupersededFrames
		if f != nil {
			c.frame = f
			c.stats.Frames++
			now := time.Now()
			if !c.stats.LastFrame.IsZero() {
				gap := now.Sub(c.stats.LastFrame).Milliseconds()
				if gap > c.stats.MaxFrameGapMs {
					c.stats.MaxFrameGapMs = gap
				}
			}
			c.stats.LastFrame = now
			if !c.stats.Armed {
				c.stats.Error = ""
			}
		}
		c.mu.Unlock()
	}
}
