#!/usr/bin/env python3
"""LHCar UDP simulator: simulated motor, arena, camera, network faults."""
import argparse
import io
import json
import math
import random
import socket
import struct
import threading
import time
from collections import deque
from dataclasses import dataclass, asdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

# Coordinates in metres, heading positive clockwise. One tile = 1 m.
ARENA = (
    "##############",
    "#............#",
    "#..C.....B...#",
    "#..C.....B...#",
    "#............#",
    "#.....##.....#",
    "#............#",
    "#..B......C..#",
    "#..B......C..#",
    "#............#",
    "##############",
)
W, H = len(ARENA[0]), len(ARENA)
COLORS = {"#": (124, 151, 165), "C": (201, 111, 55), "B": (44, 138, 155)}
START = (2.5, 1.5, 0.0)
MAC = bytes.fromhex("02 4c 48 53 49 4d")  # locally administered simulator ID
WATCHDOG = 0.30

def clamp(x, low, high):
    return min(high, max(low, x))

def surface(x, y):
    if 8 <= x < 12 and 6 <= y < 9:
        return "carpet", 1.65, 0.0
    if 8 <= x < 12 and 4 <= y < 6:
        return "ramp", 1.1, 0.10  # abstract uphill toward east
    return "floor", 1.0, 0.0

def blocked(x, y, radius=0.135):
    for i in range(math.floor(x-radius), math.floor(x+radius)+1):
        for j in range(math.floor(y-radius), math.floor(y+radius)+1):
            if not (0 <= i < W and 0 <= j < H) or ARENA[j][i] != ".":
                nx, ny = clamp(x, i, i+1), clamp(y, j, j+1)
                if (x-nx)**2+(y-ny)**2 <= radius**2:
                    return True
    return False

@dataclass
class Settings:
    start_threshold: float = 0.40
    rolling_threshold: float = 0.18
    motor_power: float = 1.0
    max_speed: float = 1.5
    battery: float = 100.0
    fps: int = 20
    loss: float = 0.0
    latency: int = 0
    video_off: bool = False
    control_off: bool = False

@dataclass
class Car:
    x: float = START[0]
    y: float = START[1]
    heading: float = START[2]
    speed: float = 0.0
    steer: float = 0.0
    throttle: float = 0.0
    current: float = 0.0
    voltage: float = 4.2
    distance: float = 0.0
    collisions: int = 0
    stalled: bool = False
    collision: bool = False
    terrain: str = "floor"

    def step(self, cfg, steer, throttle, dt):
        self.throttle = throttle
        # Spring return, finite servo rate, declining steering authority at low voltage.
        charge = cfg.battery / 100
        open_voltage = 3.2 + charge
        no_load = max(0.01, cfg.max_speed * open_voltage/4.2)
        duty = abs(throttle)
        signed = 1 if throttle >= 0 else -1
        # Simplified permanent-magnet DC motor: back EMF and internal resistance.
        # Current is an illustrative estimate, not measured amperage of the real car.
        drive_current = max(0.0, duty * open_voltage - 4.2*self.speed*signed/no_load) / 3.2 if duty else 0.0
        self.current = min(2.0, drive_current)
        self.voltage = max(0.0, open_voltage - 0.35*self.current)
        power = cfg.motor_power * self.voltage/4.2
        if cfg.battery <= 0:
            power = 0
        target = steer * math.radians(26) * min(1.0, max(0.0, power))
        rate = math.radians(125 if steer else 180)
        self.steer += clamp(target-self.steer, -rate*dt, rate*dt)
        self.terrain, friction, grade = surface(self.x, self.y)
        grade_acc = 9.81 * grade * math.cos(self.heading)
        # Motor acceleration falls with load and speed. Static friction exceeds rolling friction.
        # Start threshold is calibrated against nominal loaded battery, ~0.40 on the floor.
        traction = 3.0 * power * throttle
        static = 3.0 * 0.956 * cfg.start_threshold * friction
        rolling = 3.0 * 0.956 * cfg.rolling_threshold * friction
        self.stalled = False
        previous = self.speed
        if abs(self.speed) < .00001:
            self.speed = 0
            net = traction-grade_acc
            if abs(net) > static:
                self.speed = math.copysign((abs(net)-rolling)*dt, net)
            else:
                self.stalled = duty > .02 and power > 0
        else:
            drag = self.speed * (3.0 * max(power, .1)/no_load if duty else .9)
            # Opposite polarity brakes before reversing, with finite acceleration.
            if duty and throttle*self.speed < 0:
                drag *= .5
            a = traction - drag - math.copysign(rolling, self.speed) - grade_acc
            self.speed += clamp(a, -4.0, 4.0)*dt
            if previous*self.speed <= 0:
                self.speed = 0.0
        self.speed = clamp(self.speed, -no_load*.85, no_load)
        yaw = self.speed * math.tan(self.steer)/.20
        mid = self.heading + yaw*dt*.5
        nx = self.x + math.cos(mid)*self.speed*dt
        ny = self.y + math.sin(mid)*self.speed*dt
        collision = blocked(nx, ny)
        if collision:
            if not self.collision:
                self.collisions += 1
            self.speed = 0
            self.stalled = duty > .02 and power > 0
        else:
            self.distance += math.hypot(nx-self.x, ny-self.y)
            self.x, self.y = nx, ny
            self.heading = (self.heading + yaw*dt) % (2*math.pi)
        self.collision = collision

def decode_control(p):
    # Both verified speed flags are accepted. Dynamics remain uncalibrated
    # for the speed-mode difference.
    if len(p) != 8 or p[0] != 0x7d or p[3] != 0x9b or p[4] not in (0x1b, 0x1a) or p[5] != 0x1b or p[7] != 0x82:
        return None
    xor = 0
    for v in p[1:6]:
        xor ^= v
    if xor != p[6]:
        return None
    def axis(wire, low, high):
        d = (wire ^ 0x1b)-128
        return clamp(d/(high-128 if d >= 0 else 128-low), -1, 1)
    return axis(p[1], 0x08, 0xfb), axis(p[2], 0x49, 0xf9)

def encode_control(steer, throttle, fast=False):
    def axis(v, low, high):
        return round(128 + clamp(v, -1, 1)*(high-128 if v >= 0 else 128-low)) ^ 0x1b
    p = bytearray((0x7d, axis(steer, 8, 251), axis(throttle, 73, 249), 155, 26 if fast else 27, 27, 0, 130))
    for v in p[1:6]:
        p[6] ^= v
    return bytes(p)

def init_reply(p):
    if p not in (bytes.fromhex("cc5a0105020107"), bytes.fromhex("cc5a0205020104"), bytes.fromhex("cc5a0305020105")):
        return None
    r = bytearray(b"\xcc\x5a" + bytes((p[2], 5, 7)) + MAC)
    checksum = 0
    for v in r[2:]:
        checksum ^= v
    return bytes(r)+bytes([checksum])

def fragments(jpeg, frame_id):
    trailer = b"\x00" + struct.pack("<I", len(jpeg))
    data = jpeg + trailer
    for offset in range(0, len(data), 1468):
        n = offset//1468+1
        q = bytearray(data[offset:offset+1468])
        q[((3 << (n % 16)) + 27) % len(q)] ^= 27
        yield struct.pack("<BBH", frame_id & 255, int(offset+1468 >= len(data)), n) + q

# Render perspective floor and 3D wall geometry. Entirely procedural, no assets.
RW, RH = 320, 240
FOCAL = RW / (2*math.tan(math.radians(72)/2))
X = (np.arange(RW, dtype=np.float32)+.5-RW/2)/FOCAL
FLOOR_Y = np.arange(RH//2, RH, dtype=np.float32)+.5-RH/2
DEPTH = .19*FOCAL/FLOOR_Y[:, None]

def render(car):
    # Floor world positions per pixel; grid/paint surfaces projected in perspective.
    cs, sn = math.cos(car.heading), math.sin(car.heading)
    cx, cy = car.x + .09*cs, car.y + .09*sn
    wx = cx + DEPTH*(cs - X*sn)
    wy = cy + DEPTH*(sn + X*cs)
    grid = ((np.floor(wx*2)+np.floor(wy*2)) % 2).astype(bool)
    shade = np.clip(1.05-DEPTH*.042, .36, 1)
    floor = np.where(grid[...,None], [94, 103, 105], [105, 115, 116]).astype(np.float32)
    carpet = (wx>=8)&(wx<12)&(wy>=6)&(wy<9)
    ramp = (wx>=8)&(wx<12)&(wy>=4)&(wy<6)
    floor[carpet] = np.where(grid[carpet,None],[115,73,53],[128,82,57])
    floor[ramp] = np.where(grid[ramp,None],[97,112,74],[115,132,88])
    line = ((np.mod(wx,1)<.018)|(np.mod(wy,1)<.018))
    floor[line] *= .68
    track = ((abs(wy-1.42)<.035)|(abs(wy-1.78)<.035))&(wx>1)&(wx<13)
    floor[track] = [222,188,85]
    frame = np.empty((RH,RW,3), dtype=np.uint8)
    for y in range(RH//2):
        frame[y] = (int(28+y*.37),int(48+y*.41),int(64+y*.46))
    frame[RH//2:] = np.clip(floor*shade[...,None],0,255).astype(np.uint8)
    for col, ray in enumerate(X):
        dx,dy = cs-ray*sn, sn+ray*cs
        mx,my = int(cx),int(cy)
        ddx,ddy = 1/max(abs(dx),1e-8),1/max(abs(dy),1e-8)
        sx,sy = (1 if dx>0 else -1),(1 if dy>0 else -1)
        tx = (mx+1-cx if sx>0 else cx-mx)*ddx
        ty = (my+1-cy if sy>0 else cy-my)*ddy
        cell,dist,side = "#",.05,0
        for _ in range(80):
            if tx<ty:
                mx+=sx;dist=tx;tx+=ddx;side=0
            else:
                my+=sy;dist=ty;ty+=ddy;side=1
            if not (0<=mx<W and 0<=my<H):
                break
            cell=ARENA[my][mx]
            if cell!=".":
                break
        dist=max(.03,dist)
        hit=(cy+dist*dy if side==0 else cx+dist*dx)%1
        top=max(0,int(RH/2-(.82-.19)*FOCAL/dist))
        bottom=min(RH,int(RH/2+.19*FOCAL/dist))
        base=np.array(COLORS.get(cell,COLORS["#"]),dtype=float)
        factor=max(.29,1-dist*.059)*(.78 if side else 1)
        if hit<.028 or hit>.972:
            factor*=.52
        ys=np.arange(top,bottom)
        z=.19+(RH/2-ys)*dist/FOCAL
        strips=np.where((np.mod(z,.25)<.012),.54,1.0)
        if cell in ("B","C"):
            strips=np.where((z>.30)&(z<.37),.50,strips)
        frame[top:bottom,col]=np.clip(base*factor*strips[:,None],0,255).astype(np.uint8)
    im=Image.fromarray(frame).resize((640,480),Image.Resampling.BILINEAR)
    draw=ImageDraw.Draw(im)
    # Visible hood, disambiguates orientation and virtual camera.
    draw.polygon([(200,479),(244,451),(396,451),(440,479)], fill=(37,55,67), outline=(104,138,150))
    draw.line([(260,455),(380,455)],fill=(216,151,63),width=3)
    draw.rounded_rectangle((12,12,148,34),radius=6,fill=(16,25,32))
    draw.text((21,17),"LHCar SIM / FPV", fill=(167,234,216))
    out=io.BytesIO()
    im.save(out,format="JPEG",quality=78)
    return out.getvalue()

class Simulator:
    def __init__(self, bind="127.0.0.1", control_port=7080, video_port=7070):
        self.bind=bind
        self.lock=threading.RLock()
        self.stop_event=threading.Event()
        self.config=Settings()
        self.car=Car()
        self.peer=None
        self.video_peer=None
        self.last_control=0.0
        self.axes=(0.0,0.0)
        self.jpeg=b""
        self.frame=0
        self.sent=self.lost=self.invalid=self.control_packets=0
        self.epoch=0
        self.ctrl=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
        self.video=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
        self.browser=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
        try:
            self.ctrl.bind((bind,control_port))
            self.video.bind((bind,video_port))
            self.browser.bind(("127.0.0.1" if bind=="0.0.0.0" else bind,0))
            for s in (self.ctrl,self.video):
                s.settimeout(.1)
            self.ctrl_addr=self.ctrl.getsockname()
            self.video_addr=self.video.getsockname()
            self.browser_addr=self.browser.getsockname()
            self.destination=("127.0.0.1" if bind=="0.0.0.0" else bind,self.ctrl_addr[1])
        except BaseException:
            for s in (self.ctrl,self.video,self.browser): s.close()
            raise
        self.threads=[]

    def start(self):
        for fn in (self.control_loop,self.video_loop,self.physics_loop,self.camera_loop):
            t=threading.Thread(target=fn,daemon=True)
            t.start(); self.threads.append(t)
        return self

    def close(self):
        self.stop_event.set()
        for s in (self.ctrl,self.video,self.browser): s.close()
        for t in self.threads: t.join(timeout=2)

    def recv(self,s):
        try: return s.recvfrom(65535)
        except (socket.timeout,OSError): return None

    def control_loop(self):
        while not self.stop_event.is_set():
            packet=self.recv(self.ctrl)
            if packet is None: continue
            p,addr=packet
            with self.lock:
                if self.config.control_off: continue
                reply=init_reply(p)
                if reply:
                    try:
                        for _ in range(3): self.ctrl.sendto(reply,addr)
                    except OSError: pass
                    continue
                if p==b"\x00": continue
                axes=decode_control(p)
                if axes is None:
                    self.invalid+=1; continue
                now=time.monotonic()
                # Single control session: a second sender cannot steal an active controller.
                if self.peer!=addr and now-self.last_control<WATCHDOG: continue
                self.peer=addr; self.axes=axes; self.last_control=now
                self.control_packets+=1

    def video_loop(self):
        while not self.stop_event.is_set():
            packet=self.recv(self.video)
            if packet is None: continue
            p,addr=packet
            with self.lock:
                if p==b"\x20\x36\x01":
                    if addr!=self.video_peer:
                        self.video_peer=addr; self.epoch+=1
                elif p==b"\x20\x37" and addr==self.video_peer:
                    self.video_peer=None; self.epoch+=1

    def physics_loop(self):
        interval=.01
        last=time.monotonic()
        while not self.stop_event.wait(interval):
            now=time.monotonic()
            dt=min(.05,now-last);last=now
            with self.lock:
                axes=self.axes if not self.config.control_off and now-self.last_control<=WATCHDOG else (0.,0.)
                self.car.step(self.config,*axes,dt)

    def camera_loop(self):
        queue=deque()
        next_frame=0.0
        while not self.stop_event.wait(.002):
            now=time.monotonic()
            if now>=next_frame:
                with self.lock:
                    cfg=Settings(**asdict(self.config))
                    car=Car(**asdict(self.car))
                next_frame=now+1/cfg.fps
                jpeg=render(car)
                with self.lock:
                    self.jpeg=jpeg
                    self.frame+=1
                    # Latency only on UDP camera, not dashboard preview.
                    if self.video_peer and not self.config.video_off:
                        queue.append((now+cfg.latency/1000,self.epoch,self.video_peer,self.frame,jpeg))
            while queue and queue[0][0]<=time.monotonic():
                _,epoch,peer,frame,jpeg=queue.popleft()
                with self.lock:
                    if epoch!=self.epoch or self.config.video_off: continue
                    loss=self.config.loss
                sent=lost=0
                for p in fragments(jpeg,frame):
                    if random.random()*100<loss: lost+=1;continue
                    try: self.video.sendto(p,peer);sent+=1
                    except OSError: break
                with self.lock: self.sent+=sent;self.lost+=lost

    def state(self):
        with self.lock:
            age=time.monotonic()-self.last_control
            return dict(car=asdict(self.car),settings=asdict(self.config),arena=ARENA,
                        controller=("none" if age>WATCHDOG else "browser" if self.peer==self.browser_addr else "UDP SDK"),
                        control_age_ms=round(age*1000) if self.last_control else -1,
                        video_client=self.video_peer is not None,frames=self.frame,
                        sent=self.sent,lost=self.lost,invalid=self.invalid,control_packets=self.control_packets)

    def update(self, obj):
        ranges={"start_threshold":(.1,.85),"rolling_threshold":(.04,.5),"motor_power":(.2,1.5),
                "max_speed":(.3,3),"battery":(0,100),"fps":(5,25),"loss":(0,100),"latency":(0,500)}
        with self.lock:
            new=Settings(**asdict(self.config))
            for k,v in obj.items():
                if k in ("video_off","control_off"):
                    if not isinstance(v,bool): raise ValueError(k)
                    setattr(new,k,v)
                elif k in ranges:
                    if type(v) not in (int,float) or not math.isfinite(v): raise ValueError(k)
                    lo,hi=ranges[k];v=clamp(v,lo,hi)
                    setattr(new,k,int(v) if k in ("fps","latency") else v)
                else: raise ValueError(k)
            if new.rolling_threshold>new.start_threshold: new.rolling_threshold=new.start_threshold
            if new.video_off!=self.config.video_off: self.epoch+=1
            if new.control_off!=self.config.control_off:
                self.last_control=0;self.axes=(0.,0.);self.peer=None
            self.config=new

    def reset(self):
        with self.lock:
            self.car=Car();self.axes=(0.,0.);self.last_control=0;self.peer=None

    def browser_drive(self, obj):
        s,t=obj.get("steer",0),obj.get("throttle",0)
        if any(type(v) not in (int,float) or not math.isfinite(v) for v in (s,t)):
            raise ValueError("axes")
        self.browser.sendto(encode_control(s,t),self.destination)

def dashboard(sim, port):
    page=Path(__file__).with_name("dashboard.html").read_bytes()
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*args): pass
        def respond(self,body,content_type="application/json",status=200):
            self.send_response(status);self.send_header("Content-Type",content_type)
            self.send_header("Cache-Control","no-store");self.send_header("Content-Length",str(len(body)))
            self.end_headers();self.wfile.write(body)
        def do_GET(self):
            if self.path=="/": self.respond(page,"text/html; charset=utf-8")
            elif self.path=="/state": self.respond(json.dumps(sim.state()).encode())
            elif self.path=="/camera.jpg":
                with sim.lock: frame=sim.jpeg
                self.respond(frame,"image/jpeg",200 if frame else 503)
            else: self.respond(b"not found","text/plain",404)
        def do_POST(self):
            if self.headers.get("X-LHCar-Sim")!="1" or self.headers.get("Origin") not in (None,f"http://127.0.0.1:{port}",f"http://localhost:{port}"):
                self.respond(b"forbidden","text/plain",403);return
            try:
                n=int(self.headers.get("Content-Length","0"))
                if not 0<n<=4096: raise ValueError("size")
                data=json.loads(self.rfile.read(n))
                if not isinstance(data,dict): raise ValueError("object")
                if self.path=="/settings": sim.update(data)
                elif self.path=="/reset": sim.reset()
                elif self.path=="/drive": sim.browser_drive(data)
                else: self.respond(b"not found","text/plain",404);return
                self.respond(b"{}")
            except (ValueError,TypeError,OSError): self.respond(b"bad request","text/plain",400)
    return ThreadingHTTPServer(("127.0.0.1",port),Handler)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind",default="127.0.0.1",help="IPv4 to expose emulator UDP ports (use laptop LAN IP for Android)")
    parser.add_argument("--http-port",type=int,default=8081)
    args=parser.parse_args()
    sim=Simulator(args.bind)
    try:
        http=dashboard(sim,args.http_port)
        sim.start()
        print(f"LHCar SIM: UDP {args.bind}:7080 / 7070")
        print(f"Dashboard: http://127.0.0.1:{args.http_port}",flush=True)
        try: http.serve_forever()
        except KeyboardInterrupt: pass
        finally: http.server_close()
    finally: sim.close()

if __name__=="__main__":
    main()
