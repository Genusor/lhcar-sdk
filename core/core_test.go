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
