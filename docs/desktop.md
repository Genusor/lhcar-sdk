# LHCar FPV Desktop

Standalone desktop client / Самостоятельный клиент для ПК.

## Windows 64-bit

Extract LHCar-FPV-windows-amd64.zip and open LHCar-FPV.exe.
The default browser opens automatically. No Go or Python installation required.

Распакуйте LHCar-FPV-windows-amd64.zip и запустите LHCar-FPV.exe.
Откроется браузер по умолчанию. Устанавливать Go или Python не требуется.
Windows may show a reputation warning because the executable is not Authenticode-signed.
Проверяйте источник загрузки и SHA-256; не отключайте защитные механизмы системы.

## Linux 64-bit (Fedora, Ubuntu and others)

Extract LHCar-FPV-linux-amd64.tar.gz. Open a terminal in the extracted folder:

    ./lhcar-fpv

If an unpacking tool removed executable permissions, run chmod +x lhcar-fpv.
A graphical environment with xdg-open and a browser is required for automatic
opening. If it fails, copy the exact local URL shown in the terminal.

Распакуйте архив, откройте терминал в распакованной папке и выполните ./lhcar-fpv.
При необходимости выполните chmod +x lhcar-fpv.
Если браузер не открылся, перейдите по адресу из терминала.

## Connect / Подключение

1. Connect the PC to the car Wi-Fi / Подключитесь к Wi-Fi машинки.
2. Select "Машинка" (192.168.18.1) or "Симулятор" (127.0.0.1).
3. Optionally enter the local Wi-Fi IPv4 if VPN/routing requires it.
4. Click "Подключить"; wait for fresh video. Click "СТАРТ" to allow movement.
5. WASD / arrows or directional buttons; gamepad: hold RB and use left stick.
   Discrete directions only; this client does not yet expose proportional
   gamepad axes or simultaneous directions.
6. Space or "СТОП" disarms. Speed can be changed while SAFE.
7. "Только камера" (before connecting) opens video-only mode for use with
   the original radio remote. "На весь экран" expands the camera.
8. "Фото" downloads the last assembled JPEG.
9. "Выход" stops the session and closes the local server. Close the browser tab
   afterwards. Closing the tab alone does not exit the executable.

В режиме управления доступны отдельные дискретные направления и два
аппаратных режима скорости, полноэкранная камера, снимки и диагностика.
Плавное аналоговое управление, запись MP4 и двойная камера пока остаются
функциями Android-версии.

For a first test, lift the wheels. Keep the car within sight. Lost UDP packets
can prevent delivery of stop commands. A network timeout, lost page focus,
STOP and stale video inhibit movement; no firmware watchdog is guaranteed.
Only use a trusted LAN.

## CLI options and simulator

    ./lhcar-fpv -host 127.0.0.1 -source 127.0.0.1
    ./lhcar-fpv -open=false -port=8080
    ./lhcar-fpv -host 192.168.18.1 -video-only

Add -connect to start the UDP session immediately, for automation. By default
connection is explicit in the browser. The HTTP server is loopback-only;
its URL may use a different port if 8080 is occupied. Requests changing
state require the local session cookie, X-LHCar header, and the current
Session ID for motion commands. Do not proxy or expose the server publicly.
The original hardware UDP protocol is unauthenticated.

To build from source on a matching Windows or Linux x86-64 machine:

    go test ./...
    go build -o lhcar-fpv ./cmd/lhcar

For Windows, use -o LHCar-FPV.exe instead. The GitHub Actions Desktop workflow
runs each native executable's loopback smoke test and publishes archives plus
SHA-256 hashes. The SDK and Android build remain unchanged.
