#!/usr/bin/env python3
"""Exercise the actual executable on loopback; never connect to the physical car."""
import base64
import socket
import http.cookiejar
import json
import queue
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

# Minimal test device: actual UDP control socket and a valid one-fragment JPEG.
jpeg = base64.b64decode("/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAQABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDAooor6g2P/9k=")
control = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
video = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
control.bind(("127.0.0.1", 7080))
video.bind(("127.0.0.1", 7070))
control.settimeout(.05)
video.settimeout(.05)
ending = threading.Event()
video_enabled = threading.Event()
observed = queue.Queue()

def receive_control():
    while not ending.is_set():
        try:
            packet, _ = control.recvfrom(1024)
            if len(packet) == 8:
                observed.put(packet)
        except socket.timeout:
            pass
        except OSError:
            return

def feed_camera():
    peer, frame = None, 0
    payload = bytearray(jpeg)
    payload[33 % len(payload)] ^= 27
    while not ending.is_set():
        try:
            packet, addr = video.recvfrom(1024)
            if packet == b"\x20\x36\x01":
                peer = addr
            elif packet == b"\x20\x37" and addr == peer:
                peer = None
        except socket.timeout:
            pass
        except OSError:
            return
        if peer and video_enabled.is_set():
            try:
                video.sendto(bytes([frame, 1, 1, 0]) + payload, peer)
                frame = (frame + 1) % 256
            except OSError:
                return

threading.Thread(target=receive_control, daemon=True).start()
threading.Thread(target=feed_camera, daemon=True).start()

def wait_until(check, timeout=6):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(.05)
    raise AssertionError("Condition not reached")

def wait_packet(hex_string, timeout=4):
    expected = bytes.fromhex(hex_string)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if observed.get(timeout=.1) == expected:
                return
        except queue.Empty:
            pass
    raise AssertionError("Missing UDP packet: " + hex_string)

def drain_packets():
    try:
        while True:
            observed.get_nowait()
    except queue.Empty:
        pass

exe = Path(sys.argv[1]).resolve()
proc = subprocess.Popen([str(exe), "-open=false", "-port=0"],
                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                        text=True, encoding="utf-8", errors="replace")
lines = queue.Queue()

def pump():
    for line in proc.stdout:
        print(line, end="", flush=True)
        lines.put(line)

threading.Thread(target=pump, daemon=True).start()
try:
    deadline = time.monotonic() + 15
    url = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"Desktop process exited: {proc.returncode}")
        try:
            line = lines.get(timeout=0.25)
        except queue.Empty:
            continue
        match = re.search(r"http://127\.0\.0\.1:\d+/", line)
        if match:
            url = match.group()
            break
    assert url, "Missing server URL"
    cookies = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(cookies))

    def request(path, data=None, expected=200, auth=True, host=None):
        headers = {}
        if data is not None:
            data = json.dumps(data).encode()
            headers["Content-Type"] = "application/json"
            if auth:
                headers["X-LHCar"] = "1"
        if host is not None:
            headers["Host"] = host
        req = urllib.request.Request(url + path.lstrip("/"), data=data, headers=headers)
        try:
            with opener.open(req, timeout=8) as resp:
                code, body = resp.status, resp.read()
        except urllib.error.HTTPError as err:
            code, body = err.code, err.read()
        assert code == expected, f"{path}: expected {expected}, got {code}: {body[:200]}"
        return body

    assert b"LHCar FPV Desktop" in request("/")
    request("/stats", expected=403, host="example.org")
    assert not json.loads(request("/stats"))["Connected"]
    request("/control", {"Action": "arm", "Session": 0}, expected=403, auth=False)
    request("/connect", {"Host": "8.8.8.8"}, expected=409)
    request("/connect", {"Host": "127.0.0.1", "Source": "127.0.0.1", "VideoOnly": False}, expected=204)
    s = json.loads(request("/stats"))
    assert s["Connected"] and not s["Armed"] and s["Host"] == "127.0.0.1"
    request("/control", {"Action": "arm", "Session": s["Session"]}, expected=409)
    video_enabled.set()
    def ready():
        current = json.loads(request("/stats"))
        return current["Frames"] > 0 and current["ControlReady"] and 0 <= current["FrameAgeMs"] <= 500
    wait_until(ready)
    assert request("/snapshot") == jpeg
    request("/control", {"Action": "speed", "Session": s["Session"], "Fast": True}, expected=204)
    assert json.loads(request("/stats"))["FastMode"]
    request("/control", {"Action": "arm", "Session": s["Session"]}, expected=204)
    drain_packets()
    request("/control", {"Action": "forward", "Session": s["Session"]}, expected=204)
    wait_packet("7d9be29b1a1be382")
    # Commands expire to neutral even with live video.
    wait_packet("7d9b9b9b1a1b9a82")
    video_enabled.clear()
    wait_until(lambda: not json.loads(request("/stats"))["Armed"])
    request("/control", {"Action": "stop", "Session": s["Session"]}, expected=204)
    request("/disconnect", {}, expected=204)
    assert not json.loads(request("/stats"))["Connected"]
    request("/control", {"Action": "forward", "Session": s["Session"]}, expected=409)
    request("/exit", {}, expected=204)
    assert proc.wait(timeout=10) == 0
    print("Desktop smoke test passed")
finally:
    ending.set()
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()

    control.close()
    video.close()
