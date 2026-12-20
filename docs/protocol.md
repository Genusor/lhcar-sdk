# BK protocol notes
Observed on LHcar-H5175F, 192.168.18.1. UDP control 7080, video 7070. Initialization datagrams: `00`, `cc5a0105020107`, `cc5a0205020104`, `cc5a0305020105`. Video start `203601`, stop `2037`.

Control packet: 7D, steering, throttle, 9B, speed mode, 1B, XOR of bytes 1..5 (zero-based), 82. Neutral axes 9B; steering left 13, right E0; throttle forward E2, backward 52. Send every 70 ms. Only individual directions confirmed.

Video datagram: frame ID (u8), final flag (u8), fragment index (u16 little endian, starts at 1), payload. For nonempty payload XOR byte at payload offset `((3 << (fragmentIndexLowByte % 16)) + 27) % payloadLength` with 27. Concatenate ordered fragments; trim after JPEG EOI. Observed 640x480 at 20 FPS. Key derivation not established. Trailer is not JPEG data. UDP losses may invalidate frames; completely missing frames are not counted by current assembler.

### Experimental analog axes
Interpolate decoded steering between 0x08, 0x80, 0xfb and throttle between 0x49, 0x80, 0xf9, then XOR each with 0x1b. Recompute XOR checksum over wire bytes 1 through 5. Endpoints match verified commands; intermediate and combined values are hypotheses pending hardware tests.

### Hardware speed modes (v0.6.4)

Confirmed on LHcar-H5175F using Android-app capture and direct UDP
Slow → Fast → Slow at identical decoded throttle (201). The speed mode
is byte 4 (zero-based): 0x1B = Slow, 0x1A = Fast, i.e. decoded values
0 and 1 XOR 0x1B. Axes and other fields are unchanged; recompute
the XOR checksum over wire bytes 1..5.

| Mode | Neutral | Forward, decoded throttle 201 |
| --- | --- | --- |
| Slow | `7d 9b 9b 9b 1b 1b 9b 82` | `7d 9b d2 9b 1b 1b d2 82` |
| Fast | `7d 9b 9b 9b 1a 1b 9a 82` | `7d 9b d2 9b 1a 1b d3 82` |

Go: `client.SetSpeedMode(true)` (Fast), `client.SetSpeedMode(false)` (Slow).
The default for a new Client is Slow. Changing the mode disarms control and
clears motion; the operator must explicitly re-arm. The selected flag is sent
in both motion and neutral packets. `Stats.FastMode` reports the requested
mode, not a hardware acknowledgement. Existing Packet and AxesPacket
functions continue to generate Slow packets. Use PacketWithSpeedMode and
AxesPacketWithSpeedMode to encode a specific mode. The mobile facade exposes
SetSpeedMode as well. Android starts in Slow and allows switching only in SAFE.

No measured speed ratio is available; the simulator does not model a
different speed for this flag. Applicability to other LHCar models is unknown.
