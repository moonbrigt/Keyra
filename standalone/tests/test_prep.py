"""Bench replay only. No adapter or device is opened."""
import sys
from unittest import TestCase
from unittest.mock import Mock, patch
import test_power as fixtures
import ast
from types import SimpleNamespace


class PrepareTests(TestCase):
    def setUp(self):
        self.f=fixtures.PowerTests()
        self.f.setUp()
        self.p=self.f.link
        self.v=self.f.car
        self.p.tuner.profile.far=90
        self.p.read_rssi=Mock(return_value=-64)
        self.v.counter=0
        self.clock=fixtures.power.time
        with patch.dict(sys.modules,{'bluetooth':Mock(),'dk_codec':Mock(),'time':self.clock}):
            radio=fixtures.load('prepared_vehicle','vehicle.py')
        self.prep=radio.PressPrep(self.p)
        self.client='112233445566'
        self.v.connect.side_effect=self.connect
        self.v.disconnect.side_effect=self.disconnect
        self.v.material={'fixture':True}
        self.v.stages=[]
        self.f.digest=''
        tree=ast.parse((fixtures.root/'runtime.py').read_text('utf8'))
        run=next(n for n in tree.body if getattr(n,'name','')=='run_board')
        cmd=next(n for n in run.body if getattr(n,'name','')=='command')
        context=dict(rest=Mock(),prep=self.prep,vehicle=self.v,power=self.p,tuner=self.p.tuner,
                     provision=SimpleNamespace(active=lambda:False),link=SimpleNamespace(busy=lambda:False),
                     presence=SimpleNamespace(book=None),status=lambda:'STATUS',
                     provision_available=lambda:self.v.handle is None and self.v.state=='IDLE')
        exec(compile(ast.Module(body=[cmd],type_ignores=[]),'dispatch','exec'),context)
        self.dispatch=context['command']

    def connect(self,button):
        self.v.state='SCANNING'

    def disconnect(self):
        self.v.state='IDLE'
        self.v.handle=None

    def ping(self,bits=3,ms=600):
        self.f.now+=ms
        return self.dispatch('KPRE ABCD0001 '+self.client+' AABBCCDDEEFF '+str(bits)+(' ON' if bits else ' OFF')).split()[-1]

    def start(self,ready=True,bits=3):
        self.assertEqual(self.ping(bits),'BUSY')
        self.assertEqual(self.v.connect.call_count,1)
        if ready:
            self.v.state='READY';self.v.handle=5
            self.assertEqual(self.ping(bits),'READY')
        self.assertEqual(self.f.commands,[])

    def press(self,report='L111A',client=None,bits=3):
        method='STATEU' if bits&1 else 'STATE'
        ticket=self.dispatch('KHM2? '+method+' BUTTON '+(client or self.client))
        self.assertTrue(ticket.startswith('KHT2 '),ticket)
        self.f.ticket=ticket[5:]
        return self.dispatch('KHM2 '+self.f.ticket+' '+str(bits)+' '+report).split()[-1]

    def signal(self):
        self.p.tick()
        self.assertEqual(self.p.phase,'PROXIMITY')
        self.assertFalse(self.p.sent)
        self.f.now+=135;self.p.tick()

    def test_prepared_both_directions_still_require_post_press_read_and_feedback(self):
        for report,bits in [('L111A',3),('L111D',1),('R111A',3),('U111D',2),('R111A',7)]:
            with self.subTest(report=report,bits=bits):
                self.setUp();self.start(bits=bits)
                self.p.read_rssi.reset_mock()
                self.p.read_rssi.return_value=-98
                self.assertEqual(self.press(report,bits=bits),'CONNECTING')
                self.assertFalse(self.prep.active)
                self.assertEqual(self.v.connect.call_count,1)
                self.assertEqual(self.p.read_rssi.call_count,0)
                self.signal()
                self.assertEqual(self.p.read_rssi.call_count,1)
                self.assertEqual(self.p.phase,'VERIFY')
                self.assertFalse(self.f.commands)
                unlocking=report[0]=='L'
                expected='UNLOCKING' if unlocking else 'LOCKING'
                self.assertEqual(self.f.event('KHF2',report,bits),expected)
                self.assertEqual(self.f.commands,[5 if unlocking else 7])
                self.v.state='READY';self.v.result='UNLOCKED' if unlocking else 'LOCKED'
                self.p.tick()
                self.assertEqual(self.p.phase,'VERIFY_UNLOCK' if unlocking else 'VERIFY_LOCK')

    def test_driving_for_45_minutes_then_unlock_and_lock_without_reauth(self):
        self.start()
        for _ in range(2700):
            self.assertEqual(self.ping(ms=1000),'READY')
        self.assertFalse(self.f.commands)
        self.p.read_rssi.assert_not_called()
        for initial,final,cmd,outcome in [('L111A','U111A',5,'UNLOCKED'),('U111A','L111A',7,'LOCKED')]:
            self.assertEqual(self.press(initial),'CONNECTING')
            self.signal()
            self.assertEqual(self.f.event('KHF2',initial,3),'UNLOCKING' if cmd==5 else 'LOCKING')
            self.assertEqual(self.f.commands[-1],cmd)
            self.v.counter+=1
            self.v.state='READY';self.v.result=outcome
            self.p.tick()
            self.assertEqual(self.f.event('KHF2',final,3),outcome)
            self.assertTrue(self.prep.active)
            self.assertFalse(self.p.owned)
            self.assertEqual(self.ping(ms=1100),'READY')
        self.assertEqual(self.v.counter,2)
        self.assertEqual(self.f.commands,[5,7])
        self.v.disconnect.assert_not_called()
        self.v.connect.assert_called_once_with(True)

    def test_driving_or_door_open_never_commands(self):
        self.start()
        for bad in ('L011D','L101D','L110D','U011A','U101A','U110A'):
            self.assertNotEqual(self.press(bad),'CONNECTING')
            self.assertIsNone(self.prep.ticket)
            self.assertEqual(self.ping(),'READY')
        self.assertFalse(self.f.commands)

    def test_rejected_or_expired_connection_does_not_wake_again(self):
        for cause in ('TIMEOUT','AUTH_REJECTED','IDLE','ERROR'):
            self.setUp();self.start()
            self.v.state=cause;self.v.handle=None
            self.prep.tick(self.f.now)
            for _ in range(100):self.assertEqual(self.ping(),'DONE')
            self.assertEqual(self.v.connect.call_count,1)
            self.assertEqual(self.press(),'CONNECTING')
            self.assertEqual(self.v.connect.call_count,2)
            self.assertEqual(self.v.state,'SCANNING')
            self.assertFalse(self.f.commands)

    def test_cold_physical_press_after_disconnect_restores_standby_only_on_success(self):
        self.start()
        self.v.handle=None;self.v.state='DISCONNECTED'
        self.prep.tick(self.f.now)
        self.assertEqual(self.ping(),'DONE')
        self.assertEqual(self.press(),'CONNECTING')
        self.p.tick()
        self.assertEqual(self.p.phase,'CONNECTING')
        self.assertEqual(self.v.state,'SCANNING')
        self.assertFalse(self.f.commands)
        self.v.state='READY';self.v.handle=17
        self.signal()
        self.assertEqual(self.f.event('KHF2','L111A',3),'UNLOCKING')
        self.v.state='READY';self.v.result='UNLOCKED';self.p.tick()
        self.assertFalse(self.prep.active)
        self.assertEqual(self.f.event('KHF2','R111A',3),'VERIFY_UNLOCK')
        self.f.now+=200
        self.assertEqual(self.f.event('KHF2','R111A',3),'SIDE_UNLOCKED')
        self.assertEqual(self.ping(ms=1100),'READY')
        self.assertEqual(self.press('R111A'),'CONNECTING')
        self.assertEqual(self.v.connect.call_count,2)
        self.signal()
        self.assertEqual(self.f.event('KHF2','R111A',3),'LOCKING')
        self.assertEqual(self.f.commands,[5,7])

    def approach(self,client=None):
        for _ in range(2):
            self.f.now+=600
            answer=self.dispatch('KRNG? ABCD0001 '+self.client+' 5566778899AA')
        self.assertEqual(answer.split()[4],'NEAR')
        ticket=self.dispatch('KHM2? STATEU ABCD0001 '+answer.split()[3]+' 17 '+(client or self.client))
        self.assertTrue(ticket.startswith('KHT2 '),ticket)
        self.f.ticket=ticket[5:]
        return self.dispatch('KHM2 '+self.f.ticket+' 17 L111A').split()[-1]

    def test_shared_approach_keeps_current_vehicle_for_next_button(self):
        for ready in (True,False):
            self.setUp()
            self.start(ready=ready)
            if not ready:self.v.state='AUTHENTICATING'
            self.assertEqual(self.approach(),'CONNECTING')
            if not ready:
                self.p.tick();self.assertEqual(self.p.phase,'CONNECTING')
                self.assertFalse(self.f.commands)
                self.v.state='READY';self.v.handle=4
            self.signal()
            self.assertEqual(self.p.phase,'PROXIMITY')
            self.f.now+=230;self.p.tick()
            self.assertEqual(self.p.phase,'VERIFY')
            self.assertFalse(self.f.commands)
            self.assertEqual(self.f.event('KHF2','L111A',17),'UNLOCKING')
            self.f.ack('UNLOCKED')
            self.assertEqual(self.f.event('KHF2','U111A',17),'UNLOCKED')
            self.assertEqual(self.f.commands,[5])
            for _ in range(31):self.assertEqual(self.ping(ms=1000),'READY')
            self.assertEqual(self.press('U111A'),'CONNECTING')
            self.signal()
            self.assertEqual(self.f.event('KHF2','U111A',3),'LOCKING')
            self.assertEqual(self.f.commands,[5,7])
            self.v.disconnect.assert_not_called()
            self.assertEqual(self.v.connect.call_count,1)

    def test_shared_approach_never_grants_authority_or_starts_extra_wakes(self):
        for change in ('client','auth','phone','signal','door','vehicle'):
            self.setUp();self.start(ready=change!='auth')
            if change=='vehicle':
                self.v.state='DISCONNECTED';self.v.handle=None
                self.prep.tick(self.f.now)
                for _ in range(5):self.assertEqual(self.ping(),'DONE')
                self.assertEqual(self.v.connect.call_count,1)
            self.assertEqual(self.approach('FF3322110011' if change=='client' else None),'CONNECTING')
            if change in ('vehicle','client'):
                self.assertEqual(self.v.connect.call_count,2)
                self.assertEqual(self.v.state,'SCANNING')
            elif change=='auth':
                self.v.state='AUTH_REJECTED';self.p.tick()
                self.assertEqual(self.p.phase,'AUTH_FAILED')
                self.assertFalse(self.prep.active)
            elif change=='phone':
                self.f.phone.secure_links+=1;self.p.tick()
                self.assertEqual(self.p.phase,'CHANGED')
            else:
                if change=='signal':self.p.read_rssi.return_value=-94
                self.signal()
                self.f.now+=230;self.p.tick()
                if change=='signal':
                    self.assertEqual(self.p.phase,'PROXIMITY')
                else:self.assertEqual(self.f.event('KHF2','L110A',17),'NOT_PARKED')
            self.assertFalse(self.f.commands)

    def test_auto_never_uses_or_rebooks_a_physical_link(self):
        self.start()
        for _ in range(2):
            self.f.now+=600
            answer=self.dispatch('KRNG? ABCD0001 '+self.client+' 5566778899AA')
        self.assertEqual(answer.split()[4],'NEAR')
        ticket=self.dispatch('KHM2? STATEU ABCD0001 '+answer.split()[3]+' 17')
        self.assertTrue(ticket.startswith('KHT2 '),ticket)
        self.assertFalse(self.prep.active or self.prep.lent)
        self.v.disconnect.assert_called_once()
        first=self.dispatch('KHM2 '+ticket[5:]+' 17 L111D')
        self.assertEqual(first.split()[-1],'CONNECTING')
        self.assertEqual(self.v.connect.call_count,2)
        self.assertEqual(self.v.state,'SCANNING')
        self.assertFalse(self.f.commands)

    def test_failed_action_is_not_retained_or_repeated(self):
        self.start()
        self.assertEqual(self.press(),'CONNECTING')
        self.signal()
        self.assertEqual(self.f.event('KHF2','L111A',3),'UNLOCKING')
        self.v.state='READY';self.v.result='REJECTED'
        self.p.tick()
        self.assertFalse(self.prep.active or self.prep.lent)
        self.assertEqual(self.ping(),'DONE')
        self.assertEqual(self.f.commands,[5])
        self.v.disconnect.assert_called_once()

    def test_range_and_chart_continue_while_standing_by(self):
        self.start()
        for cmd in ('KRNG?','KOBS?'):
            self.f.now+=700
            result=self.dispatch(cmd+' ABCD0001 '+self.client+' 5566778899AA')
            self.assertNotIn('BUSY',result)
            self.assertNotIn('KERR',result)
        self.assertEqual(self.ping(),'READY')
        self.assertFalse(self.f.commands)

    def test_busy_auth_not_restarted_and_never_preapproved(self):
        self.start(ready=False)
        self.v.state='AUTHENTICATING';self.v.handle=7
        self.assertEqual(self.press(),'CONNECTING')
        self.p.tick();self.assertEqual(self.p.phase,'CONNECTING')
        self.v.state='AUTH_REJECTED';self.p.tick()
        self.assertEqual(self.p.phase,'AUTH_FAILED')
        self.assertEqual(self.v.connect.call_count,1)
        self.assertFalse(self.f.commands)

    def test_new_secure_phone_requires_new_auth_and_opt_out_is_immediate(self):
        self.start()
        self.f.phone.authenticated=False
        self.assertEqual(self.ping(),'WAIT')
        self.assertFalse(self.prep.active)
        self.f.phone.secure_links+=1;self.f.phone.authenticated=True
        self.assertEqual(self.ping(),'BUSY')
        self.assertEqual(self.v.connect.call_count,2)
        self.assertEqual(self.ping(0),'IDLE')
        self.assertFalse(self.prep.active)
        self.assertFalse(self.f.commands)

    def test_session_loss_cancels_without_control(self):
        for cause in ('change','disconnect','mode','revision','key','timeout','gap','expired','counter','stop'):
            with self.subTest(cause=cause):
                self.setUp();self.start()
                if cause=='change':self.f.phone.secure_links+=1
                elif cause=='disconnect':self.f.phone.authenticated=False
                elif cause=='mode':self.p.tuner.mode=True
                elif cause=='revision':self.p.tuner.profile.rev+=1
                elif cause=='key':self.v.material=None
                elif cause=='timeout':self.f.now+=4001
                elif cause=='gap':self.v.handle=None
                elif cause=='expired':self.v.state='TIMEOUT'
                elif cause=='counter':self.v.counter=65535
                elif cause=='stop':self.ping(0)
                self.prep.tick(self.f.now)
                self.assertFalse(self.prep.active)
                self.assertFalse(self.f.commands)

    def test_manual_session_and_wrong_client_are_isolated(self):
        self.v.state='READY';self.v.handle=7
        self.assertEqual(self.ping(),'IDLE')
        self.assertEqual(self.press(),'BUSY')
        self.v.disconnect.assert_not_called()
        self.setUp();self.start()
        for cmd in ('KCAR LOCK','KCAR UNLOCK','KCAR CONNECT'):
            self.assertEqual(self.dispatch(cmd),'KERR BUSY')
        self.assertEqual(self.press(client='001122334455'),'CONNECTING')
        self.assertEqual(self.v.connect.call_count,2)
        self.assertFalse(self.f.commands)

    def test_no_signal_or_changed_conditions_cannot_commit(self):
        for cause in ('no_phone','no_signal','lock','open','gear','speed','cooldown'):
            with self.subTest(cause=cause):
                self.setUp();self.start()
                if cause=='cooldown':
                    self.p.cool=self.f.now+24000
                    self.assertEqual(self.press(),'COOLDOWN')
                    self.assertTrue(self.prep.active)
                    self.assertFalse(self.f.commands)
                    continue
                self.assertEqual(self.press(),'CONNECTING')
                if cause=='no_signal':self.p.read_rssi.return_value=0
                self.signal()
                if cause=='no_signal':
                    self.f.now+=3300;self.p.tick()
                    self.assertEqual(self.p.phase,'NO_RANGE')
                else:
                    if cause=='no_phone':self.f.phone.secure_links+=1
                    report={'lock':'R111D','open':'L110D','gear':'L011D','speed':'L101D'}.get(cause,'L111D')
                    self.assertNotEqual(self.f.event('KHF2',report,3),'UNLOCKING')
                self.assertFalse(self.f.commands)

    def test_only_authenticated_owner_can_prepare_and_old_protocol_fails_closed(self):
        for request in ('ABCD0002 '+self.client+' 5566778899AA 3 ON','ABCD0001 '+self.client+' 5566778899AA 3 L111D',
                        'ABCD0001 '+self.client+' 5566778899AA 0 ON','ABCD0001 '+self.client+' 5566778899AA 17 ON'):
            self.assertEqual(self.dispatch('KPRE '+request),'KERR CHECK')
        self.f.phone.authenticated=False
        self.assertEqual(self.ping(),'WAIT')
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)
