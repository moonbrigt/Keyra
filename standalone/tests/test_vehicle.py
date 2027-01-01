"""Protocol and state transitions with fictional keys; no vehicle or adapter access."""
import importlib.util
from pathlib import Path
import sys
import types
import unittest
from unittest.mock import patch
from Crypto.Cipher import AES

ROOT = Path(__file__).resolve().parents[1]


def aes(key, mode, iv=None):
    return AES.new(key, AES.MODE_ECB) if mode == 1 else AES.new(key, AES.MODE_CBC, iv)


def load(name, filename, modules):
    with patch.dict(sys.modules, modules):
        spec = importlib.util.spec_from_file_location(name, ROOT / 'board' / filename)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module


codec = load('tested_codec', 'dk_codec.py', {'cryptolib': types.SimpleNamespace(aes=aes)})


class CodecTests(unittest.TestCase):
    def test_original_kotlin_frames(self):
        fixtures = Path(__file__).with_name('dk-goldens.txt').read_text().splitlines()
        self.assertEqual(len(fixtures), 16)
        for line in fixtures:
            dk, car, app, counter, auth, unlock, locked, off = line.split()
            args = tuple(bytes.fromhex(x) for x in (dk, car, app))
            self.assertEqual(codec.auth_frame(*args).hex(), auth)
            self.assertEqual(codec.control_frame(*args, 5, int(counter)).hex(), unlock)
            self.assertEqual(codec.control_frame(*args, 7, int(counter)).hex(), locked)
            self.assertEqual(codec.control_frame(*args, 9, int(counter)).hex(), off)

    def test_handshake_and_reply_offsets(self):
        # Original native createAppRndFrame covers header through byte 16 in CRC8.
        frame = codec.app_random_frame(bytes(range(8)), 9)
        self.assertEqual(frame[:17], bytes.fromhex('5aa5d6000102030405060709ffffffffff'))
        self.assertEqual(codec.crc8(b'123456789'), 0xf4)
        self.assertEqual(frame[17], codec.crc8(frame[:17]))
        body = b'\x2a\xd6\x01' + bytes(range(8)) + b'\x01' + bytes(4)
        self.assertEqual(codec.vehicle_random(body), bytes(range(8)))
        self.assertTrue(codec.auth_result(b'\x2b\xd8\x01' + bytes(13)))
        self.assertFalse(codec.auth_result(b'\x2b\x01\x00' + bytes(13)))
        self.assertTrue(codec.control_result(b'\x24\xe5\x05\x01' + bytes(12), 5))
        self.assertFalse(codec.control_result(b'\x24\xe5\x01\x00' + bytes(12), 5))
        self.assertFalse(codec.control_result(b'\x24\xe5\x07\x01' + bytes(12), 5))

    def test_fragmented_corrupt_and_unsolicited_replies(self):
        reader = codec.FrameReader()
        body = b'\xa5\x5a\x2b\xd8\x01' + bytes(12)
        frame = body + bytes((codec.crc8(body),)) + b'\xf5\xfa'
        self.assertFalse(reader.feed(b'garbage' + frame[:11]))
        self.assertEqual(reader.feed(frame[11:]), [frame[2:18]])
        self.assertFalse(reader.feed(frame[:17] + b'\xff' + frame[18:]))
        self.assertEqual(reader.feed(frame + frame), [frame[2:18], frame[2:18]])
        with self.assertRaises(ValueError):
            codec.control_frame(bytes(16), bytes(8), bytes(8), 5, 65536)


class Radio:
    def __init__(self):self.calls=[]
    def __getattr__(self, name):
        return lambda *args:self.calls.append((name, args))


class VehicleTests(unittest.TestCase):
    def setUp(self):
        self.now = 0
        self.radio = Radio()
        clock = types.SimpleNamespace(ticks_ms=lambda:self.now, ticks_add=lambda a,b:a+b, ticks_diff=lambda a,b:a-b)
        module = load('tested_vehicle', 'vehicle.py', {
            'dk_codec':codec, 'bluetooth':types.SimpleNamespace(UUID=lambda x:x), 'time':clock})
        self.material=dict(dk='00'*16, mac='01:02:03:04:05:06', key_no=1)
        self.vehicle = module.Vehicle(self.radio, self.material)

    def test_passive_classifier_only_observes_authenticated_frames(self):
        p=self.vehicle
        seen=[]
        p.notice=lambda code,at,fields:seen.append(code)
        p.handle=7
        p.state='AUTHENTICATING'
        p.payload(b'\x25'+bytes(15))
        self.assertEqual([],seen)
        p.state='READY'
        for data in [b'\x3d',b'\x25',b'\x24\xe5\xfb',b'\x24\xe5\x05',b'\x29']:
            p.payload(data+bytes(16-len(data)))
        p.payload(b'\x25')
        self.assertEqual(['3D','25','EX','24','29'],seen)
        self.assertEqual([],self.radio.calls)
        self.assertEqual('READY',p.state)

    def test_only_type_and_arrival_time_after_auth_including_unassembled_notifications(self):
        p=self.vehicle
        p.handle=7
        p.rx=16
        seen=[]
        p.notice=lambda code,at,fields:seen.append((code,at,fields))
        def frame(body):
            head=b'\xa5\x5a'+body
            return head+bytes([codec.crc8(head)])+b'\xf5\xfa'
        p.state='AUTHENTICATING'
        p.irq(18,(7,16,b'partial'))
        p.irq(18,(7,16,frame(b'\x2b\xd8\x01'+bytes(12))))
        p.tick()
        self.assertEqual('READY',p.state)
        self.assertEqual([],seen)
        event=frame(b'\xf2'+bytes(range(14)))
        self.now=15
        p.irq(18,(8,16,event))
        p.irq(18,(7,15,event))
        p.irq(18,(7,16,event[:7]))
        self.now=27
        p.irq(18,(7,16,event[7:]+event))
        self.now=111
        p.tick()
        self.assertEqual([('--',15,None),('F2',27,None),('F2',27,None)],seen)
        self.assertEqual([],self.radio.calls)

    def test_only_authenticated_condition_fields_excluding_type_and_checksum(self):
        p=self.vehicle
        p.handle=7
        obs=[]
        p.notice=lambda *args:obs.append(args)
        p.state='AUTHENTICATING'
        sample=bytes(range(1,15))
        body=b'\x3d'+sample+b'\xab'
        p.payload(body,11)
        p.state='READY'
        p.payload(body,12)
        p.payload(b'\x24'+sample+b'\xcd',13)
        p.handle=None
        p.payload(body,14)
        self.assertEqual([('3D',12,sample),('24',13,None)],obs)
        self.assertEqual([],self.radio.calls)

    def discover(self, next_definition=20):
        p=self.vehicle
        p.connect()
        p.irq(5,(0,b'\x01\x02\x03\x04\x05\x06',0,-40,b''));p.tick()
        p.irq(7,(7,0,b'\x01\x02\x03\x04\x05\x06'));p.tick()
        p.irq(9,(7,10,40,p.service_uuid));p.irq(10,(7,0));p.tick()
        p.irq(11,(7,11,12,12,p.tx_uuid));p.irq(11,(7,15,16,16,p.rx_uuid))
        if next_definition:
            p.irq(11,(7,next_definition,next_definition+1,2,'unrelated'))
        p.irq(12,(7,0));p.tick()

    def descriptors(self, attrs, status=0):
        # NimBLE's first Find Information request starts AFTER the supplied handle.
        p=self.vehicle
        name,(conn,prev,end)=self.radio.calls[-1]
        self.assertEqual(name,'gattc_discover_descriptors')
        for handle,uuid in attrs:
            if prev < handle <= end:
                p.irq(13,(conn,handle,uuid))
        p.irq(14,(conn,status));p.tick()

    def test_adjacent_cccd_is_the_only_descriptor(self):
        self.discover(18)
        self.descriptors([(17,0x2902)])
        self.assertEqual('SUBSCRIBING', self.vehicle.state)
        self.assertEqual(('gattc_write',(7,17,b'\x01\x00',1)),self.radio.calls[-1])

    def test_cannot_borrow_cccd_from_next_characteristic(self):
        self.discover()
        self.descriptors([(17,0x2901),(22,0x2902)])
        self.assertEqual('NOTIFICATION_MISSING',self.vehicle.state)
        self.assertIsNone(self.vehicle.handle)
        self.assertFalse(any(op=='gattc_write' for op,_ in self.radio.calls))

    def test_empty_descriptor_range_stops_without_ble_query(self):
        self.discover(17)
        self.assertEqual('NOTIFICATION_MISSING',self.vehicle.state)
        self.assertFalse(any(op=='gattc_discover_descriptors' for op,_ in self.radio.calls))

    def test_cccd_after_user_description_and_no_later_characteristic(self):
        self.discover(None)
        self.descriptors([(17,0x2901),(18,0x2902)])
        self.assertEqual(('gattc_write',(7,18,b'\x01\x00',1)),self.radio.calls[-1])

    def ready(self):
        p=self.vehicle
        self.discover()
        self.assertIn(('gattc_discover_descriptors',(7,16,19)),self.radio.calls)
        self.descriptors([(17,0x2902)])
        p.irq(17,(7,17,0));p.tick()
        self.now+=301;p.tick()
        p.payload(b'\x2a\xd6\x01'+bytes(range(8))+b'\x01'+bytes(4))
        self.now+=181;p.tick()
        p.payload(b'\x2b\xd8\x01'+bytes(13))
        self.assertEqual(p.state,'READY')

    def test_short_interval_only_for_button_and_matching_vehicle(self):
        p = self.vehicle
        addr = bytes(range(1, 7))
        for press in (False, True, False):
            self.radio.calls.clear()
            p.connect(press)
            p.irq(5,(1,bytes(6),0,-20,b''));p.tick()
            self.assertFalse(any(name == 'gap_connect' for name,_ in self.radio.calls))
            p.irq(5,(1,addr,0,-70,b''));p.tick()
            self.assertEqual([args for name,args in self.radio.calls if name == 'gap_connect'],
                             [(1,addr,8000,15000,20000) if press else (1,addr,8000)])
            self.assertFalse(p.act(5))
            self.assertFalse(p.act(7))
            p.disconnect()

    def test_rejected_short_interval_never_retries_or_writes(self):
        p = self.vehicle
        p.connect(True)
        addr = bytes(range(1, 7))
        with patch.object(self.radio, 'gap_connect', side_effect=OSError(22)) as request:
            p.irq(5,(0,addr,0,-60,b''));p.tick()
            self.now += 12001
            p.tick()
            request.assert_called_once_with(0,addr,8000,15000,20000)
        self.assertEqual(p.state,'PROTOCOL_ERROR')
        self.assertFalse(p.act(5))
        self.assertFalse(p.act(7))
        self.assertFalse(any(op == 'gattc_write' for op,_ in self.radio.calls))

    def test_press_radio_timings_do_not_skip_auth_or_leak_into_next_session(self):
        p=self.vehicle
        p.connect(True)
        self.now+=350
        p.irq(5,(0,b'\x01\x02\x03\x04\x05\x06',0,-40,b''));p.tick()
        self.now+=120
        p.irq(7,(7,0,b'\x01\x02\x03\x04\x05\x06'));p.tick()
        self.now+=430
        p.irq(9,(7,10,40,p.service_uuid));p.irq(10,(7,0));p.tick()
        p.irq(11,(7,11,12,12,p.tx_uuid));p.irq(11,(7,15,16,16,p.rx_uuid))
        p.irq(12,(7,0));p.tick()
        self.descriptors([(17,0x2902)])
        p.irq(17,(7,17,0));p.tick()
        self.now+=302;p.tick()
        self.now+=72;p.payload(b'\x2a\xd6\x01'+bytes(range(8))+b'\x01'+bytes(4))
        self.now+=184;p.tick()
        self.assertFalse(p.act(5))
        self.now+=94;p.payload(b'\x2b\xd8\x01'+bytes(13))
        self.assertEqual(p.state,'READY')
        self.assertEqual(p.stages,[350,120,430,302,72,184,94])
        self.assertEqual(p.timings(),'015E007801AE012E004800B8005E')
        p.connect()
        self.assertEqual(p.timings(),'-')

    def test_no_commands_before_auth_and_only_matching_ack_succeeds(self):
        p=self.vehicle
        self.assertFalse(p.act(5))
        self.ready()
        self.assertTrue(p.act(5))
        p.payload(b'\x3d'+bytes(15))
        self.assertEqual(p.state,'CONTROL')
        p.payload(b'\x24\xe5\x07\x01'+bytes(12))
        self.assertEqual(p.state,'CONTROL')
        p.payload(b'\x24\xe5\x05\x01'+bytes(12))
        self.assertEqual(p.result,'UNLOCKED')
        self.assertTrue(p.act(7))
        self.now+=6001;p.tick()
        self.assertEqual(p.result,'UNCONFIRMED')
        self.assertIsNone(p.handle)

    def test_unknown_car_and_disconnect_clear_session(self):
        p=self.vehicle
        p.connect();p.irq(5,(0,b'\xff'*6,0,-20,b''));p.tick()
        self.assertEqual(p.state,'SCANNING')
        self.ready()
        p.irq(8,(7,0,b'\x01\x02\x03\x04\x05\x06'));p.tick()
        self.assertFalse(p.act(5))
        self.assertIsNone(p.app_random)
        self.assertIsNone(p.car_random)


if __name__ == '__main__':unittest.main()
