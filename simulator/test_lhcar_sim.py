import io
import socket
import time
import unittest
from PIL import Image
from lhcar_sim import *

def advance(car,cfg,throttle,steer=0,steps=100):
    for _ in range(steps): car.step(cfg,steer,throttle,.01)

class PhysicsTests(unittest.TestCase):
    def test_threshold_hysteresis(self):
        c=Car();cfg=Settings()
        advance(c,cfg,.39)
        self.assertEqual(c.speed,0);self.assertTrue(c.stalled)
        advance(c,cfg,.42)
        self.assertGreater(c.speed,.1)
        advance(c,cfg,.25)
        self.assertGreater(c.speed,.04)
        advance(c,cfg,0)
        self.assertEqual(c.speed,0)

    def test_weak_motor_and_battery(self):
        a,b=Car(),Car()
        advance(a,Settings(),.65)
        advance(b,Settings(motor_power=.45,battery=25),.65)
        self.assertGreater(a.speed,.2)
        self.assertEqual(b.speed,0)
        self.assertTrue(b.stalled);self.assertLess(b.voltage,a.voltage)
        c=Car();advance(c,Settings(battery=0),1)
        self.assertEqual(c.speed,0)

    def test_carpet_and_turn(self):
        c=Car(x=9,y=7);advance(c,Settings(),.50)
        self.assertEqual(c.speed,0);self.assertTrue(c.stalled)
        c=Car();advance(c,Settings(),.7,1)
        self.assertGreater(c.heading,.1)
        advance(c,Settings(),0,0)
        self.assertAlmostEqual(c.steer,0,places=4)

    def test_collision_and_reverse(self):
        c=Car(x=12.8,y=1.5)
        advance(c,Settings(),1)
        self.assertGreater(c.collisions,0);self.assertEqual(c.speed,0)
        advance(c,Settings(),-.8)
        self.assertLess(c.speed,0)
        self.assertLess(c.x,12.8)

class ProtocolTests(unittest.TestCase):
    def test_wire_examples(self):
        for axes,hexdata in [((0,0),"7d9b9b9b1b1b9b82"),((0,1),"7d9be29b1b1be282"),((0,-1),"7d9b529b1b1b5282"),((-1,0),"7d139b9b1b1b1382"),((1,0),"7de09b9b1b1be082")]:
            p=bytes.fromhex(hexdata)
            self.assertEqual(encode_control(*axes),p)
            self.assertEqual(decode_control(p),axes)
        self.assertIsNone(decode_control(b"\x7d"+b"\x00"*7))
        self.assertAlmostEqual(decode_control(encode_control(.52,-.65))[1],-.65,delta=.01)

    def test_speed_mode_packets(self):
        for fast, neutral, moving in [
            (False, "7d9b9b9b1b1b9b82", "7d9bd29b1b1bd282"),
            (True, "7d9b9b9b1a1b9a82", "7d9bd29b1a1bd382"),
        ]:
            self.assertEqual(encode_control(0,0,fast),bytes.fromhex(neutral))
            self.assertEqual(encode_control(0,.6,fast),bytes.fromhex(moving))
            self.assertEqual(decode_control(bytes.fromhex(neutral)),(0,0))
            self.assertAlmostEqual(decode_control(bytes.fromhex(moving))[1],73/121)
        bad=bytearray(encode_control(0,.6))
        bad[4]=0x19
        bad[6]^=0x1b^0x19
        self.assertIsNone(decode_control(bad))

    def test_fragment_reassembly(self):
        jpg=render(Car())
        packets=list(fragments(jpg,255))
        self.assertGreater(len(packets),1)
        result=bytearray()
        for i,p in enumerate(packets,1):
            ident,last,n=struct.unpack("<BBH",p[:4]);self.assertEqual(ident,255);self.assertEqual(n,i)
            self.assertEqual(last,int(i==len(packets)));self.assertLessEqual(len(p),1472)
            payload=bytearray(p[4:])
            payload[((3 << (p[2]%16))+27)%len(payload)]^=27
            result.extend(payload)
        self.assertEqual(result[:-5],jpg)
        im=Image.open(io.BytesIO(result[:-5]));im.load();self.assertEqual(im.size,(640,480))

    def test_live_udp(self):
        sim=Simulator(control_port=0,video_port=0).start()
        try:
            with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as ctrl, socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as video:
                ctrl.settimeout(1);video.settimeout(2)
                ctrl.connect(sim.ctrl_addr);video.connect(sim.video_addr)
                ctrl.send(bytes.fromhex("cc5a0105020107"))
                self.assertEqual(ctrl.recv(1024),init_reply(bytes.fromhex("cc5a0105020107")))
                video.send(b"\x20\x36\x01")
                first=video.recv(2048)
                self.assertEqual(first[2:4],b"\x01\x00")
                end=None; parts={}
                p=first
                while True:
                    ident,last,n=struct.unpack("<BBH",p[:4])
                    self.assertEqual(ident,first[0])
                    q=bytearray(p[4:]);q[((3 << (p[2]%16))+27)%len(q)]^=27
                    parts[n]=q
                    if last: end=n
                    if end and len(parts)==end: break
                    p=video.recv(2048)
                result=b"".join(parts[i] for i in range(1,end+1))
                im=Image.open(io.BytesIO(result[:-5]));im.load()
                self.assertEqual(im.size,(640,480))
                for _ in range(12):
                    ctrl.send(encode_control(0,.8,fast=True));time.sleep(.07)
                self.assertGreater(sim.state()["car"]["speed"],.1)
                time.sleep(2)
                self.assertEqual(sim.state()["controller"],"none")
                self.assertEqual(sim.state()["car"]["throttle"],0)
                self.assertAlmostEqual(sim.state()["car"]["speed"],0,places=4)
                sim.update({"video_off":True,"control_off":True})
                time.sleep(.15)
                sent=sim.state()["sent"]
                ctrl.send(encode_control(1,1))
                time.sleep(.2)
                self.assertEqual(sim.state()["sent"],sent)
                self.assertEqual(sim.state()["car"]["throttle"],0)
                sim.update({"video_off":False,"control_off":False})
                time.sleep(.2)
                self.assertGreater(sim.state()["sent"],sent)
                self.assertEqual(sim.state()["car"]["throttle"],0)
                video.send(b"\x20\x37")
                time.sleep(.15)
                self.assertFalse(sim.state()["video_client"])
        finally: sim.close()

if __name__=="__main__": unittest.main()
