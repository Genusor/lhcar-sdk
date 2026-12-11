# BK protocol notes
Observed on LHcar-H5175F, 192.168.18.1. UDP control 7080, video 7070. Initialization datagrams: `00`, `cc5a0105020107`, `cc5a0205020104`, `cc5a0305020105`. Video start `203601`, stop `2037`.

Control packet: 7D, steering, throttle, 9B, 1B, 1B, XOR of bytes 1..5 (zero-based), 82. Neutral axes 9B; steering left 13, right E0; throttle forward E2, backward 52. Send every 70 ms. Only individual directions confirmed.

Video datagram: frame ID (u8), final flag (u8), fragment index (u16 little endian, starts at 1), payload. For nonempty payload XOR byte at payload offset `((3 << (fragmentIndexLowByte % 16)) + 27) % payloadLength` with 27. Concatenate ordered fragments; trim after JPEG EOI. Observed 640x480 at 20 FPS. Key derivation not established. Trailer is not JPEG data. UDP losses may invalidate frames; completely missing frames are not counted by current assembler.

### Experimental analog axes
Interpolate decoded steering between 0x08, 0x80, 0xfb and throttle between 0x49, 0x80, 0xf9, then XOR each with 0x1b. Recompute XOR checksum over wire bytes 1 through 5. Endpoints match verified commands; intermediate and combined values are hypotheses pending hardware tests.
