"""No BLE access. Boundary tests of a physical press while a mock owner is present."""
import hashlib
import importlib.util
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

spec = importlib.util.spec_from_file_location('handle',Path(__file__).parents[1]/'board/handle.py')
m=importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


class HandleTests(unittest.TestCase):
    def setUp(self):
        self.now=5000
        m.time=SimpleNamespace(ticks_ms=lambda:self.now,ticks_add=lambda t,n:t+n,ticks_diff=lambda a,b:a-b)
        self.phone=SimpleNamespace(saved=True,authenticated=True,secure_links=2,state="KNOWN_LINK",handle=9,ble=Mock())
        self.car=SimpleNamespace(material=dict(vin='TEST0000000000001'),state="IDLE",handle=None,
                                 connect=Mock(),act=Mock(return_value=True),disconnect=Mock())
        self.t=SimpleNamespace(probe=self.phone,profile=SimpleNamespace(tag='ABCD0001',near=70,rev=2),mode=False)
        self.b=m.HandleLink(self.t,self.car)
        self.b.irq(1,(9,0,b'phone1'))
        self.ticket=self.b.usb('KHM?')[4:]
        self.digest=hashlib.sha256((self.ticket+self.car.material['vin']).encode()).hexdigest()[:16].upper()

    def event(self,kind='KHM',state='U111D1',bits=3):
        return self.b.usb(kind+' '+self.ticket+' '+str(bits)+' '+state+self.digest).split()[-1]

    def test_boundaries(self):
        for flag,reason in [('U011D1','NOT_PARKED'),('U101D1','NOT_PARKED'),('U110D1','NOT_PARKED'),
                            ('U111X1','UNKNOWN'),('L111A1','POWERED'),('X111D1','UNKNOWN'),('U111D0','NO_SCOPE')]:
            self.setUp();self.assertEqual(self.event(state=flag),reason);self.car.connect.assert_not_called()
        self.setUp();self.digest='0'*16;self.assertEqual(self.event(),'MISMATCH')
        self.setUp();self.assertEqual(self.event(state='U111A1',bits=7),'OFF_UNSUPPORTED')
        self.setUp();self.assertEqual(self.event(bits=1),'DISABLED')
        self.setUp();self.assertEqual(self.event(state='L111D1',bits=2),'DISABLED')
        self.setUp();self.car.material=None;self.assertEqual(self.event(),'NO_KEY')
        self.setUp();self.phone.authenticated=False;self.assertEqual(self.event(),'NO_PHONE')
        self.setUp();self.phone.state='NEW_LINK';self.assertEqual(self.event(),'NO_PHONE')
        self.setUp();self.now+=701;self.assertEqual(self.event(),'STALE')
        self.setUp();self.assertEqual(self.event(kind='KHF'),'STALE')
        self.car.act.assert_not_called()

    def ready(self,state='U111D1',signal=True):
        self.assertEqual(self.event(state=state),'CONNECTING')
        self.car.connect.assert_called_once()
        self.car.state='READY';self.b.tick()
        self.assertEqual(self.b.phase,'PROXIMITY')
        if signal:
            self.b.irq(5,(0,b'phone1',0,-91,b''));self.b.tick()

        self.car.act.assert_not_called()

    def test_lock(self):
        self.ready();self.assertEqual(self.b.phase,'VERIFY')
        self.assertEqual(self.event('KHF'),'SENT')
        self.assertEqual(self.event('KHF'),'STALE');self.assertEqual(self.event(),'STALE')
        self.car.act.assert_called_once_with(7)
        self.car.result='LOCKED';self.b.tick()
        self.assertEqual(self.b.usb('KHS '+self.ticket),'KHA '+self.ticket+' LOCKED')
        self.car.disconnect.assert_called_once()

    def test_cancel_or_expire(self):
        self.ready();self.assertTrue(self.b.usb('KHX '+self.ticket).endswith('CANCELLED'))
        self.assertEqual(self.event('KHF'),'STALE');self.car.act.assert_not_called()
        self.setUp();self.ready();self.now+=701;self.assertEqual(self.event('KHF'),'EXPIRED');self.car.act.assert_not_called()
        self.setUp();self.ready();self.phone.secure_links+=1
        self.assertEqual(self.event('KHF'),'CHANGED');self.car.act.assert_not_called()
        self.setUp();self.ready();self.assertEqual(self.event('KHF','L111D1'),'CHANGED')
        self.car.act.assert_not_called()

    def test_proximity(self):
        self.ready('L111D1',False)
        for peer,db in [(b'phone2',-38),(b'phone1',-128),(b'phone1',127)]:
            self.now+=200
            self.b.irq(5,(0,peer,0,db,b''));self.b.tick()
            self.assertEqual(self.b.phase,'PROXIMITY')
        self.now+=200;self.b.irq(5,(0,b'phone1',0,-101,b''));self.b.tick()
        self.assertEqual(self.b.phase,'VERIFY')
        self.assertEqual(self.event('KHF','L111D1'),'SENT');self.car.act.assert_called_once_with(5)
        self.car.result='LOCKED';self.b.tick();self.assertEqual(self.b.phase,'UNCONFIRMED')

    def test_no_phone_or_sample(self):
        self.ready('U111D1',False);self.now+=5001;self.b.tick()
        self.assertEqual(self.b.phase,'NO_RANGE');self.car.act.assert_not_called()
        self.setUp();self.ready('L111D1',False);self.now+=5001;self.b.tick()
        self.assertEqual(self.b.phase,'NO_RANGE');self.car.act.assert_not_called()
        self.setUp();self.ready();self.phone.handle=None;self.b.tick()
        self.assertEqual(self.b.phase,'CHANGED');self.car.act.assert_not_called()

    def test_disconnect_and_timeout(self):
        self.ready();self.assertEqual(self.event('KHF'),'SENT')
        self.car.state='DISCONNECTED';self.b.tick();self.b.tick()
        self.assertEqual(self.b.phase,'UNCONFIRMED');self.car.act.assert_called_once()
        self.assertEqual(self.b.usb('KHS bad'),'KERR STALE')
        self.assertEqual(self.b.usb('KHX bad'),'KERR STALE')
        self.setUp();self.assertEqual(self.event(),'CONNECTING')
        self.car.state='AUTH_REJECTED';self.b.tick();self.assertEqual(self.b.phase,'AUTH_FAILED')
        self.car.act.assert_not_called()
