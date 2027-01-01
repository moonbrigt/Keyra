from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock
import ast,sys,json
import test_rest, test_power


class SoloTests(TestCase):
    '''No adapter or car. Exercise the production clock, command dispatch, and journal.'''
    def setUp(self):
        t=test_rest.RestTest()
        t.setUp()
        self.addCleanup(t.doCleanups)
        self.t=t
        self.f=t.f
        self.p,self.v,self.r,self.log=t.p,t.v,t.r,t.events
        self.v.queue=[]
        self.v.reader=object()
        self.store={'auto':3}
        t.store.get_i32.side_effect=self.store.__getitem__
        t.store.set_i32.side_effect=self.store.__setitem__
        self.req='KREST ABCD0001 0123456789AB '
        self.assertTrue(self.sync().endswith(' OK'))

    def sync(self,move=0,cursor=0,bits=35):
        return self.r.usb(self.req+'%d 1797500000 %d %d'%(bits,cursor,move))

    def radio(self,rssi,dt=250,available=True):
        self.p.read_rssi.return_value=rssi
        self.f.now+=dt
        self.r.tick(self.f.now,available)

    def leave(self):
        for _ in range(4):self.radio(-83)
        self.assertFalse(self.r.used)

    def enter(self):
        for s in (-70,-65,-63):self.radio(s)
        self.assertIsNotNone(self.r.started)
        self.assertEqual([],self.f.commands)

    def ready(self,rssi=-64):
        self.v.state='READY'
        self.v.handle=4
        self.radio(rssi,20)

    def response(self,result):
        self.v.result=result
        self.v.state='READY'
        self.radio(-62)

    def test_near_phone_during_install_then_car_asleep(self):
        for _ in range(30):self.radio(-63)
        self.assertEqual([],self.f.commands)
        self.leave()
        self.enter()
        self.assertIsNone(self.r.host)
        self.ready()
        self.assertEqual([5],self.f.commands)
        self.assertIn('FAR -83 NO_MOTION',self.sync())
        self.assertTrue(self.sync(cursor=1).endswith(' OK'))
        self.assertEqual('A_UNKNOWN',self.t.module.Events(self.t.dir.name).after(1)[4])
        self.response('UNLOCKED')
        self.assertIn('NEAR -63 A_ACK -',self.sync(cursor=1))
        self.assertEqual('A_ACK',self.t.module.Events(self.t.dir.name).after(1)[4])
        for _ in range(165):self.radio(-60)
        self.assertEqual([5],self.f.commands)

    def test_phone_absent_then_first_approach_without_prior_lock_or_door_frame(self):
        self.f.phone.authenticated=False
        self.radio(-65)
        self.radio(-65,31000)
        self.f.phone.authenticated=True
        self.enter()
        self.ready()
        self.response('REJECTED')
        self.assertIn('A_DENIED',self.sync())
        self.assertEqual([5],self.f.commands)

    def boost(self):
        self.assertTrue(self.sync(1,bits=167).endswith(' OK'))
        self.leave()
        for db in (-79,-77,-75):self.radio(db)
        self.assertTrue(self.r.watch.trend.fast)
        self.v.connect.assert_not_called()

    def test_solo_trend_only_speeds_fresh_stable_samples(self):
        self.boost()
        before=self.r.at
        self.radio(-73,199)
        self.assertEqual(before,self.r.at)
        self.radio(-73,1)
        self.assertEqual(before+200,self.r.at)
        for raw in (-71,-70,-69):self.radio(raw,200)
        self.v.connect.assert_not_called()
        self.radio(-68,199)
        self.v.connect.assert_not_called()
        self.radio(-68,1)
        self.v.connect.assert_called_once()
        self.assertEqual(400,self.r.at-self.r.first)
        self.ready(-71)
        self.assertFalse(self.f.commands)
        for _ in range(8):self.radio(-71)
        self.assertFalse(self.f.commands)
        # The host is still present, so no offline FAR event precedes this attempt.
        self.v.disconnect.assert_called_once()
        self.assertEqual(1,self.log.last)
        self.assertEqual('A_RETURN',self.log.after(0)[4])

    def test_solo_trend_has_no_margin_even_when_legacy_would_assist(self):
        self.assertTrue(self.sync(1,bits=165).endswith(' OK'))
        self.leave()
        for db in range(-79,-70):self.radio(db,220)
        self.assertTrue(self.r.watch.trend.eligible)
        self.assertFalse(self.r.strong)
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)
        self.enter()
        self.ready(-70)
        self.response('UNLOCKED')
        for _ in range(20):self.radio(-68)
        self.assertEqual([5],self.f.commands)
        self.v.connect.assert_called_once()

    def test_solo_trend_requires_new_flag_and_never_acts_by_itself(self):
        for bad in (4,5,7,20,37,39,132,164,166,181,183,260,421+16,4096+4,8192+4):
            self.assertEqual('KERR CHECK',self.sync(1,bits=bad),bad)
        self.assertEqual('KERR CHECK',self.r.usb(self.req+'167 1797500000 0'))
        for normal in (163,179):
            self.sync(1,bits=normal)
            self.leave()
            for db in (-79,-77,-75):self.radio(db)
            self.assertIsNone(self.r.watch.trend)
            before=self.r.at
            self.radio(-73,219)
            self.assertEqual(before,self.r.at)
            self.radio(-73,1)
            self.assertEqual(before+220,self.r.at)
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)

    def test_solo_trend_cancels_on_invalid_input_and_does_not_survive_disable(self):
        self.boost()
        self.radio(0,200)
        self.assertIsNone(self.r.watch.trend)
        for db in (-79,-77,-75):self.radio(db)
        self.assertTrue(self.r.watch.trend.fast)
        self.sync(1,bits=163)
        self.assertIsNone(self.r.watch.trend)
        before=self.r.at
        self.radio(-73,200)
        self.assertEqual(before,self.r.at)
        self.radio(-73,20)
        self.assertEqual(before+220,self.r.at)
        self.assertIsNone(self.r.watch.trend)
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)

    def test_solo_trend_expires_and_resets_on_identity_or_profile_change(self):
        self.boost()
        for _ in range(16):self.radio(-75,200)
        self.assertFalse(self.r.watch.trend.fast)
        for mutate in ('rev','phone'):
            for _ in range(16):self.radio(-75,250)
            for raw in (-76,-74,-72):self.radio(raw)
            self.assertTrue(self.r.watch.trend.fast)
            if mutate=='rev':self.p.tuner.profile.rev+=1
            else:self.f.phone.secure_links+=1
            self.radio(-71,20)
            self.assertFalse(self.r.watch.trend.fast)
            self.assertEqual(1,len(self.r.watch.trend.points))
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)

    def test_solo_trend_saved_independently_and_obeys_parking_pause_and_inhibit(self):
        self.assertTrue(self.sync(1,bits=423).endswith(' OK'))
        self.assertTrue(self.r.mic)
        self.assertEqual(167,self.store['auto'])
        restored=self.t.module.RestWatch(self.p,self.t.store,self.log)
        self.assertEqual(167,restored.bits)
        self.assertTrue(restored.solo)
        self.assertTrue(restored.used)
        self.leave()
        self.sync(2,bits=423)
        for db in (-79,-77,-75,-72,-70,-68,-66,-64):self.radio(db)
        self.assertTrue(self.r.driving)
        self.assertIsNone(self.r.watch.trend)
        self.sync(101,bits=423)
        self.assertFalse(self.r.driving)
        for db in (-79,-77,-75,-72,-70,-68,-66,-64):self.radio(db)
        self.assertTrue(self.r.usb(self.req+'4096 0 0 0').endswith(' OK'))
        self.assertEqual('KERR BUSY',self.sync(1,bits=423))
        self.assertEqual(4096,self.r.bits)
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)

    def test_cannot_act_on_trend_old_or_unstable_samples(self):
        self.sync(bits=51)
        self.leave()
        for s in [-72,-71,-71,-70,-59,-69,-57,-71,-67,-69]:self.radio(s)
        self.radio(-67,1600)
        self.radio(-66,50)
        self.radio(-65,100)
        self.v.connect.assert_not_called()
        self.radio(-66,100)
        self.v.connect.assert_not_called()
        self.radio(-65)
        self.v.connect.assert_called_once()
        self.ready(-71)
        self.assertEqual([],self.f.commands)
        self.v.disconnect.assert_not_called()
        self.assertTrue(self.sync(cursor=1,bits=51).endswith(' OK'))
        for _ in range(6):self.radio(-71)
        self.assertEqual([],self.f.commands)
        self.v.disconnect.assert_called_once()
        self.assertIn('A_RETURN',self.sync())

    def test_brief_dip_requires_a_whole_new_window(self):
        self.leave()
        self.enter()
        self.radio(-73)
        self.ready(-67)
        self.radio(-67)
        self.radio(-67)
        self.assertEqual([],self.f.commands)
        self.radio(-66)
        self.assertEqual([5],self.f.commands)
        self.assertEqual(1,self.v.connect.call_count)
        self.response('UNLOCKED')

    def test_failed_storage_of_motion_veto_forbids_unlock(self):
        self.leave()
        self.t.store.commit.side_effect=OSError('unavailable')
        with self.assertRaises(OSError):self.sync(2)
        for _ in range(12):self.radio(-63)
        self.v.connect.assert_not_called()
        self.assertTrue(self.r.fault)
        self.assertEqual([],self.f.commands)

    def test_live_host_never_cancels_or_duplicates(self):
        self.leave()
        self.enter()
        self.assertFalse(self.r.interrupt('KCAR?'))
        self.r.online()
        self.assertTrue(self.r.interrupt('KHM2? STATEU ABCD0001 123456789ABC 17'))
        self.sync(1)
        self.ready()
        self.assertTrue(self.r.interrupt('KHM2? STATE BUTTON'))
        self.radio(-67,6300)
        self.assertIn('A_UNKNOWN',self.sync())
        self.f.phone.authenticated=False
        self.radio(-60)
        self.f.phone.secure_links+=1
        self.f.phone.authenticated=True
        for _ in range(150):self.radio(-62)
        self.assertEqual([5],self.f.commands)

    def test_drive_cancels_inflight_and_survives_host_loss_and_reboot(self):
        self.leave()
        self.enter()
        self.assertIn('A_DRIVE',self.sync(2))
        self.r=self.t.module.RestWatch(self.p,self.t.store,self.log)
        self.assertTrue(self.r.solo and self.r.driving)
        self.sync(0)
        for _ in range(40):self.radio(-85)
        for _ in range(20):self.radio(-63)
        self.assertEqual([],self.f.commands)
        self.assertEqual(1,self.v.connect.call_count)
        self.sync(1)
        for _ in range(5):self.radio(-61)
        self.assertEqual(1,self.v.connect.call_count)
        self.leave()
        self.enter()
        self.ready()
        self.assertEqual([5],self.f.commands)

    def test_no_replay_after_losing_paired_session(self):
        self.leave()
        self.enter()
        self.f.phone.secure_links+=1
        self.ready()
        for _ in range(35):self.radio(-65)
        self.assertEqual([],self.f.commands)
        self.assertIn('A_LOST',self.sync())

    def test_unauthenticated_or_missing_key_cannot_send(self):
        self.leave()
        self.f.phone.authenticated=False
        for _ in range(10):self.radio(-62)
        self.v.connect.assert_not_called()
        self.f.phone.authenticated=True
        self.v.material=None
        for _ in range(3):self.radio(-62)
        self.assertIn('A_NO_KEY',self.sync())
        self.assertEqual([],self.f.commands)

    def test_button_preempts_before_send(self):
        self.leave()
        self.enter()
        self.assertFalse(self.r.interrupt('KHM2? STATEU BUTTON'))
        self.assertIn('A_CANCEL',self.sync())
        self.ready()
        self.assertEqual([],self.f.commands)

    def test_switch_off_and_pause(self):
        self.leave()
        self.enter()
        self.sync(1201)
        self.assertEqual(35,self.store['auto'])
        for _ in range(6):self.radio(-63)
        self.assertIsNone(self.r.started)
        self.sync(1)
        self.leave()
        self.enter()
        self.sync(bits=0)
        self.assertFalse(self.r.solo)
        self.ready()
        self.assertEqual([],self.f.commands)

    def test_legacy_host_recovery_has_a_valid_direction(self):
        self.sync(bits=3)
        for _ in range(27):self.radio(-62)
        self.assertIn('NEAR -62 HOST -',self.sync(bits=3))

    def test_rearm_after_normal_automatic_lock(self):
        self.p.token='fixture'
        self.p.guarded=self.p.sent=self.p.lock_confirmed=True
        self.radio(-82)
        for _ in range(75):self.radio(-60)
        self.v.connect.assert_not_called()
        for _ in range(6):self.radio(-60)
        self.ready(-60)
        self.assertEqual([5],self.f.commands)

    def test_new_protection_does_not_invalidate_live_press_standby(self):
        self.leave()
        prep=self.p.prep=SimpleNamespace(active=True,valid=lambda:True,poll=self.f.now)
        self.v.state='READY'
        self.v.handle=4
        for _ in range(3):self.radio(-63)
        self.assertEqual([5],self.f.commands)
        self.response('UNLOCKED')
        self.assertTrue(prep.active)
        self.v.disconnect.assert_not_called()
        self.v.connect.assert_not_called()

    def test_journal_failure_stops_before_act(self):
        self.leave()
        self.enter()
        self.log.add=Mock(side_effect=OSError('full'))
        with self.assertRaises(OSError):self.ready()
        self.assertEqual([],self.f.commands)

    def trace(self):
        tree=ast.parse((test_power.root/'runtime.py').read_text(encoding='utf8'))
        node=next(n for n in tree.body if getattr(n,'name','')=='NoticeLog')
        env=dict(time=test_power.power.time)
        exec(compile(ast.Module(body=[node],type_ignores=[]),'trace','exec'),env)
        return env['NoticeLog'](self.r)

    def test_strengthening_throughout_auth_and_last_read_keeps_same_connection(self):
        self.sync(bits=179)
        self.radio(-60,4300)
        self.leave()
        self.assertEqual('FAR',self.log.after(0)[2])
        self.enter()
        for s in [-50,-64,-53,-65,-47,-62,-49,-66]:self.radio(s)
        self.ready(-40)
        self.response('UNLOCKED')
        self.assertIn('A_ACK -2020.2020.2270',self.sync(bits=179,cursor=1))
        self.v.connect.assert_called_once()
        self.v.disconnect.assert_not_called()
        for _ in range(59):self.radio(-49)
        self.v.disconnect.assert_not_called()
        self.radio(-49)
        self.v.disconnect.assert_called_once()
        self.assertEqual([5],self.f.commands)

    def test_queued_during_last_read_rechecks_without_reauth_or_dupes(self):
        self.leave()
        self.enter()
        def queue(handle):
            self.v.queue.append(1)
            return -50
        self.p.read_rssi.side_effect=queue
        self.ready(-45)
        self.assertEqual([],self.f.commands)
        n=self.r.pending
        self.assertIsNotNone(n)
        self.assertTrue(self.sync(cursor=n-1).endswith(' OK'))
        self.radio(-52)
        self.v.queue.clear()
        self.p.read_rssi.side_effect=None
        self.radio(-43)
        self.assertEqual(n,self.r.pending)
        self.v.connect.assert_called_once()
        self.v.disconnect.assert_not_called()
        self.response('REJECTED')
        self.assertEqual(n,self.log.last)
        self.assertIn('A_DENIED',self.sync(cursor=n-1))
        for _ in range(150):self.radio(-54)
        self.assertEqual([5],self.f.commands)

    def test_last_read_dip_restarts_window_not_session(self):
        self.leave()
        self.enter()
        self.ready(-73)
        self.radio(-54)
        self.radio(-47)
        self.assertEqual([],self.f.commands)
        self.radio(-40)
        self.assertEqual([5],self.f.commands)
        self.v.connect.assert_called_once()
        self.v.disconnect.assert_not_called()

    def test_passive_capture_ends_on_drive_hold_and_never_controls(self):
        log=self.trace()
        log.note('3D',self.f.now)
        self.assertIsNone(log.start)
        self.sync(bits=163)
        self.radio(-60,4300)
        self.leave()
        self.assertEqual('FAR',self.log.after(0)[2])
        self.enter()
        self.ready(-52)
        log.tick(self.f.now)
        for _ in range(7):log.note('3D',self.f.now)
        log.note('25',self.f.now)
        self.response('UNLOCKED')
        log.note('EX',self.f.now)
        self.assertIsNotNone(self.r.tail)
        self.sync(2,bits=163)
        self.assertIsNone(self.r.tail)
        log.tick(self.f.now)
        self.v.disconnect.assert_called_once()
        self.assertIn('SCAN 0 ALL 00FA000900'+'3D0000'*7+'250000EX00FA',self.sync(bits=163,cursor=2))
        self.assertEqual([5],self.f.commands)

    def test_absence_of_notifications_and_press_preemption(self):
        log=self.trace()
        self.sync(bits=163)
        self.radio(-60,4300)
        self.leave()
        self.assertEqual('FAR',self.log.after(0)[2])
        self.enter()
        self.ready(-50)
        log.tick(self.f.now)
        self.response('UNLOCKED')
        self.assertFalse(self.r.interrupt('KHM2? ordinary'))
        self.v.disconnect.assert_called_once()
        log.tick(self.f.now)
        self.assertIn('SCAN 0 ALL 00FA000000',self.sync(cursor=2,bits=163))
        self.assertEqual([5],self.f.commands)

    def standby(self,move=1,bits=258):
        from unittest.mock import patch
        with patch.dict(sys.modules,{'bluetooth':Mock(),'dk_codec':Mock(),'time':test_power.power.time}):
            radio=test_power.load('sleep_vehicle','vehicle.py')
        self.prep=radio.PressPrep(self.p)
        self.v.connect.side_effect=lambda button=False:setattr(self.v,'state','AUTHENTICATING')
        self.v.counter=0
        self.r.trace=self.trace()
        # In a multi-cycle test, verify and acknowledge earlier gap summaries first.
        for cursor in range(self.log.last):
            row=self.log.after(cursor)
            self.assertEqual('GAP',row[4])
            self.assertTrue(self.sync(move=move,bits=bits,cursor=cursor).endswith(' '.join(map(str,row))))
        self.assertTrue(self.sync(move=move,bits=bits,cursor=self.log.last).endswith(' OK'))
        self.assertEqual(bool(bits&32),self.r.solo)
        self.assertEqual(bits&~256,self.r.bits)
        self.assertFalse(self.store['auto']&256)

    def asleep(self,count=1,signal=-64,free=True):
        for _ in range(count):
            self.prep.tick(self.f.now+250)
            self.radio(signal,250,free)
            self.r.trace.tick(self.f.now)

    def test_one_passive_session_even_with_near_off_and_freeze(self):
        self.standby(1201)
        self.asleep(18,-74)
        self.asleep(2)
        self.v.connect.assert_not_called()
        self.asleep()
        self.v.connect.assert_called_once_with(True)
        self.v.state='READY';self.v.handle=7
        self.asleep()
        self.r.trace.note('25',self.f.now)
        self.asleep(95)
        self.assertFalse(self.prep.active)
        self.v.disconnect.assert_called_once()
        self.v.connect.assert_called_once()
        self.assertEqual([],self.f.commands)
        self.assertEqual('SCAN',self.log.after(0)[2])
        self.assertIn('250000',self.log.after(0)[5])
        self.assertFalse(self.r.solo)
        self.assertEqual(2,self.r.bits)

    def test_standby_reboots_with_every_repeat_and_exact_millisecond(self):
        self.standby()
        self.asleep(23)
        self.v.state='READY';self.v.handle=7
        self.asleep()
        log=self.r.trace
        start=log.start
        for i in range(60):log.note('3D',start+i)
        log.note('--',start+244)
        log.note('FF',start+246)
        self.asleep(94)
        rows=self.t.module.Events(self.t.dir.name)
        a,b=rows.after(0),rows.after(1)
        self.assertEqual(a[1],b[1])
        self.assertEqual(a[2:5],['SCAN',0,'ALL'])
        self.assertEqual(a[5][4:],'003E00'+''.join('3D%04X'%n for n in range(60)))
        self.assertEqual(b[5][4:],'003E01--00F4FF00F6')
        for cursor,entry in enumerate([a,b]):
            line=self.sync(bits=258,cursor=cursor)
            self.assertLess(len(line),512)
            self.assertTrue(line.endswith(' '.join(map(str,entry))))
        self.assertEqual([],self.f.commands)

    def test_standby_overflow_counts_and_bounds_memory(self):
        self.standby()
        self.asleep(23)
        self.v.state='READY';self.v.handle=7
        self.asleep()
        log=self.r.trace
        for i in range(961):log.note('FF',self.f.now)
        self.asleep(94)
        self.assertEqual([],log.pages)
        self.assertEqual(16,self.log.last)
        self.assertEqual('03C10F'+'FF0000'*60,self.log.after(15)[5][4:])
        self.assertEqual([],self.f.commands)

    def test_reuses_preparation_while_asleep_then_yields_to_live_client(self):
        self.standby()
        line='KPRE ABCD0001 112233445566 AABBCCDDEEFF 7 ON'
        self.assertTrue(self.prep.update(line,True).endswith('BUSY'))
        self.v.state='READY';self.v.handle=6
        self.asleep(30)
        self.assertTrue(self.prep.active)
        self.assertIsNotNone(self.r.span)
        self.v.connect.assert_called_once()
        self.v.disconnect.assert_not_called()
        self.r.online()
        self.assertIsNone(self.r.span)
        self.assertTrue(self.prep.update(line,True).endswith('READY'))
        self.v.connect.assert_called_once()
        self.assertEqual([],self.f.commands)

    def test_drive_hold_or_absent_permission_prevents_sleep_connect(self):
        for bits,move in [(2,1),(258,2),(258,0),(0,1)]:
            self.standby(move,bits)
            self.asleep(40)
            self.v.connect.assert_not_called()
        self.assertEqual([],self.f.commands)
        self.assertEqual('KERR CHECK',self.r.usb(self.req+'258 1797500000 0'))
        self.assertEqual('KERR CHECK',self.r.usb(self.req+'257 1797500000 0 1'))

    def test_missing_or_stale_parking_and_untrusted_samples(self):
        self.standby()
        self.asleep(19,-83)
        self.f.phone.authenticated=False
        self.asleep(5)
        self.f.phone.authenticated=True
        self.asleep(2)
        self.f.phone.secure_links+=1
        self.asleep(2)
        self.f.now+=300001
        self.asleep(6)
        self.v.connect.assert_not_called()
        self.assertEqual([],self.f.commands)

    def test_observation_preempted_without_reconnect(self):
        self.standby()
        self.asleep(20)
        self.assertTrue(self.prep.active)
        self.asleep(free=False)
        self.v.disconnect.assert_called_once()
        self.asleep(15)
        self.v.connect.assert_called_once()
        self.assertFalse(self.prep.active)
        self.assertEqual([],self.f.commands)

    def test_no_standby_read_when_manual_session_in_progress(self):
        self.standby()
        self.v.handle=20
        self.v.state='READY'
        self.asleep(45)
        self.v.connect.assert_not_called()
        self.v.disconnect.assert_not_called()
        self.assertEqual([],self.f.commands)

    def gap_row(self):
        self.r.online()
        self.r.trace.tick(self.f.now)
        self.r.trace.tick(self.f.now)
        rows=[self.log.after(i) for i in range(self.log.last)]
        gaps=[e for e in rows if e and e[4]=='GAP']
        gaps=[e for e in gaps if not e[5].endswith('.256')]
        self.assertEqual(1,len(gaps))
        self.assertEqual(['SCAN',0],gaps[0][2:4])
        self.assertFalse(self.r.solo)
        self.assertEqual([],self.f.commands)
        return gaps[0][-1].split('.')

    def test_missing_observation_wait_causes_accumulate_only_during_usb_gap(self):
        self.standby(move=0)
        self.asleep(20)
        self.r.park=self.f.now
        self.f.phone.authenticated=False
        self.asleep(3)
        self.f.phone.authenticated=True
        self.asleep(2,-83)
        self.asleep(2,127)
        self.asleep(2,free=False)
        self.f.now+=300001
        self.asleep(2)
        self.v.connect.assert_not_called()
        mask,lease,ready,stage,end,reason=self.gap_row()
        self.assertEqual(2|64|16384|32768|8|4,int(mask))
        self.assertEqual(('-1','-1','NONE','0'),(lease,ready,stage,reason))
        self.assertEqual(2,self.log.last)
        self.assertTrue(self.log.after(0)[5].endswith('.256'))
        self.assertGreater(int(end),300000)

    def test_wait_survives_restart_and_later_success_still_works(self):
        self.standby()
        self.asleep(170,-90)
        db=self.t.module.Events(self.t.dir.name)
        self.assertEqual(1,db.last)
        self.assertEqual('16384.-1.-1.NONE.20000.256',db.after(0)[5])
        self.v.connect.assert_not_called()
        self.asleep(4)
        self.v.state='READY';self.v.handle=4
        self.asleep(100)
        self.assertEqual('ALL',self.log.after(1)[4])
        self.assertEqual('1024',self.gap_row()[-1])
        self.assertEqual(3,self.log.last)
        self.v.connect.assert_called_once()

    def test_early_failure_saved_before_usb_returns_and_no_spam(self):
        self.standby()
        self.v.connect.side_effect=OSError()
        self.asleep(130)
        db=self.t.module.Events(self.t.dir.name)
        self.assertEqual(1,db.last)
        self.assertTrue(db.after(0)[5].endswith('.8192'))
        self.assertEqual('8192',self.gap_row()[-1])
        self.assertEqual(1,self.log.last)
        self.v.connect.assert_called_once()

    def test_no_gap_notice_for_regular_usb_or_disabled_standby(self):
        self.standby()
        for i in range(6):
            self.asleep(4)
            self.sync(bits=258)
        self.sync(bits=2)
        self.asleep(40)
        self.assertIsNone(self.r.gap)
        self.assertEqual(0,self.log.last)

    def test_drive_hold_explained_without_link(self):
        self.standby(move=2)
        self.asleep(25)
        self.assertEqual('1',self.gap_row()[0])
        self.v.connect.assert_not_called()

    def test_auth_timeout_keeps_stage_when_prep_cancels(self):
        self.standby()
        self.asleep(23)
        self.v.state='TIMEOUT'
        self.radio(-61)
        self.r.trace.tick(self.f.now)
        self.asleep(10)
        mask,lease,ready,stage,end,reason=self.gap_row()
        self.assertGreaterEqual(int(lease),0)
        self.assertEqual(('-1','AUTHENTICATING_TIMEOUT','4096'),(ready,stage,reason))
        self.v.connect.assert_called_once()
        self.assertEqual(1,self.log.last)

    def test_gap_preemption_after_auth_and_zero_notice_are_distinct(self):
        self.standby()
        self.asleep(24)
        self.v.state='READY';self.v.handle=7
        self.asleep(5)
        self.asleep(1,free=False)
        self.asleep(3)
        mask,lease,ready,stage,end,reason=self.gap_row()
        self.assertTrue(0<=int(lease)<int(ready)<int(end))
        self.assertEqual(('READY','8'),(stage,reason))
        self.assertEqual('ALL',self.log.after(0)[4])
        self.assertEqual('000000',self.log.after(0)[5][4:])
        self.v.connect.assert_called_once()

    def test_field_changes_preserve_milliseconds_and_dont_save_frames(self):
        self.standby()
        self.asleep(23)
        self.v.state='READY';self.v.handle=7
        self.asleep()
        log=self.r.trace
        stamp=log.start
        base=bytes(range(1,15))
        altered=bytes([base[0]^128])+base[1:-1]+bytes([base[-1]^3])
        log.note('3D',stamp+44,base)
        log.note('24',stamp+60)
        log.note('3D',stamp+2594,altered)
        log.note('3D',stamp+2640,base)
        log.note('3D',stamp+2641,base)
        self.asleep(91)
        self.assertIsNone(log.prev)
        self.assertEqual([],log.diffs)
        db=self.t.module.Events(self.t.dir.name)
        self.assertEqual(2,db.last)
        a,b=db.after(0),db.after(1)
        self.assertEqual(a[1],b[1])
        self.assertEqual(('ALL','D3'),(a[4],b[4]))
        change='80'+'00'*12+'03'
        self.assertEqual(b[5][4:],'000400002C'+'00'*14+'0A22'+change+'0A50'+change+'0A51'+'00'*14)
        self.assertNotIn(base.hex().upper(),b[5])
        self.assertNotIn(altered.hex().upper(),b[5])
        self.assertEqual('1024',self.gap_row()[-1])
        self.assertEqual([],self.f.commands)

    def test_field_pages_bound_and_new_link_resets_baseline(self):
        self.standby()
        self.asleep(23)
        self.v.state='READY';self.v.handle=7
        self.asleep()
        log=self.r.trace
        for n in range(81):log.note('3D',log.start+n,bytes([n])*14)
        self.v.reader=object()
        log.tick(self.f.now+100)
        self.assertEqual(10,self.log.last)
        tail=self.log.after(9)
        self.assertEqual('D3',tail[4])
        self.assertEqual('005107',tail[5][4:10])
        self.assertEqual(330,len(tail[5]))
        log.note('3D',self.f.now+101,b'\xff'*14)
        self.asleep(92)
        self.assertEqual('0000'+'00'*14,self.log.after(11)[5][10:])
        self.assertEqual([],self.f.commands)

    def test_bounded_status_and_explicit_opt_in(self):
        tree=ast.parse((test_power.root/'runtime.py').read_text(encoding='utf8'))
        run=next(n for n in tree.body if getattr(n,'name','')=='run_board')
        status=next(n for n in run.body if getattr(n,'name','')=='status')
        presence=SimpleNamespace(label='Keyra-C3-123456',saved=True,state='KNOWN_LINK',diag=255,next_adv=None,
            book=SimpleNamespace(info=lambda:'00000004.00000001.00000002.00000003.00000004 1 UNCERTAIN 0123456789AB 4'))
        self.v.state='CHARACTERISTIC_MISSING'
        self.v.result='UNCONFIRMED'
        env=dict(presence=presence,vehicle=self.v,rest=self.r,material=self.v.material,json=json,prep=SimpleNamespace(active=False))
        exec(compile(ast.Module(body=[status],type_ignores=[]),'status','exec'),env)
        frame=env['status']()
        self.assertLessEqual(len(frame),512)
        self.assertIn('all24',json.loads(frame[7:]))
        self.assertEqual(0,json.loads(frame[7:])['t'])
        self.assertEqual(1,json.loads(frame[7:])['q'])
        self.sync(1,bits=167)
        active=env['status']()
        self.assertLessEqual(len(active),512)
        self.assertEqual(1,json.loads(active[7:])['t'])
        self.assertEqual(1,json.loads(active[7:])['q'])
        self.sync(1,bits=179)
        self.assertEqual(0,json.loads(env['status']()[7:])['t'])
        self.assertEqual(255,json.loads(frame[7:])['p'])
        presence.next_adv=0
        self.assertEqual(-1,json.loads(env['status']()[7:])['p'])
        self.assertTrue(json.loads(frame[7:])['automatic'])
        self.assertFalse(json.loads(frame[7:])['hold'])
        self.sync(2)
        self.assertTrue(json.loads(env['status']()[7:])['hold'])
        self.sync(bits=3)
        self.assertFalse(json.loads(env['status']()[7:])['automatic'])
        self.assertEqual('KERR CHECK',self.r.usb(self.req+'35 1797500000 0'))
        self.assertEqual('KERR CHECK',self.r.usb(self.req+'35 1797500000 0 4'))
