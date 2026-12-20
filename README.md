<div align="center">

<img src="docs/images/lhcar-mascot.webp" alt="Purple LHCar buggy with Genusor's green 7 mascot" width="180">

# LHCar SDK & FPV

**An open-source controller for Wi-Fi RC cars — drive, see, record and experiment.**

Reverse-engineered UDP protocol · Native Android FPV · Go SDK · Virtual car

[![CI](https://github.com/Genusor/lhcar-sdk/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Genusor/lhcar-sdk/actions/workflows/ci.yml)
[![Go](https://img.shields.io/badge/Go-1.22%2B-00ADD8?logo=go&logoColor=white)](go.mod)
[![Android](https://img.shields.io/badge/Android-6.0%2B-3DDC84?logo=android&logoColor=white)](android/)
[![License](https://img.shields.io/badge/License-MIT-8957E5)](LICENSE)

[English](README.md) · [Русский](README.ru.md) · [Protocol](docs/protocol.md) · [Simulator](simulator/README.md) · [Builds](https://github.com/Genusor/lhcar-sdk/actions)

</div>

LHCar SDK is an unofficial toolkit for the BK-based LHCar Wi-Fi camera car. It started with a packet capture and a camera that we could not connect to reliably. Now the same Go library powers a desktop controller, a native Android application and tests against a software-emulated car.

Tested on **LHcar-H5175F**, at `192.168.18.1`. Compatibility with other models is not guaranteed. No cloud account is required to drive or view the camera locally.

## Android FPV

<div align="center">
<img src="docs/images/android-fpv.webp" alt="Actual LHCar Android controls in the disconnected state: steering and throttle sticks, connect, start, speed, fullscreen, menu and camera controls" width="100%">
<sub>Actual Android app screenshot, before connecting to the car.</sub>
</div>

- **Drive:** independent steering and throttle sticks, calibrated throttle, forward/reverse, Slow/Fast hardware modes and explicit START/STOP.
- **See:** fullscreen FPV, live video, video-only mode for use with the original radio remote, adjustable image scaling.
- **Record:** JPEG snapshots, silent MP4 recordings, optional phone camera (PiP or split screen; combined or separate video files).
- **Connect:** Android Wi-Fi selection/request with manual fallback, native UDP network binding, automatic reconnection without automatic arming.
- **Extend:** Android gamepad input, connection diagnostics, FPS and frame-loss telemetry. Device and encoder compatibility may vary.

## What makes the project different?

| | Implementation |
| --- | --- |
| Video | Reassemble fragmented UDP JPEGs, reverse the observed per-fragment XOR, handle reordered and duplicate packets, discard incomplete frames. |
| Control | Encode the original eight-byte packets, normalized analog axes, checksum and hardware speed flag. |
| Safety | Command expiry, two-stage video watchdog, neutral-stick recovery, explicit arming and control-error diagnostics. |
| Networking | Select the correct source address; isolate Android sockets on the selected network; reconnect safely. |
| Development | Shared Go core, gomobile bindings, unit tests, GitHub Actions, persistent APK signing. |
| Simulation | Original virtual driving area, synthetic FPV and approximate weak-motor physics; controllable network faults. |

On the tested car, video reached **640 × 480 at approximately 20 FPS**. One stable laptop run received 3,888 complete frames and discarded 7 (~0.18% of the counted frames). This is an observed test result, not a guaranteed loss rate, and does not count every possible lost frame ID.

## Architecture

```mermaid
flowchart LR
    A["Android FPV<br/>Java UI · camera · gamepad"] --> M["gomobile AAR"]
    M --> G["Go core<br/>control + JPEG assembly<br/>watchdogs + telemetry"]
    B["Desktop<br/>local HTTP UI · keyboard"] --> G
    G <-->|UDP 7080 · control| C["LHCar<br/>real Wi-Fi car"]
    C -->|UDP 7070 · video| G
    G <-->|same UDP protocol| S["Python simulator<br/>virtual car + FPV"]
```

The simulator implements the wire protocol, so it tests the real client path instead of replacing the SDK with a UI mock.

## Quick start

### Android — physical car

1. Download a built APK from [Releases](https://github.com/Genusor/lhcar-sdk/releases), if available, or open a successful [CI run](https://github.com/Genusor/lhcar-sdk/actions/workflows/ci.yml) and download the `lhcar-android-debug` artifact. Unzip it to obtain `app-debug.apk`.
2. Install the APK on Android 6.0 or later. Upgrading an existing installation requires the same signing key.
3. Switch on the car, raise the wheels for your first test and connect to its Wi-Fi. On supported Android versions the app can request the network; approve the system prompt. Manual connection is also supported.
4. Open LHCar FPV, tap **Connect**, wait for the live picture, then tap **START**. Release the sticks to send neutral. Tap **STOP** to disarm.
5. For the original radio remote, use video-only FPV; it does not send movement commands.

If connection fails, check whether a VPN or mobile-data preference is interfering with local Wi-Fi access. Automatic Wi-Fi requests are subject to Android permissions and OEM behavior.

### Desktop — Linux

Install Go 1.22+ (CI uses Go 1.24). From a terminal:

```bash
git clone https://github.com/Genusor/lhcar-sdk.git
cd lhcar-sdk
go test ./...
```

Connect to the car Wi-Fi and run:

```bash
ip route get 192.168.18.1
go run ./cmd/lhcar
```

The route must use the Wi-Fi interface and local car-network IPv4, not a VPN tunnel. Open <http://127.0.0.1:8080>. Arm explicitly; use the directional controls or keyboard, and Space/STOP to disarm. The HTTP server listens on loopback; do not make it public.

| Local endpoint | Purpose |
| --- | --- |
| `/` | Control page |
| `/stream` | Multipart MJPEG |
| `/snapshot` | Latest assembled JPEG |
| `/stats` | JSON diagnostics |
| `POST /control` | Session-protected control API (see desktop source) |

## Go SDK

The Go core uses the standard library only. Here is a complete, video-only example: receive one valid frame without sending motion commands.

```bash
mkdir -p lhcar-demo
cd lhcar-demo
go mod init example.com/lhcar-demo
go get github.com/Genusor/lhcar-sdk@main
```

Save as `main.go`:

```go
package main

import (
    "log"
    "os"
    "time"

    "github.com/Genusor/lhcar-sdk/core"
)

func main() {
    client := core.New()
    if err := client.StartVideoOnly("192.168.18.1", ""); err != nil {
        log.Fatal(err)
    }
    defer client.Stop()

    timeout := time.After(5 * time.Second)
    ticker := time.NewTicker(50 * time.Millisecond)
    defer ticker.Stop()

    for {
        select {
        case <-timeout:
            log.Print("No complete JPEG within 5 seconds")
            return
        case <-ticker.C:
            jpeg, stats := client.Snapshot()
            if len(jpeg) == 0 {
                continue
            }
            if err := os.WriteFile("frame.jpg", jpeg, 0644); err != nil {
                log.Print(err)
                return
            }
            log.Printf("Saved frame.jpg; frames=%d", stats.Frames)
            return
        }
    }
}
```

Run `go run .` while connected to the car.

| Method | Purpose |
| --- | --- |
| `Start(host, source)` | Start control and video UDP sockets |
| `StartVideoOnly(host, source)` | Receive video without control socket |
| `StartOnNetwork(host, source, videoOnly, handle)` | Bind to a selected Android network |
| `Arm(on)` | Enable/disable motion when safety conditions allow |
| `Drive(direction)` | Discrete forward/backward/left/right/neutral |
| `DriveAxes(steering, throttle)` | Normalized analog axes, −1 to +1 |
| `SetSpeedMode(fast)` | Slow/Fast hardware flag; a change disarms control |
| `Snapshot()` | Latest JPEG copy and statistics |
| `Statistics()` | Diagnostics, including current frame age |
| `Stop()` | End session |

Refresh motion commands periodically (about every 70 ms); commands expire after 250 ms. Inspect `Statistics().Armed` after requesting arming. `ControlReady` describes successful local UDP writes, not an acknowledgement from the car.

## Virtual car lab

<table>
<tr>
<td width="48%">
<img src="docs/images/simulator-fpv.jpg" alt="Actual JPEG rendered by the LHCar simulator's virtual FPV camera" width="100%">
<sub>Real synthetic JPEG from the simulator renderer.</sub>
</td>
<td valign="top">

**Develop even without the physical car.**

- Weak-motor starting threshold based on observed ~40% stick input.
- Approximate inertia, rolling friction, steering return and battery effects.
- Adjustable latency, packet loss and video interruptions.
- Local dashboard and compatible UDP endpoints for Go and Android clients.

</td>
</tr>
</table>

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r simulator/requirements.txt
python3 -m unittest discover -s simulator -v
python3 simulator/lhcar_sim.py
```

Open <http://127.0.0.1:8081> for the simulator dashboard. To use the actual SDK instead of dashboard controls, leave dashboard driving disabled and run in a second terminal:

```bash
go run ./cmd/lhcar -host 127.0.0.1 -source 127.0.0.1
```

For Android, run the simulator on a trusted LAN with `--bind` set to the laptop's LAN IPv4, then enter that IP in the app's Simulator setting. Both devices must be on the same accessible local network. The dashboard remains local. See [simulator documentation](simulator/README.md).

The physics and battery state are estimates, not measured hardware telemetry. The simulator accepts Slow/Fast packets but does not model a validated speed ratio. Do not expose its unauthenticated UDP ports to the Internet.

## Protocol at a glance

| Transport | Detail |
| --- | --- |
| Wi-Fi AP | `LHcar-H5175F`; car IP `192.168.18.1` |
| UDP 7080 | Initialization and 8-byte control packets (~70 ms interval) |
| UDP 7070 | Fragmented JPEG video; observed 640 × 480 / 20 FPS |
| Speed mode | Byte 4, zero-based: `0x1B` Slow, `0x1A` Fast |
| Frame processing | Fragment index, final flag, observed XOR transform and JPEG boundary checks |

The Slow → Fast → Slow experiment confirmed the speed flag on the same throttle value:

```text
SLOW  7d 9b d2 9b 1b 1b d2 82
FAST  7d 9b d2 9b 1a 1b d3 82
```

[Full protocol notes and packet examples](docs/protocol.md).

## Safety design

```mermaid
flowchart TD
    A["SAFE"] -->|"fresh video + successful local control write + START"| B["ARMED"]
    B -->|"no fresh command for 250 ms"| N["Send neutral"]
    N -->|"fresh command; safety conditions met"| B
    B -->|"video age > 500 ms"| V["VIDEO BLOCKED · neutral"]
    V -->|"fresh video + centered sticks"| B
    V -->|"video age > 2 s"| A
    B -->|"STOP / control error / app focus loss"| A
    V -->|"STOP / control error / focus loss"| A
```

Neutral commands cannot be guaranteed to arrive over UDP. The tested car stopped when its connection was lost, but no universal firmware watchdog guarantee is made. Keep the car within sight, test with wheels raised, and never rely on software alone to prevent injury. Use only a trusted local network; the original wire protocol is not authenticated. No reverse-engineered battery telemetry is available.

## Building and contributing

```bash
go test -race ./...
go vet ./...
make build
```

The [CI workflow](.github/workflows/ci.yml) is the authoritative Android build recipe: Go 1.24, Java 17, Gradle 8.9, Android SDK 35, NDK 27.2.12479018 and a pinned gomobile version. It builds the shared AAR and the APK. APK signing uses repository secrets; keep private keys outside source control. For contributions, report the exact model, OS, SDK/app version and reproducible symptoms; redact personal data and avoid publishing raw captures.

| Directory | Contents |
| --- | --- |
| [core/](core/) | Protocol, video assembler, watchdogs, UDP client and tests |
| [mobile/](mobile/) | Go-to-Android facade |
| [android/](android/) | Native Android FPV app |
| [cmd/lhcar/](cmd/lhcar/) | Desktop HTTP control and camera |
| [simulator/](simulator/) | Emulated device, motor/network model and tests |
| [docs/](docs/) | Protocol notes and illustrations |

## From packet capture to a working platform

- Investigated the original Wi-Fi routing conflict and recovered the UDP video stream.
- Reconstructed JPEG fragments and the motion-control packet format.
- Built a shared Go SDK, Linux desktop client and native Android application.
- Added analog controls, watchdogs, diagnostics and automatic reconnection.
- Added recording, dual camera, gamepad, virtual car and verified hardware speed modes.
- Simplified the FPV interface and gave the project its own purple buggy identity.

---

<div align="center">

**Made by [Genusor](https://github.com/Genusor)** · [MIT License](LICENSE)

Independent project, not affiliated with the manufacturer. No vendor APKs or raw packet captures are distributed.

</div>
