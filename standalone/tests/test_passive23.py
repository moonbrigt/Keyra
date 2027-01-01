"""Read-only signal fixture. Never connects to a real vehicle or accessory."""
import unittest
import test_vehicle as radio
import test_prep as prep


class Passive23Tests(unittest.TestCase):
    def setUp(self):
        self.fixture=radio.VehicleTests()
        self.fixture.setUp()
        self.v=self.fixture.vehicle
        self.v.state='READY'
        self.v.handle=4
        self.v.ps=1
        self.fixture.now=1000
        self.before=list(self.fixture.radio.calls)

    def feed(self,level,t=800,kind=35):
        p=bytearray(16)
        p[0],p[7]=kind,level
        self.v.payload(bytes(p),t)

    def tearDown(self):
        self.assertEqual(self.before,self.fixture.radio.calls)

    def test_distinct_codes_press_hold_and_age(self):
        notices=[]
        self.v.notice=lambda *args:notices.append(args)
        self.feed(1,kind=61)
        self.feed(1,kind=40)
        self.feed(0)
        self.feed(1,810)
        self.feed(1,820)
        self.feed(0,830)
        self.assertEqual([x[0] for x in notices],['3D','28','23','23','23','23'])
        self.assertEqual(self.v.trace23(),' P0001000600010004000100AA0'+'01100BE')
        self.assertEqual(self.v.state,'READY')
        self.fixture.now+=65535
        self.assertTrue(self.v.trace23().endswith('FFFF0011FFFF'))

    def test_first_high_or_invalid_never_rises(self):
        for n in [1,1,255,1,0,2,1]:self.feed(n)
        self.assertEqual([x[1] for x in self.v.pq],[2,2,2])

    def test_control_high_and_low_are_not_passive(self):
        self.feed(0)
        self.v.state='CONTROL'
        self.feed(1)
        self.feed(0)
        self.v.state='READY'
        self.feed(1)
        self.assertEqual([x[1] for x in self.v.pq],[3,2])

    def test_authentication_and_disconnect_clear_baseline(self):
        self.feed(0)
        self.v.handle=None
        self.feed(1)
        self.v.handle=8
        self.v.state='AUTHENTICATING'
        self.feed(1)
        self.assertEqual((self.v.pf,self.v.pe),(1,0))
        self.v.payload(bytes([43,216,1])+bytes(13),850)
        self.assertEqual((self.v.ps,self.v.pl,self.v.pt),(2,2,None))
        self.feed(1,860)
        self.assertEqual(self.v.pq,[(2,2,860)])

    def test_rollover_and_ring_within_legacy_reply(self):
        self.v.pn=self.v.pf=self.v.pe=65535
        for i in range(7):
            self.feed(0)
            self.feed(1,900+i)
        self.assertEqual((self.v.pn,self.v.pf,self.v.pe),(13,13,6))
        self.assertEqual(self.v.pq,[(1,1,t) for t in range(903,907)])
        self.assertEqual(len(self.v.trace23()),55)
        self.assertLessEqual(len('KPRE ABCD0001 000000000000 READY'+self.v.trace23()),96)

    def test_opt_in_uses_unchanged_preparation_without_extra_radio(self):
        f=prep.PrepareTests()
        f.setUp()
        f.v.trace23=self.v.trace23
        q='KPRE ABCD0001 '+f.client+' AABBCCDDEEFF 3 ON'
        answer='KPRE ABCD0001 AABBCCDDEEFF '
        self.assertEqual(f.dispatch(q),answer+'BUSY')
        f.v.state='READY'
        f.v.handle=5
        self.assertEqual(f.dispatch(q+' P23'),answer+'READY'+self.v.trace23())
        self.assertEqual(f.dispatch(q),answer+'READY')
        f.v.trace23=lambda:(_ for _ in ()).throw(MemoryError())
        self.assertEqual(f.dispatch(q+' P23'),answer+'READY')
        self.assertEqual(f.v.connect.call_count,1)
        self.assertEqual(f.f.commands,[])
        self.assertEqual(f.dispatch(q+' P24'),'KERR CHECK')
        self.assertEqual(f.dispatch(q[:-4]+'0 OFF P23'),'KERR CHECK')
