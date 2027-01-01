"""Simulate real time and the car sleep boundary. No radio or car."""
from unittest import TestCase
import test_solo


class ReviewTests(TestCase):
    def setUp(self):
        c=self.c=test_solo.SoloTests()
        c.setUp()
        self.addCleanup(c.doCleanups)
        self.p,self.v,self.r,self.f=c.p,c.v,c.r,c.f
        self.q=c.r.review
        self.p.read_rssi.return_value=-86
        self.p.owner=self.f.phone.secure_links
        self.p.revision=self.p.tuner.profile.rev
        self.p.retry_key=self.v.material
        self.p.bits=94
        self.p.token=c.t.f.ticket
        self.p.state_only=True
        self.p.unlocking=False
        self.p.finish('FINAL_OFF')
        self.request='KRV '+self.p.token
        self.c.sync(bits=2050,move=1)

    def arm(self,kind='A'):
        self.p.button=kind=='M'
        if self.p.button:
            self.p.bits=7
            self.p.finish('LOCKED_OFF')
        self.assertEqual(self.request+' OK',self.q.arm(self.request+' '+kind))

    def step(self,ms,host=False):
        for _ in range(ms//200):
            self.f.now+=200
            if host:self.r.online()
            self.r.tick(self.f.now,True)
        self.assertEqual([],self.f.commands)

    def result(self,code):
        rows=[self.c.log.after(i) for i in range(self.c.log.last)]
        results=[r for r in rows if r[2]=='RV']
        self.assertEqual([code],[r[4] for r in results])
        return results[0]

    def test_sampling_change_preserves_away_review_and_original_deadline(self):
        self.c.sync(bits=3072+419,move=1)
        self.arm()
        start=self.q.start
        for flags in (423,419,423):
            self.step(4000,True)
            self.c.sync(bits=3072+flags,move=1)
            self.assertEqual((flags&255,True),(self.r.bits,self.r.mic))
            self.assertEqual(('A',start),(self.q.kind,self.q.start))
        self.step(107800)
        self.v.connect.assert_not_called()
        self.step(200)
        self.v.connect.assert_called_once()
        self.assertEqual([],self.f.commands)

    def test_sampling_only_is_neutral_but_other_settings_still_cancel_review(self):
        self.c.sync(bits=3072+419,move=1)
        self.arm('M')
        self.c.sync(bits=3072+423,move=1201)
        self.assertEqual('M',self.q.kind)
        self.c.sync(bits=3072+421,move=1201)
        self.assertIsNone(self.q.kind)
        self.v.connect.assert_not_called()
        self.assertEqual([],self.f.commands)

    def test_lock_sleep_15_seconds_new_frame_then_reboot_and_import(self):
        self.arm()
        self.step(15000,True)
        self.step(104800)
        self.v.connect.assert_not_called()
        self.step(200)
        self.v.connect.assert_called_once()
        self.v.state='READY';self.v.handle=7
        self.step(400)
        self.v.on_condition(bytes([61,0,0,1,85,161,42])+bytes(9))
        self.step(3000)
        self.step(3000)
        row=self.result('AREAD')
        self.assertEqual('01AA955',row[5].split('.')[1])
        self.assertEqual(row,self.c.t.module.Events(self.c.t.dir.name).after(row[0]-1))
        self.assertIn('RV -86 AREAD',self.c.sync(bits=2050,cursor=row[0]-1))
        self.assertIsNone(self.q.kind)
        self.assertFalse(self.r.review.arm(self.request+' A').endswith(' OK'))

    def test_micro_while_frozen_and_no_frame(self):
        self.arm('M')
        self.c.sync(bits=3074,move=1201)
        self.step(120000)
        self.v.state='READY';self.v.handle=7
        self.step(3600)
        self.assertTrue(self.result('MREAD')[5].endswith('.-'))

    def test_new_link_cannot_resume_old_timer(self):
        self.arm();self.step(22000)
        self.f.phone.secure_links+=1
        self.step(100000)
        self.v.connect.assert_not_called();self.result('ALOST')

    def test_turn_back_and_invalid_rssi(self):
        self.arm();self.step(20000)
        self.p.read_rssi.return_value=-60
        self.step(5000)
        self.result('ABACK')
        self.v.connect.assert_not_called()

    def test_approach_first_records_return_without_touching_new_connection(self):
        # 220 ms approach sampling can win a race against the 400 ms review.
        for step in (40,100,200):
            with self.subTest(step=step):
                self.setUp()
                self.p.tuner.profile.near=70
                self.p.tuner.profile.far=75
                self.c.sync(bits=2483,move=1)
                self.arm()
                start=self.f.now
                for elapsed in range(0,32500,step):
                    self.f.now=start+elapsed
                    self.p.read_rssi.return_value=-84 if elapsed<30000 else -62
                    if elapsed<15000 and elapsed%1000==0:
                        self.c.sync(bits=3507,move=1)
                    self.r.tick(self.f.now,True)
                    if not self.q.kind:break
                self.assertLess(elapsed,32000)
                self.assertEqual(-62,self.result('ABACK')[3])
                self.assertEqual([],self.f.commands)
                if step<200:
                    self.assertIsNotNone(self.r.started)
                    self.v.connect.assert_called_once_with()
                    self.v.disconnect.assert_not_called()

    def test_unrelated_operations_never_report_return(self):
        for case in ('not_solo','never_left','other_operation','driving','new_key','new_ticket','link_lost'):
            with self.subTest(case=case):
                self.setUp()
                self.c.sync(bits=2050 if case=='not_solo' else 2483,move=1)
                self.arm('M' if case=='never_left' else 'A')
                self.r.started=self.f.now
                self.r.last='NEAR'
                self.r.signal=-62
                if case=='driving':self.r.driving=True
                if case=='new_key':self.v.material=object()
                if case=='new_ticket':self.p.token='changed'
                if case=='link_lost':self.f.phone.authenticated=False
                self.q.tick(self.f.now,case!='other_operation')
                self.result('MCHANGE' if case=='never_left' else 'ALOST' if case=='link_lost' else 'ACHANGE')
                self.assertEqual([],self.f.commands)
                self.v.connect.assert_not_called()
                self.v.disconnect.assert_not_called()

    def test_gap_stops_timer(self):
        self.arm();self.step(4000)
        self.f.now+=3000;self.step(400)
        self.result('ALOST')

    def test_not_far_at_deadline(self):
        self.arm();self.step(119000);self.p.read_rssi.return_value=-76
        self.step(2000);self.result('AWEAK')
        self.v.connect.assert_not_called()

    def test_host_keeps_online_authority(self):
        self.arm();self.step(122000,True)
        self.v.connect.assert_not_called()
        self.assertEqual(0,self.c.log.last)
        self.assertIsNone(self.q.kind)

    def test_host_disarms_when_disabled_or_moving(self):
        for flags,motion in [(2050,1),(3074,2)]:
            self.setUp()
            self.arm();self.step(10000)
            self.c.sync(bits=flags,move=motion)
            self.assertIsNone(self.q.kind)
            self.v.connect.assert_not_called()

    def test_guard_direction_and_exact_token(self):
        for bad in [' M',' A 0',' A A',' AA','']:
            self.assertEqual('KERR CHECK',self.q.arm(self.request+bad))
        self.p.unlocking=True
        self.assertEqual('KERR CHECK',self.q.arm(self.request+' A'))
        self.p.unlocking=False;self.f.now+=1800
        self.assertEqual('KERR CHECK',self.q.arm(self.request+' A'))

    def test_existing_vehicle_link_not_interrupted(self):
        self.arm();self.step(119000);self.v.handle=8
        self.step(2200);self.result('ABUSY')
        self.v.disconnect.assert_not_called();self.v.connect.assert_not_called()

    def test_expired_auth_and_busy(self):
        self.arm();self.step(132000)
        self.result('AAUTH')
        self.v.disconnect.assert_called_once()

    def test_fresh_signal_over_read_window(self):
        self.arm();self.step(120200)
        self.f.phone.authenticated=False
        self.step(200);self.result('ALOST')
        self.v.disconnect.assert_called_once()

    def test_live_departure_dispatch_handoff_and_cold_host(self):
        from unittest.mock import patch
        import sys,test_power,test_departure_v2
        flow=test_departure_v2.DepartureV2Tests()
        flow.start(94,True);flow.complete()
        v,p,f=flow.v,flow.p,flow.f
        with patch.dict(sys.modules,handle=test_power.handle,time=flow.r.clock):
            mod=test_power.load('integration_rest','rest.py')
        v.reader=object()
        v.connect.side_effect=lambda button=False:setattr(v,'state','AUTHENTICATING')
        v.deadline=None
        v.queue=[]
        p.read_rssi.return_value=-83
        r=mod.RestWatch(p,self.c.t.store,self.c.log)
        flow.r.dispatch.__globals__['rest']=r
        request=self.c.req+'2483 1797500000 0 1'
        self.assertTrue(flow.r.dispatch(request).endswith(' OK'))
        key='KRV '+f.ticket
        self.assertEqual(key+' OK',flow.r.dispatch(key+' A'))
        for tick in range(620):
            if tick<75 and tick%5==0:
                flow.r.dispatch(request.replace('2483','3507'))
            f.now+=200
            r.tick(f.now,True)
            if v.state=='AUTHENTICATING':
                v.state='READY';v.handle=8
        self.assertEqual([9,12,7],f.commands)
        self.result('AREAD')
        self.assertIsNone(r.review.kind)

    def test_solo_yield_reason_distinct_from_busy(self):
        self.c.standby(bits=435)
        self.c.sync(bits=2483,move=1)
        self.assertEqual(179,self.r.bits)
        self.assertTrue(self.r.extra)
        self.r.used=False
        self.c.asleep(110,-87)
        self.r.online()
        self.r.trace.tick(self.f.now)
        self.assertTrue(self.r.solo)
        gaps=[row for i in range(self.c.log.last) if (row:=self.c.log.after(i))[4]=='GAP']
        self.assertEqual(2,len(gaps))
        for row in gaps:self.assertTrue(int(row[5].split('.')[0])&65536)
        self.v.connect.assert_not_called()

    def test_real_button_and_feedback_register_only_lock(self):
        import sys,test_prep,test_power
        from unittest.mock import patch
        for report,outcome in [('U111A','LOCKED'),('L111A','UNLOCKED')]:
            flow=test_prep.PrepareTests()
            flow.setUp();flow.start(bits=3)
            self.assertEqual('CONNECTING',flow.press(report,bits=3))
            flow.signal()
            locked=outcome=='LOCKED'
            self.assertEqual('LOCKING' if locked else 'UNLOCKING',flow.f.event('KHF2',report,3))
            flow.v.state='READY';flow.v.result=outcome
            flow.p.tick()
            self.assertEqual(outcome,flow.f.event('KHF2','L111A' if locked else 'U111A',3))
            with patch.dict(sys.modules,handle=test_power.handle,time=flow.clock):
                mod=test_power.load('integration_button','rest.py')
            r=mod.RestWatch(flow.p,self.c.t.store,self.c.log)
            flow.dispatch.__globals__['rest']=r
            self.assertTrue(flow.dispatch(self.c.req+'2483 1797500000 0 1201').endswith(' OK'))
            key='KRV '+flow.f.ticket
            self.assertEqual(key+' OK' if locked else 'KERR CHECK',flow.dispatch(key+' M'))
            self.assertEqual('M' if locked else None,r.review.kind)
            self.assertEqual([7 if locked else 5],flow.f.commands)


    def test_no_material_no_ticket_or_no_current_options(self):
        self.p.retry_key=self.v.material=None
        self.assertEqual('KERR CHECK',self.q.arm(self.request+' A'))
        self.p.token=None
        self.assertEqual('KERR CHECK',self.q.arm(self.request+' A'))

    def test_review_relinquishes_link_before_host_uses_it(self):
        self.arm()
        self.step(120200)
        self.assertTrue(self.q.reading)
        self.step(200,True)
        self.result('AHOST')
        self.v.disconnect.assert_called_once()
        self.assertFalse(self.q.reading)

    def test_preempt_read_and_never_disconnect_replacement(self):
        self.arm()
        self.step(120200)
        self.v.reader=object()
        self.r.tick(self.f.now,False)
        self.result('ACHANGE')
        self.v.disconnect.assert_not_called()
        self.assertEqual([],self.f.commands)

    def test_late_ack_and_stale_timer_are_not_actions(self):
        self.p.finish('UNCONFIRMED')
        self.arm()
        self.assertEqual('KERR CHECK',self.q.arm(self.request+' A'))
        self.step(119800)
        self.f.now+=1820
        self.step(200)
        self.result('ALATE')
        self.v.connect.assert_not_called()

    def test_sleep_before_due_and_late_last_heartbeat_dont_drop_review(self):
        self.arm();self.step(117000,True);self.step(3000)
        self.v.connect.assert_not_called()
        self.step(1400)
        self.v.connect.assert_called_once()
        self.v.state='READY';self.v.handle=7
        self.step(3400)
        self.result('AREAD')

    def test_cold_host_replaces_old_timer_without_replaying(self):
        self.arm();self.step(62000)
        self.c.sync(bits=2050,move=1)
        self.result('AHOST')
        self.step(64000)
        self.v.connect.assert_not_called()
        self.assertIsNone(self.q.kind)

    def test_unnegotiated_keep_cannot_arm_a_review(self):
        request=self.c.req+'1026 1797500000 0 1'
        self.assertEqual('KERR CHECK',self.r.usb(request))
        self.assertIsNone(self.q.kind)

    def test_two_report_timeouts_retire_power_ticket_before_read_only_review(self):
        from unittest.mock import patch
        import sys,test_power,test_departure_v2
        flow=test_departure_v2.DepartureV2Tests()
        flow.start(94,True)
        v,p,f=flow.v,flow.p,flow.f
        v.state='READY'
        p.tick()
        self.assertEqual('BEFORE',flow.feedback('VERIFY'))
        f.now+=220
        self.assertEqual('POWERING',flow.feedback('BEFORE'))
        f.ack('POWER_ACK')
        self.assertEqual('OFF_ACK',p.phase)
        f.now+=400+135+400
        self.assertEqual('KHA2 '+f.ticket+' UNCONFIRMED',flow.r.dispatch('KHX2 '+f.ticket))
        self.assertEqual([9],f.commands)
        with patch.dict(sys.modules,handle=test_power.handle,time=flow.r.clock):
            mod=test_power.load('integration_two_slow_reads','rest.py')
        v.reader=object()
        v.connect.side_effect=lambda button=False:setattr(v,'state','AUTHENTICATING')
        v.deadline=None;v.queue=[]
        p.read_rssi.return_value=-85
        r=mod.RestWatch(p,self.c.t.store,self.c.log)
        flow.r.dispatch.__globals__['rest']=r
        self.assertTrue(flow.r.dispatch(self.c.req+'2050 1797500000 0 1').endswith(' OK'))
        key='KRV '+f.ticket
        self.assertEqual(key+' OK',flow.r.dispatch(key+' A'))
        self.assertEqual('KERR CHECK',flow.r.dispatch(key+' A'))
        for i in range(620):
            f.now+=200
            r.tick(f.now,True)
            if v.state=='AUTHENTICATING':
                v.state='READY';v.handle=8
        self.assertEqual([9],f.commands)
        self.result('AREAD')
