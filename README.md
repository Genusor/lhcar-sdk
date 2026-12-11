# LHCar SDK

Unofficial Go SDK and Android FPV client for BK-based LHCar Wi-Fi RC cars. Tested protocol on one LHcar-H5175F unit; no affiliation with the manufacturer.

## Desktop
Connect to the car Wi-Fi, verify `ip route get 192.168.18.1`, then run `go test ./...` and `go run ./cmd/lhcar`. Open http://127.0.0.1:8080. Lift wheels before testing. Arm explicitly; Space stops/disarms. Do not expose the HTTP server publicly.

## SDK
`core.New()` creates a client; `Start(host, source)` opens UDP sockets; `Snapshot()` returns JPEG and statistics; `Arm(true)` enables control when video is fresh; `Drive("forward")` must be refreshed every 70 ms; `Arm(false)` disarms; `Stop()` closes the session. Supported directions: forward, backward, left, right, neutral. See [protocol](docs/protocol.md). The module currently uses local module path `lhcar`; clone before importing, or rename module/imports to your published repository path.

## Android
Connect manually to car Wi-Fi, then open LHCar FPV and tap Connect. The app binds its process to the Wi-Fi network with a 192.168.18.x address. Tap Arm, hold a direction, release to neutral. Leaving the app disconnects. Android uses native Java UI and the same Go SDK via gomobile. CI builds a debug APK; download the artifact from Actions. Android build and hardware behavior are not yet verified. See workflow for build commands; gomobile is currently resolved at build time, pin a verified version after the first successful build.

## Safety and limitations
UDP cannot guarantee delivery of stop commands. Test with wheels lifted. Fixed key 0x1B is specific to the tested unit; other devices may differ. No proportional or combined movement yet. No battery telemetry. No vendor APK, packet captures, or private images are included. Russian documentation: [README.ru.md](README.ru.md).

## v0.3.0 Android sticks
Left stick: steering; right stick: throttle. Default mode uses verified discrete commands. Experimental analog mode enables interpolated wire values and simultaneous axes; switching mode disarms the session. Dead zone: 8%; ramp: 0.14 per 70 ms; release bypasses ramp. Test with wheels raised. Hardware proportional response and Android compilation remain unverified. Go API: `DriveAxes(steering, throttle)` and `AxesPacket(steering, throttle)` accept normalized values from -1 to +1.
