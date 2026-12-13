package core

import (
	"bytes"
	"encoding/hex"
	"testing"
	"time"
)

func TestPackets(t *testing.T) {
	for d, h := range map[string]string{"neutral": "7d9b9b9b1b1b9b82", "forward": "7d9be29b1b1be282", "backward": "7d9b529b1b1b5282", "left": "7d139b9b1b1b1382", "right": "7de09b9b1b1be082"} {
		if hex.EncodeToString(Packet(d)) != h {
			t.Fatal(d)
		}
	}
}
func TestAssembler(t *testing.T) {
	a := Assembler{}
	p := []byte{1, 1, 1, 0, 255, 216, 42, 255, 217}
	p[4+33%5] ^= 27
	if !bytes.Equal(a.Push(p), []byte{255, 216, 42, 255, 217}) {
		t.Fatal("decode")
	}
}

func TestAxes(t *testing.T) {
	for _, v := range []struct {
		x, y float64
		d    string
	}{{0, 0, "neutral"}, {-1, 0, "left"}, {1, 0, "right"}, {0, 1, "forward"}, {0, -1, "backward"}} {
		if !bytes.Equal(AxesPacket(v.x, v.y), Packet(v.d)) {
			t.Fatal(v)
		}
	}
	p := AxesPacket(.5, .5)
	if p[1] == 0x9b || p[2] == 0x9b || p[6] != p[1]^p[2]^p[3]^p[4]^p[5] {
		t.Fatal(p)
	}
}

func TestVideoOnlyCannotArm(t *testing.T) {
	c := New()
	c.running = true
	c.videoOnly = true
	c.stats.LastFrame = time.Now()
	c.Arm(true)
	c.DriveAxes(1, 1)
	if c.stats.Armed || c.throttle != 0 {
		t.Fatal("video-only accepted control")
	}
}

func fragment(id, final, index byte, data []byte) []byte {
	p := append([]byte{id, final, index, 0}, data...)
	if len(data) > 0 {
		p[4+((3<<uint(index%16))+27)%len(data)] ^= 27
	}
	return p
}
func TestInterleaved(t *testing.T) {
	a := Assembler{}
	a.Push(fragment(255, 0, 1, []byte{255, 216}))
	a.Push(fragment(0, 0, 1, []byte{255, 216}))
	if !bytes.Equal(a.Push(fragment(255, 1, 2, []byte{42, 255, 217})), []byte{255, 216, 42, 255, 217}) {
		t.Fatal("interleaved")
	}
	if a.Push(fragment(0, 1, 2, []byte{255, 217})) == nil {
		t.Fatal("wrap")
	}
}
func TestVideoGate(t *testing.T) {
	c := New()
	c.running = true
	c.stats.ControlReady = true
	c.stats.LastFrame = time.Now()
	c.Arm(true)
	c.stats.LastFrame = time.Now().Add(-time.Second)
	c.DriveAxes(1, 1)
	if !c.stats.Armed || !c.stats.VideoBlocked || c.throttle != 0 {
		t.Fatal("stale")
	}
	c.stats.LastFrame = time.Now()
	c.DriveAxes(1, 1)
	if !c.stats.VideoBlocked {
		t.Fatal("held")
	}
	c.DriveAxes(0, 0)
	c.DriveAxes(1, 1)
	if c.throttle != 1 {
		t.Fatal("resume")
	}
	c.stats.LastFrame = time.Now().Add(-3 * time.Second)
	c.DriveAxes(1, 1)
	if c.stats.Armed {
		t.Fatal("timeout")
	}
}

func TestMissingFragmentDiagnostics(t *testing.T) {
	a := Assembler{}
	a.Push(fragment(1, 0, 1, []byte{255, 216}))
	a.Push(fragment(1, 1, 3, []byte{255, 217}))
	a.Push(fragment(5, 1, 1, []byte{255, 216, 255, 217}))
	if a.Dropped != 1 || a.IncompleteFrames != 1 || a.MissingFragments != 1 || a.UnknownTailFrames != 0 || a.SkippedFrameIDs != 3 {
		t.Fatalf("%+v", a)
	}
}
func TestUnknownTailDiagnostics(t *testing.T) {
	a := Assembler{}
	a.Push(fragment(1, 0, 2, []byte{42}))
	a.Push(fragment(5, 1, 1, []byte{255, 216, 255, 217}))
	if a.UnknownTailFrames != 1 || a.MissingFragments != 1 {
		t.Fatalf("%+v", a)
	}
}
func TestInvalidJPEGDiagnostics(t *testing.T) {
	a := Assembler{}
	a.Push(fragment(1, 1, 1, []byte{1, 2, 3}))
	if a.InvalidJPEG != 1 || a.Dropped != 1 {
		t.Fatalf("%+v", a)
	}
}

func TestArmRequiresControlReady(t *testing.T) {
	c := New()
	c.running = true
	c.stats.LastFrame = time.Now()
	c.Arm(true)
	if c.stats.Armed {
		t.Fatal("armed without control readiness")
	}
	c.stats.ControlReady = true
	c.Arm(true)
	if !c.stats.Armed {
		t.Fatal("ready session rejected")
	}
}
