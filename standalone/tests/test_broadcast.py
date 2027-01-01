
"""In-memory radio callbacks and synthetic vehicle only."""
from unittest import TestCase
from unittest.mock import Mock, patch
import ast,sys,json
import test_power,test_solo

class AirTests(TestCase):
    def setUp(self):
        c=self.c=test_solo.SoloTests()
        c.setUp()
        self.addCleanup(c.doCleanups)
        c.standby(bits=258)
        self.r=c.r
        self.v=c.v
        self.v.material['mac']='01:02:03:04:05:06'
        self.addr=bytes(range(1,7))
        self.clock=test_power.power.time
        with patch.dict(sys.modules,{'bluetooth':Mock(),'dk_codec':Mock(),'time':self.clock}):
            radio=test_power.load('broadcast_vehicle','vehicle.py')
        self.air=self.r.air=radio.Broadcast(self.r)
        self.ble=self.v.ble=Mock()
        self.assertTrue(c.sync(move=1,bits=770).endswith(' OK'))
        self.assertEqual(c.store['auto'],2)
        self.assertTrue(self.r.adv and self.r.mic)
        self.assertFalse(self.r.solo)

    def start(self):
        self.c.asleep(16)
        self.ble.gap_scan.assert_not_called()
        self.c.asleep(3)
        self.assertTrue(self.air.on)
        self.ble.gap_scan.assert_called_once_with(20000,30000,30000,True)
        self.v.connect.assert_not_called()

    def packet(self,at,kind,body,addr=None):
        self.c.f.now=self.air.start+at
        self.air.irq(5,(0,memoryview(self.addr if addr is None else addr),kind,-66,memoryview(body)))

    def finish(self):
        self.c.asleep(86)
        self.assertFalse(self.air.on)
        while self.air.rows:self.air.save()
        self.r.online()
        self.r.trace.tick(self.c.f.now)
        db=self.c.t.module.Events(self.c.t.dir.name)
        rows=[db.after(i) for i in range(db.last)]
        self.assertEqual(len([e for e in rows if e[4]=='ADV']),1)
        self.assertEqual(len([e for e in rows if e[4]=='GAP']),1)
        for i,row in enumerate(rows):
            line=self.c.sync(bits=770,cursor=i)
            self.assertTrue(line.endswith(' '.join(map(str,row))))
            self.assertLess(len(line),512)
        self.assertTrue(self.c.sync(bits=770,cursor=db.last).endswith(' OK'))
        self.assertEqual([],self.c.f.commands)
        self.v.connect.assert_not_called()
        self.v.disconnect.assert_not_called()
        self.ble.gattc_write.assert_not_called()
        return {row[4]:row[5] for row in rows}

    def test_observed_device_only_neither_raw_body_nor_peer_logged(self):
        self.start()
        self.packet(0,0,b'nearby',b'other!')
        self.packet(0,4,b'nearby',b'other!')
        payload=bytearray(b'abcdef')
        self.packet(1,0,payload)
        self.packet(2,4,b'abcdef')
        self.packet(3,0,payload)
        payload[1]^=1
        self.packet(4,0,payload)
        self.packet(5,4,b'abcde')
        self.packet(6,2,b'x')
        rows=self.finish()
        self.assertEqual('4E200400000400020005',rows['ADV'][:20])
        self.assertEqual('0402'+'00'*38,rows['ADV'][20:])
        self.assertEqual('000014000200003000044000520006',rows['T26'][22:])
        self.assertEqual('000010600000000'+'400020600000000'+'000040600000002'+'400050500000020'+'200060100000000',rows['D26'][22:])
        self.assertNotIn('616263646566',str(rows))
        self.assertNotIn('010203040506',str(rows))
        self.assertIsNone(self.air.prev)
        self.assertIsNone(self.air.addr)
        self.assertIn('.BROADCAST.',rows['GAP'])

    def test_no_target_and_scan_done(self):
        self.start()
        self.c.asleep(79)
        self.air.irq(6,())
        self.assertEqual('4E200400'+'0'*92,self.finish()['ADV'])
        self.ble.gap_scan.assert_called_once()

    def test_offline_time_bins_and_bounded_detail_with_duplicates(self):
        self.start()
        for n in range(1200):
            self.packet(n*16,n%2*4,bytes([n%256])*31)
        self.assertEqual(10,len(self.air.times))
        self.assertEqual(3,len(self.air.changes))
        rows=self.finish()
        self.assertEqual('4E2004000258025804B0',rows['ADV'][:20])
        self.assertEqual('09',rows['T26'][20:22])
        self.assertIn('7FFFFFFF',rows['D26'])
        self.assertTrue(any(c!='0' for c in rows['ADV'][-4:]))

    def test_untrusted_far_or_reconfigured_phone_stops_before_another_window(self):
        for reason in ('phone','identity','revision','key','far','control','drive','lost'):
            c=AirTests()
            c.setUp()
            try:
                c.start()
                if reason=='phone':c.c.f.phone.authenticated=False
                if reason=='identity':c.c.f.phone.secure_links+=1
                if reason=='revision':c.c.p.tuner.profile.rev+=1
                if reason=='key':c.v.material=dict(c.v.material)
                if reason=='drive':c.r.driving=True
                if reason=='lost':c.air.irq(6,())
                c.c.asleep(4,-83 if reason=='far' else -61,reason!='control')
                self.assertFalse(c.air.on)
                c.c.asleep(35)
                self.assertFalse(c.air.on)
                self.assertEqual(1,len([v for v in c.ble.gap_scan.call_args_list if v.args[0]]))
                self.assertFalse(c.c.f.commands)
            finally:c.doCleanups()

    def test_manual_connection_and_existing_standby_not_interrupted(self):
        self.v.state='READY';self.v.handle=10
        self.c.asleep(30)
        self.ble.gap_scan.assert_not_called()
        self.v.disconnect.assert_not_called()
        self.v.handle=None;self.v.state='IDLE'
        self.c.asleep(3)
        self.assertTrue(self.air.on)
        self.r.online()
        self.assertFalse(self.air.on)
        self.ble.gap_scan.assert_called_with(None)
        self.v.connect.assert_not_called()
        self.assertEqual('0000',self.air.rows[0][1][4:8])

    def test_command_stops_scanning_before_vehicle_connection(self):
        self.start()
        tree=ast.parse((test_power.root/'runtime.py').read_text(encoding='utf8'))
        run=next(n for n in tree.body if getattr(n,'name','')=='run_board')
        cmd=next(n for n in run.body if getattr(n,'name','')=='command')
        provision=Mock();provision.active.return_value=False
        link=Mock();link.busy.return_value=False
        env=dict(rest=self.r,prep=self.c.prep,vehicle=self.v,power=self.c.p,tuner=self.c.p.tuner,
                 provision=provision,link=link,presence=Mock(book=None),status=lambda:'STATUS')
        exec(compile(ast.Module(body=[cmd],type_ignores=[]),'dispatch','exec'),env)
        def check(*,manual):
            self.assertIs(manual,True)
            self.assertFalse(self.air.on)
            self.ble.gap_scan.assert_called_with(None)
        self.v.connect.side_effect=check
        self.assertEqual('STATUS',env['command']('KCAR CONNECT'))
        self.v.connect.assert_called_once()
        self.assertFalse(self.c.f.commands)

    def test_failed_scan_never_connects(self):
        self.ble.gap_scan.side_effect=OSError('fixture')
        self.c.asleep(24)
        self.assertFalse(self.air.on)
        self.assertEqual('2000',self.finish()['ADV'][4:8])
        self.ble.gap_scan.assert_called_once()

    def test_late_callback_does_not_exceed_duration(self):
        self.start()
        before=self.air.start+200
        self.packet(211,0,b'x')
        self.air.stop(before,0)
        self.assertEqual(211,int(self.air.rows[0][1][:4],16))
        self.packet(212,4,b'x')
        self.assertEqual([1,0],self.air.tot)

    def test_oversize_input_reports_error_and_no_broken_page(self):
        self.start()
        self.packet(1,0,b'abc')
        self.packet(2,4,b'X'*32)
        self.c.asleep()
        rows=self.finish()
        self.assertEqual('2000'+'0'*92,rows['ADV'][4:])
        self.assertNotIn('D26',rows)
        self.assertNotIn('T26',rows)

    def test_existing_vehicle_standby_never_forced_off(self):
        self.c.prep.active=True
        self.c.prep.owner=self.c.f.phone.secure_links
        self.c.prep.key=self.v.material
        self.c.prep.rev=self.c.p.tuner.profile.rev
        self.v.handle=12
        self.v.state='READY'
        for _ in range(26):
            self.c.prep.poll=self.c.f.now
            self.c.asleep()
        self.ble.gap_scan.assert_not_called()
        self.v.disconnect.assert_not_called()
        self.assertTrue(self.c.prep.active)

    def test_old_host_and_new_host_have_separate_capabilities(self):
        tree=ast.parse((test_power.root/'runtime.py').read_text(encoding='utf8'))
        run=next(n for n in tree.body if getattr(n,'name','')=='run_board')
        status=next(n for n in run.body if getattr(n,'name','')=='status')
        phone=Mock(label='Keyra-C3-123456',saved=True,state='KNOWN_LINK',book=None)
        self.v.notice=self.r.trace.note
        env=dict(rest=self.r,vehicle=self.v,presence=phone,json=json,material=self.v.material,prep=self.c.prep)
        exec(compile(ast.Module(body=[status],type_ignores=[]),'status','exec'),env)
        for bits,mode in ((2,3),(258,4),(770,5),(435,4)):
            self.assertTrue(self.c.sync(bits=bits,move=1).endswith(' OK'))
            s=json.loads(env['status']()[7:])
            self.assertEqual(s['m23'],mode)
            self.assertEqual(s['automatic'],bool(bits&1))
            self.assertFalse(self.c.store['auto']&768)

    def test_requires_park_presence_and_explicit_pairing_without_near(self):
        for flags in (512,514,769,771,931,947):
            self.assertEqual('KERR CHECK',self.c.sync(bits=flags,move=1))
        self.assertEqual('KERR CHECK',self.r.usb(self.c.req+'770 1797500000 0'))
        self.c.sync(bits=770,move=2)
        self.c.asleep(28)
        self.ble.gap_scan.assert_not_called()
        self.c.sync(bits=770,move=1)
        self.c.f.now+=300005
        self.c.asleep(27)
        self.ble.gap_scan.assert_not_called()
        self.c.sync(bits=770,move=1)
        self.c.asleep(25,-74)
        self.ble.gap_scan.assert_not_called()
        self.c.asleep(2)
        self.ble.gap_scan.assert_not_called()
        self.c.asleep(1)
        self.assertTrue(self.air.on)
        self.c.sync(bits=2)
        self.assertFalse(self.air.on or self.r.adv)
