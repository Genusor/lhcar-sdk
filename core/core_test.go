package core

import (
	"bytes"
	"encoding/hex"
	"testing"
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
