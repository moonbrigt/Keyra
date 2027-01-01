"""Simulate both radio windows. Never open a network socket or USB port."""
import sys
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock,patch
import test_power as fixture
import test_solo


class Socket:
    def __init__(self,tcp,ok):
        self.tcp=tcp
        self.ok=ok
        self.closed=False
        self.msg=b''
        self.out=None
    def setblocking(self,flag):
        assert flag is False
    def close(self):
        self.closed=True
    def connect(self,dest):
        assert dest==('223.5.5.5',53)
        if self.tcp:raise OSError(115)
    def send(self,data):
        assert not self.closed
        if self.tcp and not self.msg:raise_short=True
        else:raise_short=False
        chunk=data[:5] if raise_short else data
        self.msg+=chunk
        return len(chunk)
    def recv(self,maximum):
        if not self.ok:raise OSError(11)
        if self.out is None:
            req=self.msg[2:] if self.tcp else self.msg
            assert req[12:]==b'\x07example\x03com\x00\x00\x01\x00\x01'
            reply=req[:2]+b'\x81\x80\x00\x01\x00\x01\x00\x00\x00\x00'+req[12:]+bytes.fromhex('c00c000100010000001000047f000001')
            if self.ok=='wrong':reply=bytes([req[0]^1])+reply[1:]
            self.out=bytes([0,len(reply)])+reply if self.tcp else reply
        cut=8 if self.tcp else maximum
        part=self.out[:cut];self.out=self.out[cut:]
        return part

class HotspotTests(TestCase):
    def setUp(self):
        self.c=test_solo.SoloTests();self.c.setUp()
        self.addCleanup(self.c.doCleanups)
        self.f=self.c.f
        self.r=self.c.r
        self.w=Mock()
        self.w.isconnected.return_value=True
        self.ok=[True,True]
        self.sockets=[]
        def sock(family,kind):
            s=Socket(kind==1,self.ok[kind-1])
            self.sockets.append(s)
            return s
        net=SimpleNamespace(WLAN=lambda mode:self.w,STA_IF=0)
        sk=SimpleNamespace(socket=sock,SOCK_STREAM=1,SOCK_DGRAM=2,AF_INET=2)
        swap=patch.dict(sys.modules,network=net,socket=sk)
        swap.start();self.addCleanup(swap.stop)
        self.trial=fixture.tuning.WifiTrial(self.r)
        self.prefix='KNET ABCD0001 0123456789AB '
        self.cmd=self.prefix+'RUN '+b'lab only'.hex()+' '+b'unit test'.hex()
        self.arm()
    def arm(self):
        self.assertEqual(self.prefix+'BASE',self.trial.usb(self.cmd))
    def step(self,n,asleep=False,busy=False):
        for _ in range(n):
            self.f.now+=100
            self.r.wall+=100
            self.r.host=None if asleep else self.f.now
            self.trial.tick(self.f.now,busy)
        self.assertEqual(self.f.commands,[])
    def full(self):
        self.step(115);self.assertEqual('WAIT',self.trial.status)
        self.w.connect.assert_called_once()
        self.step(1200,True);self.w.connect.assert_called_once()
        self.step(65,True)
        self.assertEqual(2,self.w.connect.call_count)
        self.assertIsNone(self.trial.ap)
    def test_once_after_120s_and_reimport(self):
        self.full()
        self.step(1300,True)
        self.assertEqual(2,self.w.connect.call_count)
        self.assertEqual(2,self.c.log.last)
        db=self.c.t.module.Events(self.c.t.dir.name)
        first,last=db.after(0),db.after(1)
        self.assertEqual(['NET',0,'AOK'],first[2:5])
        self.assertEqual(['NET',0,'SOK'],last[2:5])
        self.assertEqual(120000,int(last[5].split('.')[0]))
        self.assertEqual(16,len(last[5].split('.')))
        self.assertNotIn('lab only',str(first))
        self.assertNotIn('unit test',str(last))
        self.assertNotIn(b'unit test'.hex(),str(last))
        for s in self.sockets:self.assertTrue(s.closed)
        self.assertIn(' NET 0 SOK ',self.c.sync(cursor=1))
    def test_no_hotspot_at_deadline(self):
        self.step(111)
        self.w.isconnected.return_value=False
        self.step(1351,True)
        self.assertEqual('SAP',self.trial.status)
        self.w.active.assert_called_with(False)
        self.assertIsNone(self.trial.ap)
    def test_no_baseline_never_retry(self):
        self.w.isconnected.return_value=False
        self.step(190);self.step(1400,True)
        self.assertEqual('AAP',self.trial.status)
        self.w.connect.assert_called_once()
    def test_no_public_reply_does_not_count_as_internet(self):
        self.ok=[False,False]
        self.step(150)
        self.assertEqual('ANET',self.trial.status)
    def test_response_id_required(self):
        self.ok=['wrong',False]
        self.step(150)
        self.assertEqual('ANET',self.trial.status)
    def test_single_protocol_and_absent_phone(self):
        self.ok=[False,True]
        self.f.phone.authenticated=False
        self.full()
        a=self.c.log.after(0)[5].split('.')
        self.assertEqual('-1',a[3]);self.assertEqual('0',a[4])
    def test_host_return_consumes_only_trial(self):
        self.step(120);self.step(600,True);self.step(1);self.step(1450,True)
        self.assertEqual('SWAKE',self.trial.status)
        self.w.connect.assert_called_once()
    def test_cancel_and_stale_input(self):
        for cmd in [self.cmd.replace('ABCD0001','ABCX0001'),self.cmd+' 00',self.cmd.replace('0123','012x')]:
            self.assertEqual('KERR CHECK',self.trial.usb(cmd))
        self.assertEqual('KERR BUSY',self.trial.usb(self.cmd))
        self.step(55)
        self.assertEqual(self.prefix+'IDLE',self.trial.usb(self.prefix+'STOP'))
        self.assertIsNone(self.trial.ap)
        self.w.active.assert_called_with(False)
        self.assertEqual(0,self.c.log.last)
    def test_busy_has_priority(self):
        self.step(54);self.step(1,busy=True)
        self.assertEqual('ABUSY',self.trial.status)
        self.assertIsNone(self.trial.ap)
        self.w.active.assert_called_with(False)
    def test_motion_and_test_expiry(self):
        self.step(111);self.r.driving=True;self.step(1)
        self.assertEqual('ASTOP',self.trial.status)
        self.r.driving=False;self.arm();self.step(111)
        self.f.now+=900000;self.step(1)
        self.assertEqual('AEXPIRE',self.trial.status)
        self.assertIsNone(self.trial.ap)
    def test_change_during_active_and_no_wifi_when_unarmed(self):
        self.step(61);self.f.phone.secure_links+=1;self.step(55)
        self.assertEqual('1',self.c.log.after(0)[5].split('.')[-1])
        self.trial.usb(self.prefix+'STOP')
        self.step(1350,True);self.w.connect.assert_called_once()

    def failure(self,stage,kind,code=0,phase='A'):
        self.assertIsNone(self.trial.ap)
        self.assertIsNone(self.trial.w)
        self.assertIsNone(self.trial.sock)
        self.assertEqual([],self.f.commands)
        self.assertTrue(self.trial.status.startswith(phase+'ERR.'),self.trial.status)
        self.assertEqual(self.prefix+self.trial.status,self.trial.usb(self.prefix+'GET'))
        row=self.c.log.after(self.c.log.last-1)
        self.assertEqual(['NET',0,phase+'ERR'],row[2:5])
        fields=list(map(int,row[5].split('.')))
        self.assertEqual(20,len(fields))
        self.assertEqual([stage,kind,code],fields[16:19])
        self.assertTrue(-1<=fields[19]<=999999)
        self.assertNotIn('lab only',str(row)+self.trial.status)
        self.assertNotIn('unit test',str(row)+self.trial.status)
        self.assertEqual(self.trial.status.split('.')[1:],row[5].split('.')[16:])
        self.assertEqual(row,self.c.t.module.Events(self.c.t.dir.name).after(row[0]-1))

    def test_import_failure_and_constructor_are_distinct(self):
        with patch.dict(sys.modules,network=None):
            self.step(52)
        self.failure(2,2)
        self.arm()
        with patch.object(sys.modules['network'],'WLAN',side_effect=MemoryError('unit test')):
            self.step(52)
        self.failure(3,1)

    def test_wifi_start_failure_stages_and_error_sanitization(self):
        for i,(method,exc,category,code) in enumerate([
            ('active',OSError(-20,'unit test'),3,-20),
            ('config',ValueError('lab only'),4,0),
            ('connect',OSError('unit test'),3,0),
            ('isconnected',RuntimeError('lab only'),7,0)]):
            if i:self.arm()
            fn=getattr(self.w,method)
            fn.side_effect=exc
            self.step(55)
            self.failure(4+i,category,code)
            fn.side_effect=None
            self.w.active.assert_called_with(False)

    def test_error_when_turning_radio_off_leaves_no_trial_references(self):
        self.step(55)
        self.w.active.side_effect=OSError(12,'unit test')
        self.step(80)
        self.failure(10,3,12)
        self.assertTrue(all(s.closed for s in self.sockets))

    def test_dns_start_failure_and_no_accidental_sleep_repeat(self):
        with patch.object(sys.modules['socket'],'socket',side_effect=OSError(1000000,'lab only')):
            self.step(56)
        self.failure(8,3)
        self.step(1500,True)
        self.w.connect.assert_called_once()

    def test_only_tcp_fails_without_udp_and_only_numeric_detail_is_reported(self):
        self.ok=[False,False]
        self.step(55)
        with patch.object(sys.modules['socket'],'socket',side_effect=OSError(5,'unit test')):
            self.step(40)
        self.failure(9,3,5)
        self.assertTrue(self.sockets[0].closed)

    def test_sleep_failure_uses_new_window_and_has_no_vehicle_effect(self):
        self.step(115)
        self.assertEqual('WAIT',self.trial.status)
        self.w.connect.side_effect=TypeError('unit test')
        self.step(1210,True)
        self.failure(6,5,0,'S')
        self.assertEqual(120000,int(self.c.log.after(1)[5].split('.')[0]))
