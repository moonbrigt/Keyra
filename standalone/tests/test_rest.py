import tempfile
import sys
import unittest
from unittest.mock import patch,Mock
import test_power as fixtures

class RestTest(unittest.TestCase):
    def setUp(self):
        self.f=fixtures.PowerTests()
        self.f.setUp()
        self.p=self.f.link
        self.p.tuner.profile.far=80
        self.p.tuner.trend=fixtures.tuning.ApproachTrend
        self.p.read_rssi=Mock(return_value=-60)
        self.v=self.f.car
        self.v.deadline=None
        self.v.connect.side_effect=lambda:setattr(self.v,'state','AUTHENTICATING')
        self.v.disconnect.side_effect=lambda:setattr(self.v,'state','IDLE')
        with patch.dict(sys.modules,handle=fixtures.handle,time=fixtures.power.time):
            self.module=fixtures.load('rest_test','rest.py')
        self.dir=tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.store=Mock()
        self.store.get_i32.side_effect=OSError(-4354)
        self.events=self.module.Events(self.dir.name)
        self.r=self.module.RestWatch(self.p,self.store,self.events)
        self.store.get_i32.side_effect=None
        self.store.get_i32.return_value=3
        self.req='KREST ABCD0001 0123456789AB 3 1797500000 '
        self.assertTrue(self.r.usb(self.req+'0').endswith(' OK'))

    def step(self,count,busy=False):
        for _ in range(count):
            self.f.now+=100
            self.r.tick(self.f.now,not busy)
            self.assertEqual(self.f.commands,[])

    def test_durable_inhibit_refuses_old_sync_until_explicit_exit(self):
        prefix='KREST ABCD0001 0123456789AB '
        self.store.get_i32.return_value=4096
        self.assertEqual(prefix+'OK',self.r.usb(prefix+'4096 0 0 0'))
        self.assertFalse(self.r.solo)
        self.assertEqual(self.r.usb(self.req+'0'),'KERR BUSY')
        self.step(200)
        self.r=self.module.RestWatch(self.p,self.store,self.events)
        self.assertEqual(self.r.bits,4096)
        self.step(200)
        self.v.connect.assert_not_called()
        self.store.get_i32.return_value=0
        self.assertEqual(prefix+'OK',self.r.usb(prefix+'8192 0 0 0'))
        self.assertTrue(self.r.used)
        self.assertFalse(self.r.solo)

    def test_live_has_priority(self):
        for _ in range(30):
            self.step(10)
            self.r.online()
        self.v.connect.assert_not_called()
        self.assertEqual(self.events.last,0)

    def test_lost_host_no_gear_or_actuation(self):
        self.step(50)
        self.v.connect.assert_called_once_with()
        self.v.handle=0
        self.v.state='READY'
        self.v.on_condition(bytes([61])+bytes(15))
        self.step(2)
        self.assertIn(' NEAR -60 UNVERIFIED 0000000',self.r.usb(self.req+'0'))
        self.assertTrue(self.r.usb(self.req+'1').endswith(' OK'))
        self.assertEqual(self.module.Events(self.dir.name).last,1)

    def test_recovery_and_timeout(self):
        self.step(50)
        self.assertIn(' HOST ',self.r.usb(self.req+'0'))
        self.step(110)
        self.assertIn(' AUTH ',self.r.usb(self.req+'1'))
        self.assertEqual(self.v.disconnect.call_count,2)

    def test_departure_never_uses_stale_park(self):
        self.step(110)
        self.p.read_rssi.return_value=-83
        self.step(22)
        self.assertIn(' FAR -83 NO_MOTION ',self.r.usb(self.req+'1'))
        self.v.connect.assert_called_once_with()

    def test_unpaired_phone_and_busy(self):
        self.step(80,True)
        self.f.phone.authenticated=False
        self.step(180)
        self.v.connect.assert_not_called()
        self.assertEqual(self.events.last,0)

    def test_disconnect_or_session_change(self):
        self.step(50)
        self.f.phone.secure_links+=1
        self.step(1)
        self.assertIn(' LOST ',self.r.usb(self.req+'0'))

    def test_unverified_field_map(self):
        self.assertIsNone(self.module.fields(bytes(16)))
        self.assertIsNone(self.module.fields(bytes([61])+bytes(8)))
        self.assertEqual(self.module.fields(bytes([61,0,0,31,255,243,63])+bytes(8)),'1FFFFFF')

    def test_off_and_bad_input(self):
        for msg in [self.req.replace('ABCD','FFAA'),self.req.replace(' 3 ',' 8 '),self.req.replace(' 3 ',' -3 ')]:
            self.assertEqual(self.r.usb(msg+'0'),'KERR CHECK')
        self.store.get_i32.return_value=0
        self.r.usb(self.req.replace(' 3 ',' 0 ')+'0')
        self.step(120)
        self.assertEqual(self.events.last,0)
        self.v.connect.assert_not_called()

    def test_protect_manual_connection_and_ring(self):
        self.v.handle=1;self.v.state='READY'
        self.step(110)
        self.v.disconnect.assert_not_called()
        self.assertIn(' NO_FRAME ',self.r.usb(self.req+'0'))
        for i in range(102):self.events.add([0,'FAR',-81,'NO_MOTION','-'])
        log=self.module.Events(self.dir.name)
        self.assertEqual(log.last,103)
        self.assertEqual(log.after(0)[0],4)
        self.assertIsNone(log.after(103))
