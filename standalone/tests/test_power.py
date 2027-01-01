import hashlib
import importlib.util
from pathlib import Path
import sys
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch

root=Path(__file__).parents[1]/'board'
def load(name,file):
    spec=importlib.util.spec_from_file_location(name,root/file)
    value=importlib.util.module_from_spec(spec);spec.loader.exec_module(value);return value
handle=load('base_power_handle','handle.py')
with patch.dict(sys.modules,{name:Mock() for name in ('machine','esp32','bluetooth')}):
    tuning=load('test_trend_tuning',root.parents[1]/'car-tuner/board/tuning.py')
with patch.dict(sys.modules,handle=handle):
    power=load('power_test_module','power.py')


class PowerTests(TestCase):
    def setUp(self):
        self.now=5000
        clock=SimpleNamespace(ticks_ms=lambda:self.now,ticks_add=lambda a,b:a+b,ticks_diff=lambda a,b:a-b)
        tuning.time=handle.time=power.time=clock
        self.phone=SimpleNamespace(saved=True,authenticated=True,secure_links=3,state='KNOWN_LINK',handle=9,ble=Mock())
        self.car=SimpleNamespace(material=dict(vin='TEST0000000000001'),state='IDLE',result='NONE',handle=None,
                                 connect=Mock(),disconnect=Mock())
        self.commands=[]
        def act(command):
            self.commands.append(command);self.car.state='CONTROL';self.car.result='WAITING';return True
        self.car.act=act
        tuner=SimpleNamespace(probe=self.phone,profile=SimpleNamespace(tag='ABCD0001',near=70,rev=3),mode=False)
        self.link=power.PowerLink(tuner,self.car)
        self.link.irq(1,(9,0,b'phone1'))
        self.ticket=self.link.usb('KHM2?')[5:]
        self.digest=hashlib.sha256((self.ticket+self.car.material['vin']).encode()).hexdigest()[:16].upper()

    def event(self,kind='KHM2',value='U111A1',bits=7):
        return self.link.usb(kind+' '+self.ticket+' '+str(bits)+' '+value+self.digest).split()[-1]

    def ready(self,bits=7,value='U111A1'):
        self.assertEqual(self.event(bits=bits,value=value),'CONNECTING')
        self.car.state='READY';self.link.tick()
        if bits != 8:
            self.assertEqual(self.link.phase,'PROXIMITY')
            self.radio(-91,100);self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY')

    def lock_ack(self):
        self.ready();self.assertEqual(self.event('KHF2'),'LOCKING')
        self.car.state='READY';self.car.result='LOCKED';self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY_LOCK')

    def test_press_requires_one_post_auth_packet_with_no_near_threshold(self):
        for bits,value,command in ((1,'L111D1',5),(2,'U111A1',7),(3,'L111D1',5),(6,'U111A1',7)):
            self.setUp()
            self.radio(-45)
            self.assertEqual(self.event(bits=bits,value=value),'CONNECTING')
            self.radio(-42)
            self.car.state='READY';self.link.tick()
            self.assertEqual(self.link.phase,'PROXIMITY')
            self.radio(-45,50,b'phone2');self.link.tick()
            for bad in (127,0,-128):
                self.radio(bad,50);self.link.tick()
                self.assertEqual(self.link.phase,'PROXIMITY')
            self.assertFalse(self.commands)
            self.radio(-104,50);self.link.tick()
            self.assertEqual(self.link.phase,'VERIFY')
            self.assertEqual(self.event('KHF2',value,bits),'LOCKING' if command==7 else 'UNLOCKING')
            self.assertEqual(self.commands,[command])

    def test_press_rejects_no_signal_expired_signal_and_switching_phones(self):
        for bits,value in ((1,'L111D1'),(2,'U111A1')):
            self.setUp()
            self.assertEqual(self.event(bits=bits,value=value),'CONNECTING')
            self.car.state='READY';self.link.tick()
            self.now+=3201;self.link.tick()
            self.assertEqual(self.link.phase,'NO_RANGE')
            self.assertFalse(self.commands)
            self.setUp()
            self.ready(bits,value);self.phone.secure_links+=1
            self.assertEqual(self.event('KHF2',value,bits),'CHANGED')
            self.assertFalse(self.commands)
            self.setUp()
            self.assertEqual(self.event(bits=bits,value=value),'CONNECTING')
            self.car.state='READY';self.link.tick()
            self.radio(-96,50);self.now+=1450;self.link.tick()
            self.assertEqual(self.link.phase,'VERIFY')
            self.now+=60
            self.assertEqual(self.event('KHF2',value,bits),'NO_RANGE')
            self.assertFalse(self.commands)

    def test_press_challenge_pins_current_owner(self):
        self.assertTrue(self.link.usb('KHM2? PRESS').startswith('KHT2 '))
        self.ticket=self.link.pending
        self.phone.secure_links+=1
        self.assertEqual(self.event(),'STALE')
        self.car.connect.assert_not_called()

    def test_lock_then_power_requires_second_parking_and_observed_off(self):
        self.lock_ack()
        self.assertEqual(self.commands,[7])
        self.assertEqual(self.event('KHF2','L111A1'),'CHECK_OFF')
        self.assertEqual(self.commands,[7,9])
        self.car.state='READY';self.car.result='POWER_ACK';self.link.tick()
        self.assertEqual(self.link.phase,'CHECK_OFF')
        self.assertEqual(self.event('KHF2','L111A1'),'CHECK_OFF')
        self.assertEqual(self.event('KHF2','L111D1'),'CHECK_OFF')
        self.now+=100;self.assertEqual(self.event('KHF2','L111D1'),'CHECK_OFF')
        self.now+=101;self.assertEqual(self.event('KHF2','L111D1'),'LOCKED_OFF')
        self.assertEqual(self.event('KHF2','L111D1'),'STALE')
        self.assertEqual(self.commands,[7,9])

    def test_power_only_and_already_off_do_not_lock_or_unlock(self):
        self.ready(bits=8)
        self.assertEqual(self.event('KHF2',bits=8),'CHECK_OFF')
        self.assertEqual(self.commands,[9])
        self.assertEqual(self.event('KHF2','U111D1',8),'CHECK_OFF')
        self.now+=250;self.assertEqual(self.event('KHF2','U111D1',8),'POWERED_OFF')
        self.setUp();self.assertEqual(self.event(value='L111D1',bits=8),'ALREADY_OFF')
        self.assertFalse(self.commands);self.car.connect.assert_not_called()

    def test_unsafe_changed_missing_or_expired_evidence_never_powers_off(self):
        for value in ('U011A1','U101A1','U110A1','U111X1','U111A0'):
            self.setUp();self.assertNotEqual(self.event(value=value,bits=8),'CONNECTING')
            self.assertFalse(self.commands)
        self.setUp();self.lock_ack()
        self.assertEqual(self.event('KHF2','L101A1'),'LOCKED_OFF_UNCONFIRMED')
        self.assertEqual(self.commands,[7])
        self.setUp();self.ready(bits=8);self.now+=701
        self.assertEqual(self.event('KHF2',bits=8),'EXPIRED');self.assertFalse(self.commands)
        self.setUp();self.ready(bits=8);self.phone.secure_links+=1
        self.assertEqual(self.event('KHF2',bits=8),'CHANGED');self.assertFalse(self.commands)

    def test_cancel_reject_or_lost_ack_does_not_continue_chain(self):
        self.lock_ack()
        self.assertTrue(self.link.usb('KHX2 '+self.ticket).endswith('LOCKED_OFF_UNCONFIRMED'))
        self.assertEqual(self.commands,[7])
        self.setUp();self.ready();self.event('KHF2')
        self.car.state='READY';self.car.result='REJECTED';self.link.tick()
        self.assertEqual(self.link.phase,'REJECTED');self.assertEqual(self.commands,[7])
        self.setUp();self.ready();self.event('KHF2')
        self.car.state='DISCONNECTED';self.link.tick()
        self.assertEqual(self.link.phase,'UNCONFIRMED');self.assertEqual(self.commands,[7])

    def test_ack_alone_never_confirms_power_off_and_samples_must_be_consecutive(self):
        self.ready(bits=8);self.event('KHF2',bits=8)
        self.car.state='READY';self.car.result='POWER_ACK';self.link.tick()
        self.event('KHF2','U111D1',8);self.now+=250;self.event('KHF2','U111A1',8)
        self.event('KHF2','U111D1',8)
        self.assertEqual(self.link.phase,'CHECK_OFF')
        self.now+=8001;self.link.tick()
        self.assertEqual(self.link.phase,'UNCONFIRMED');self.assertEqual(self.commands,[9])

    def test_legacy_request_cannot_enter_new_power_flow(self):
        self.assertEqual(self.link.usb('KHM '+self.ticket+' 7 U111A1'+self.digest),'KERR CHECK')
        self.assertFalse(self.commands)

    def test_car_already_off_after_lock_is_confirmed_without_extra_command(self):
        self.lock_ack()
        self.assertEqual(self.event('KHF2','L111D1'),'CHECK_OFF')
        self.assertEqual(self.commands,[7])
        self.now+=250
        self.assertEqual(self.event('KHF2','L111D1'),'LOCKED_OFF')
        self.assertEqual(self.commands,[7])

    def test_lock_actuators_may_settle_without_resending(self):
        self.lock_ack()
        for value in ('U111A1','X111A1','X111A1'):
            self.now+=200
            self.assertEqual(self.event('KHF2',value),'VERIFY_LOCK')
            self.assertEqual(self.commands,[7])
        self.assertEqual(self.event('KHF2','L111A1'),'CHECK_OFF')
        self.assertEqual(self.commands,[7,9])
        self.setUp();self.lock_ack();self.now+=3001
        self.assertEqual(self.event('KHF2','X111A1'),'LOCKED_OFF_UNCONFIRMED')
        self.assertEqual(self.commands,[7])

    def poll(self):
        self.link.tuner.profile.far=82
        return self.link.range.sample('KRNG? ABCD0001 ABCDEF012345 AABBCCDDEEFF',True).split()

    def radio(self,level,ms=500,address=b'phone1'):
        self.now+=ms
        self.link.irq(5,(0,address,0,level,b''))

    def trigger(self,bits,state_only=False,unlock_any=False):
        self.poll()
        for i in range(10):
            self.radio(-60)
            frame=self.poll()
        self.assertEqual(frame[4],'NEAR')
        if bits!=17:
            for i in range(5):
                self.radio(-91)
                frame=self.poll()
            self.assertEqual(frame[4],'FAR')
        answer=self.link.usb(('KHM2? STATEU ' if unlock_any else 'KHM2? STATE ' if state_only else 'KHM2? ')+'ABCD0001 '+frame[3]+' '+str(bits))
        self.assertTrue(answer.startswith('KHT2 '),answer)
        self.ticket=answer[5:]
        self.digest='' if state_only else hashlib.sha256((self.ticket+self.car.material['vin']).encode()).hexdigest()[:16].upper()

    def proximity(self,bits,value):
        self.trigger(bits)
        self.assertEqual(self.event(bits=bits,value=value),'CONNECTING')
        self.car.state='READY'
        self.link.tick()
        self.assertEqual(self.link.phase,'PROXIMITY')
        for i in range(2):
            self.radio(-68 if bits==17 else -86)
            self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY')

    def auto_locked(self,bits):
        self.proximity(bits,'U111A1')
        self.assertEqual(self.event('KHF2','U111A1',bits),'LOCKING')
        self.assertEqual(self.commands,[7])
        self.car.state='READY';self.car.result='LOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','L111A1',bits),'VERIFY_LOCK')
        self.now+=210
        return self.event('KHF2','L111A1',bits)

    def button(self):
        self.ticket=self.link.usb('KHM2? BUTTON')[5:]
        self.digest=hashlib.sha256((self.ticket+self.car.material['vin']).encode()).hexdigest()[:16].upper()

    def compact_ready(self,bits,value,unlock_any=False):
        # The simulated authorisation material exists, but a VIN lookup must fail this test.
        self.car.material={'test_fixture':True}
        if bits & 48:
            self.trigger(bits,True,unlock_any)
        else:
            self.ticket=self.link.usb(('KHM2? STATEU' if unlock_any else 'KHM2? STATE')+('' if bits==8 else ' BUTTON'))[5:]
            self.digest=''
        self.assertEqual(self.event('KHM2',value,bits),'CONNECTING')
        self.car.state='READY';self.link.tick()
        if bits!=8:
            self.assertEqual(self.link.phase,'PROXIMITY')
            for i in range(2 if bits & 48 else 1):
                self.radio(-66 if bits==17 else -91)
                self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY')

    def confirmed_press(self,unlock=False,bits=3):
        start,end=('L111A','U111A') if unlock else ('U111A','L111A')
        self.compact_ready(bits,start,bool(bits&1))
        sent=self.now
        self.assertEqual(self.event('KHF2',start,bits),'UNLOCKING' if unlock else 'LOCKING')
        self.now+=400
        self.car.state='READY';self.car.result='UNLOCKED' if unlock else 'LOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2',start,bits),'VERIFY_UNLOCK' if unlock else 'VERIFY_LOCK')
        self.now+=750
        self.assertEqual(self.event('KHF2',end,bits),'UNLOCKED' if unlock else 'LOCKED')
        self.car.state='IDLE';self.car.result='NONE'
        return sent

    def retry_press(self,value,bits=3,lag=0):
        query='KHM2? STATEU BUTTON' if bits&1 else 'KHM2? STATE BUTTON'
        reply=self.link.usb(query)
        self.assertTrue(reply.startswith('KHT2 '),reply)
        self.ticket=reply[5:];self.digest=''
        self.now+=lag
        return self.event('KHM2',value,bits)

    def test_verified_press_can_reverse_at_one_second_both_ways(self):
        for unlock in (True,False):
            self.setUp();self.confirmed_press(unlock)
            done=self.now
            self.now=done+999
            self.assertEqual(self.retry_press('U111A' if unlock else 'L111A'),'PRESS_WAIT')
            self.assertEqual(self.car.connect.call_count,1)
            self.now=done+1000
            self.confirmed_press(not unlock)
            self.now+=1000
            self.confirmed_press(unlock)
            self.assertEqual(self.commands,[5,7,5] if unlock else [7,5,7])

    def test_late_report_cannot_turn_early_press_into_valid_reverse(self):
        self.confirmed_press()
        self.now+=900
        self.assertEqual(self.retry_press('L111A',lag=150),'PRESS_WAIT')
        self.assertEqual(self.commands,[7])

    def test_same_direction_stays_blocked_for_thirty_seconds(self):
        for unlock in (True,False):
            self.setUp();sent=self.confirmed_press(unlock)
            repeated='L111X' if unlock else 'U111A'
            self.now=sent+29999
            self.assertEqual(self.retry_press(repeated),'COOLDOWN')
            self.assertEqual(len(self.commands),1)
            self.now=sent+30000
            self.assertEqual(self.retry_press(repeated),'CONNECTING')
        self.setUp();self.confirmed_press()
        self.now+=1500
        self.assertEqual(self.retry_press('L111A',2),'COOLDOWN')
        self.assertEqual(self.commands,[7])

    def test_failed_or_unverified_send_never_permits_fast_reverse(self):
        for rejection in (True,False):
            self.setUp();self.confirmed_press();self.now+=1000
            self.compact_ready(3,'L111A',True)
            self.assertEqual(self.event('KHF2','L111A',3),'UNLOCKING')
            self.car.state='READY';self.car.result='REJECTED' if rejection else 'UNLOCKED';self.link.tick()
            if not rejection:
                self.assertEqual(self.event('KHF2','L111A',3),'VERIFY_UNLOCK')
                self.now+=3100;self.link.tick()
            self.assertEqual(self.link.phase,'REJECTED' if rejection else 'UNCONFIRMED')
            self.car.state='IDLE';self.now+=2000
            self.assertEqual(self.retry_press('U111A'),'COOLDOWN')
            self.assertEqual(self.commands,[7,5])

    def test_fast_reverse_keeps_all_interlocks_and_never_exempts_automation(self):
        for bad in ('L011A','L101A','L110A','L111?','X111A'):
            self.setUp();self.confirmed_press();self.now+=1000
            self.assertNotEqual(self.retry_press(bad),'CONNECTING')
            self.assertEqual(self.commands,[7])
        for reason in ('NO_PHONE','NO_KEY','NO_RANGE','AUTH_FAILED','CHANGED'):
            self.setUp();self.confirmed_press();self.now+=1000
            self.compact_ready(3,'L111A',True)
            if reason=='NO_PHONE':self.phone.authenticated=False
            if reason=='NO_KEY':self.car.material=None
            if reason=='NO_RANGE':self.link.last=None
            if reason=='AUTH_FAILED':self.car.state='IDLE'
            if reason=='CHANGED':self.phone.secure_links+=1
            self.assertEqual(self.event('KHF2','L111A',3),reason)
            self.assertEqual(self.commands,[7])
        self.setUp();self.confirmed_press();self.now+=2000
        self.trigger(17,True,True)
        self.assertEqual(self.event('KHM2','L111A',17),'COOLDOWN')
        self.ticket=self.link.usb('KHM2? STATE')[5:]
        self.assertEqual(self.event('KHM2','L111A',8),'COOLDOWN')
        self.assertEqual(self.commands,[7])
        self.setUp();self.compact_ready(18,'U111A')
        self.assertEqual(self.event('KHF2','U111A',18),'LOCKING')
        self.car.state='READY';self.car.result='LOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','L111A',18),'LOCKED')
        self.car.state='IDLE';self.now+=2000
        self.assertEqual(self.retry_press('L111A'),'COOLDOWN')
        self.assertEqual(self.commands,[7])

    def test_unlock_ignores_only_power_from_initial_read_through_feedback(self):
        for bits in (1,3,7,17):
            for first in 'DAX':
                for second in 'DAX':
                    for last in 'DAX':
                        self.setUp();self.compact_ready(bits,'L111'+first,True)
                        self.assertEqual(self.event('KHF2','L111'+second,bits),'UNLOCKING')
                        self.car.state='READY';self.car.result='UNLOCKED';self.link.tick()
                        self.assertEqual(self.event('KHF2','L111X',bits),'VERIFY_UNLOCK')
                        self.assertEqual(self.event('KHF2','U111'+last,bits),'UNLOCKED')
                        self.assertEqual(self.commands,[5])

    def test_unlock_still_checks_locks_parking_phone_and_vehicle(self):
        for bits in (3,17):
            for bad in ('U111X','X111A','L011A','L101A','L110X','L111Z'):
                self.setUp();self.compact_ready(bits,'L111A',True)
                self.assertNotEqual(self.event('KHF2',bad,bits),'UNLOCKING')
                self.assertFalse(self.commands)
            for reason in ('NO_PHONE','NO_KEY','AUTH_FAILED','CHANGED','NO_RANGE'):
                self.setUp();self.compact_ready(bits,'L111X',True)
                if reason=='NO_PHONE':self.phone.authenticated=False
                if reason=='NO_KEY':self.car.material=None
                if reason=='AUTH_FAILED':self.car.state='IDLE'
                if reason=='CHANGED':self.phone.secure_links+=1
                if reason=='NO_RANGE':self.link.last=None
                self.assertEqual(self.event('KHF2','L111A',bits),reason)
                self.assertFalse(self.commands)
        for bad in ('U111A','X111X','L110D','L011A','L101X','L111Z'):
            self.setUp();self.trigger(17,True,True)
            self.assertNotEqual(self.event('KHM2',bad,17),'CONNECTING')
            self.car.connect.assert_not_called()

    def test_new_ticket_cannot_change_other_actions_or_old_clients(self):
        for suffix in ('',' PRESS',' ABCD0001 000000000000 18',' ABCD0001 000000000000 36'):
            self.assertTrue(self.link.usb('KHM2? STATEU'+suffix).startswith('KERR '))
        for bits in (2,6,8,17,18,36,38):
            self.ticket=self.link.usb('KHM2? STATEU BUTTON')[5:];self.digest=''
            self.assertEqual(self.event('KHM2','L111A',bits),'STALE')
        self.ticket=self.link.usb('KHM2? STATE BUTTON')[5:]
        self.assertEqual(self.event('KHM2','L111A',1),'POWERED')
        self.assertFalse(self.commands)
        for state in ('X111X','U111A'):
            self.setUp();self.compact_ready(7,state,True)
            self.assertEqual(self.event('KHF2',state,7),'LOCKING')
            self.car.state='READY';self.car.result='LOCKED';self.link.tick()
            self.assertEqual(self.event('KHF2','L111X',7),'LOCKED_OFF_UNCONFIRMED')
            self.assertEqual(self.commands,[7])

    def partial_ack(self,bits=3):
        self.compact_ready(bits,'L111A',True)
        self.assertEqual(self.event('KHF2','L111A',bits),'UNLOCKING')
        self.sent=self.now
        self.car.state='READY';self.car.result='UNLOCKED';self.now+=143;self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY_UNLOCK')
        self.assertEqual(self.event('KHF2','R111A',bits),'VERIFY_UNLOCK')

    def side_confirmed(self,bits=3):
        self.partial_ack(bits)
        self.now+=150
        self.assertEqual(self.event('KHF2','R111A',bits),'SIDE_UNLOCKED')
        self.assertEqual(self.commands,[5])
        self.car.state='IDLE';self.car.result='NONE'

    def test_side_feedback_early_reverse_without_opening_door(self):
        self.side_confirmed()
        self.now+=999
        self.assertEqual(self.retry_press('R111A'),'PRESS_WAIT')
        self.now+=1
        self.assertEqual(self.retry_press('X111A'),'COOLDOWN')
        self.assertEqual(self.retry_press('L111A'),'COOLDOWN')
        self.compact_ready(3,'R111A',True)
        self.assertEqual(self.event('KHF2','R111A',3),'LOCKING')
        self.assertEqual(self.commands,[5,7])
        self.car.state='READY';self.car.result='LOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','X111A',3),'VERIFY_LOCK')
        self.now+=180
        self.assertEqual(self.event('KHF2','L111A',3),'LOCKED')
        self.assertEqual(self.commands,[5,7])

    def test_side_samples_must_be_consecutive_fresh_and_after_success(self):
        for status in ('L111A','X111A'):
            self.setUp();self.partial_ack()
            self.now+=150
            self.assertEqual(self.event('KHF2',status,3),'VERIFY_UNLOCK')
            self.now+=150
            self.assertEqual(self.event('KHF2','R111A',3),'VERIFY_UNLOCK')
            self.now+=3200;self.link.tick()
            self.assertEqual(self.link.phase,'UNCONFIRMED')
            self.car.state='IDLE';self.now=self.sent+5000
            self.assertEqual(self.retry_press('R111A'),'COOLDOWN')
            self.assertEqual(self.commands,[5])
        for delta in (0,99,501,2000):
            self.setUp();self.partial_ack();self.now+=delta
            self.assertEqual(self.event('KHF2','R111A',3),'VERIFY_UNLOCK')
        for bad in ('R011A','R101A','R110A','M111A','R111?'):
            self.setUp();self.partial_ack();self.now+=150
            self.assertEqual(self.event('KHF2',bad,3),'UNCONFIRMED')
            self.assertIsNone(self.link.reverse)
        self.setUp();self.partial_ack();self.now+=150
        self.assertEqual(self.event('KHF2','U111A',3),'UNLOCKED')
        self.setUp();self.partial_ack();self.now+=150;self.car.state='DISCONNECTED'
        self.assertEqual(self.event('KHF2','R111A',3),'UNCONFIRMED')
        self.setUp();self.partial_ack();self.now+=150;self.phone.secure_links+=1
        self.assertEqual(self.event('KHF2','R111A',3),'UNCONFIRMED')
        self.setUp();self.compact_ready(3,'L111A',True)
        self.assertEqual(self.event('KHF2','L111A',3),'UNLOCKING')
        self.car.state='READY';self.car.result='REJECTED';self.link.tick()
        self.assertEqual(self.link.phase,'REJECTED')
        self.assertIsNone(self.link.reverse)

    def test_partial_reverse_does_not_relax_other_checks(self):
        for problem,reason in [('R101A','NOT_PARKED'),('R011A','NOT_PARKED'),
                               ('R110A','NOT_PARKED'),('X111A','COOLDOWN'),('L111A','CHANGED')]:
            self.setUp();self.side_confirmed();self.now+=1000
            self.compact_ready(3,'R111A',True)
            self.assertEqual(self.event('KHF2',problem,3),reason)
            self.assertEqual(self.commands,[5])
        for reason in ('NO_PHONE','NO_RANGE','AUTH_FAILED'):
            self.setUp();self.side_confirmed();self.now+=1100
            self.compact_ready(3,'R111A',True)
            if reason=='NO_PHONE':self.phone.authenticated=False
            elif reason=='NO_RANGE':self.link.last=None
            else:self.car.state='IDLE'
            self.assertEqual(self.event('KHF2','R111A',3),reason)
            self.assertEqual(self.commands,[5])
        self.setUp();self.side_confirmed();self.now=self.sent+29999
        self.assertEqual(self.retry_press('L111A'),'COOLDOWN')
        self.now+=1
        self.assertEqual(self.retry_press('L111A'),'CONNECTING')
        self.setUp();self.compact_ready(17,'L111A',True)
        self.assertEqual(self.event('KHF2','L111A',17),'UNLOCKING')
        self.car.state='READY';self.car.result='UNLOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','R111A',17),'UNCONFIRMED')
        self.assertIsNone(self.link.reverse)

    def test_only_physical_presses_request_the_button_connection(self):
        for bits,state,button in ((3,'L111A',True),(2,'U111A',True),(17,'L111D',False),
                                  (18,'U111A',False),(8,'L111A',False),(36,'L111A',False),
                                  (38,'U111A',False)):
            with self.subTest(bits=bits):
                self.setUp()
                self.compact_ready(bits,state,bits==3)
                self.car.connect.assert_called_once_with(button)
                self.assertFalse(self.commands)

    def test_state_only_button_proximity_and_off_do_not_consult_vehicle_id(self):
        for bits,value,reply,command in ((3,'X111A','LOCKING',7),(3,'L111D','UNLOCKING',5),
                (17,'L111D','UNLOCKING',5),(18,'U111A','LOCKING',7),(8,'L111A','CHECK_OFF',9),
                (36,'L111A','CHECK_OFF',9),(38,'U111A','LOCKING',7)):
            self.setUp();self.compact_ready(bits,value)
            self.assertEqual(self.event('KHF2',value,bits),reply)
            self.assertEqual(self.commands,[command])
            if bits==18:
                self.car.state='READY';self.car.result='LOCKED';self.link.tick()
                self.assertEqual(self.event('KHF2','X111A',bits),'VERIFY_LOCK')
                self.assertEqual(self.event('KHF2','L111A',bits),'LOCKED')
                self.assertEqual(self.commands,[7])

    def test_state_only_checks_auth_phone_signal_parking_and_actual_lock_feedback(self):
        for bad in ('U011A','U101A','U110A','X111A','L111A'):
            self.setUp();self.compact_ready(18,'U111A')
            self.assertNotEqual(self.event('KHF2',bad,18),'LOCKING')
            self.assertFalse(self.commands)
        for reason in ('NO_PHONE','NO_RANGE','NO_KEY','AUTH_FAILED','CHANGED'):
            self.setUp();self.compact_ready(18,'U111A')
            if reason=='NO_PHONE':self.phone.authenticated=False
            if reason=='NO_RANGE':self.radio(-60,100)
            if reason=='NO_KEY':self.car.material=None
            if reason=='AUTH_FAILED':self.car.state='IDLE'
            if reason=='CHANGED':self.phone.secure_links+=1
            self.assertEqual(self.event('KHF2','U111A',18),reason)
            self.assertFalse(self.commands)
        self.setUp();self.compact_ready(30,'U111A')
        self.assertEqual(self.event('KHF2','U111A',30),'LOCKING')
        self.car.state='READY';self.car.result='LOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','L111A',30),'VERIFY_LOCK')
        self.now+=220
        self.assertEqual(self.event('KHF2','X111A',30),'LOCKED_OFF_UNCONFIRMED')
        self.assertEqual(self.commands,[7])

    def test_legacy_and_state_only_frames_cannot_mix_or_change_mid_request(self):
        digest=self.digest
        self.digest=''
        self.assertEqual(self.event('KHM2','U111A',2),'CHECK')
        self.digest=digest
        self.assertEqual(self.event('KHM2','U111A0',2),'NO_SCOPE')
        self.setUp();self.compact_ready(18,'U111A')
        for bad in ('U111A1'+digest,'U111','U111A0','U111A11'):
            self.assertEqual(self.event('KHF2',bad,18),'CHECK')
            self.assertFalse(self.commands)
        self.assertEqual(self.link.usb('KHM2? BUTTON'),'KERR BUSY')
        self.assertEqual(self.event('KHF2','U111A',18),'LOCKING')
        self.assertEqual(self.commands,[7])

    def test_button_locks_by_closed_doors_and_verifies_all_afterwards(self):
        for initial in ('X111A1','X111D1','X111X1','U111A1','L111A1','L111X1'):
            self.setUp();self.button()
            self.ready(3,initial)
            self.assertEqual(self.event('KHF2',initial,3),'LOCKING')
            self.car.state='READY';self.car.result='LOCKED';self.link.tick()
            self.assertEqual(self.event('KHF2','X111A1',3),'VERIFY_LOCK')
            self.assertEqual(self.event('KHF2','L111A1',3),'LOCKED')
            self.assertEqual(self.commands,[7])
        self.setUp();self.button();self.ready(2,'L111D1')
        self.assertEqual(self.event('KHF2','L111D1',2),'LOCKING')
        self.assertEqual(self.commands,[7])

    def test_button_never_guesses_unlock_or_changes_direction(self):
        for initial,final in (('L111D1','X111D1'),('X111D1','L111D1'),('L111A1','L111D1'),
                              ('X111A1','X110A1'),('X111A1','X101A1'),('X111A1','X011A1')):
            self.setUp();self.button();self.ready(3,initial)
            self.assertIn(self.event('KHF2',final,3),('CHANGED','NOT_PARKED'))
            self.assertEqual(self.commands,[])
        self.setUp();self.button();self.ready(3,'L111D1')
        self.assertEqual(self.event('KHF2','L111D1',3),'UNLOCKING')
        self.assertEqual(self.commands,[5])
        self.setUp();self.button()
        self.assertEqual(self.event(value='X111A1',bits=1),'DISABLED')
        self.assertEqual(self.commands,[])
        self.setUp();self.button()
        self.assertEqual(self.event(value='X111A1',bits=8),'STALE')
        self.assertEqual(self.commands,[])

    def test_button_requires_new_phone_packet_and_locked_feedback_for_power(self):
        self.button()
        self.assertEqual(self.event(value='X111A1',bits=7),'CONNECTING')
        self.car.state='READY';self.link.tick()
        self.now+=3300;self.link.tick()
        self.assertEqual(self.link.phase,'NO_RANGE')
        self.assertFalse(self.commands)
        self.setUp();self.button();self.ready(7,'X111A1')
        self.assertEqual(self.event('KHF2','X111A1',7),'LOCKING')
        self.car.state='READY';self.car.result='LOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','X111A1',7),'VERIFY_LOCK')
        self.now+=3100;self.link.tick()
        self.assertEqual(self.commands,[7])

    def test_live_connection_drives_graph_while_advertisements_stop(self):
        reader=Mock(return_value=-64)
        self.link.read_rssi=reader
        self.link.tuner.profile.far=82
        def obs():
            return self.link.range.observe('KOBS? ABCD0001 ABCDEF012345 AABBCCDDEEFF',True).split()
        first=obs()
        self.assertEqual(first[4:6],['MID','-64'])
        self.now+=600
        self.assertEqual(obs()[4],'NEAR')
        self.link.irq(5,(0,b'phone1',0,-99,b''))
        self.assertEqual(self.link.range.raw,-64)
        self.now+=4000
        for _ in range(9):
            self.now+=600
            obs()
        reader.return_value=-90
        for _ in range(4):
            self.now+=600
            frame=obs()
        self.assertEqual(frame[4:6],['FAR','-90'])
        self.assertEqual(frame[6],first[6])
        self.assertEqual(frame[-1],'1')
        self.phone.ble.gap_scan.assert_not_called()
        self.assertTrue(all(c.args==(9,) for c in reader.call_args_list))
        self.assertEqual(self.commands,[])

    def test_missing_or_changed_live_connection_never_falls_back_to_advertisements(self):
        for val in (None,0,False,-128,127,-101,12,'-45',OSError()):
            self.setUp()
            self.link.read_rssi=Mock(return_value=val,side_effect=val if isinstance(val,Exception) else None)
            self.assertEqual(self.poll()[4:6],['NO_SIGNAL','0'])
            self.radio(-43)
            self.assertEqual(self.poll()[4:6],['NO_SIGNAL','0'])
        def changed(handle):
            self.phone.secure_links+=1
            return -44
        self.link.read_rssi=changed
        self.assertEqual(self.poll()[4],'NO_PHONE')
        self.assertFalse(self.commands)

    def test_live_press_uses_new_link_read_after_auth_never_advertisements(self):
        for value,action in (('X111A1',7),('L111D1',5)):
            self.setUp();self.button()
            r=Mock(return_value=None)
            self.link.read_rssi=r
            self.assertEqual(self.event(value=value,bits=3),'CONNECTING')
            self.car.state='READY';self.link.tick()
            self.radio(-42);self.link.tick()
            self.assertEqual(self.link.phase,'PROXIMITY')
            self.assertFalse(self.commands)
            r.return_value=-96
            self.now+=240;self.link.tick()
            self.assertEqual(self.link.phase,'VERIFY')
            self.event('KHF2',value,3)
            self.assertEqual(self.commands,[action])
            self.phone.ble.gap_scan.assert_not_called()

    def test_connection_only_rechecks_threshold_after_vehicle_auth(self):
        for bits, value, cmd in ((17,'L111D1',5), (18,'U111A1',7), (36,'L111A1',9), (38,'U111A1',7)):
            for lost in (False, True):
                self.setUp()
                reader=Mock(return_value=-60)
                self.link.read_rssi=reader
                for i in range(10):
                    self.now+=500
                    frame=self.poll()
                self.assertEqual(frame[4],'NEAR')
                if bits != 17:
                    reader.return_value=-86
                    for i in range(5):
                        self.now+=500
                        frame=self.poll()
                    self.assertEqual(frame[4],'FAR')
                answer=self.link.usb('KHM2? ABCD0001 '+frame[3]+' '+str(bits))
                self.assertTrue(answer.startswith('KHT2 '),answer)
                self.ticket=answer[5:]
                self.digest=hashlib.sha256((self.ticket+self.car.material['vin']).encode()).hexdigest()[:16].upper()
                self.assertEqual(self.event(bits=bits,value=value),'CONNECTING')
                self.car.state='READY'
                self.link.tick()
                for i in range(2):
                    self.now+=500
                    self.link.tick()
                self.assertEqual(self.link.phase,'VERIFY')
                if lost:
                    reader.return_value=None
                    self.now+=230
                    self.link.tick()
                result=self.event('KHF2',value,bits)
                if lost:
                    self.assertEqual(result,'NO_RANGE')
                self.assertEqual(self.commands,[] if lost else [cmd])
                self.phone.ble.gap_scan.assert_not_called()

    def test_link_loss_before_action_stops_submission(self):
        self.button()
        self.link.read_rssi=Mock(return_value=-61)
        self.assertEqual(self.event(value='X111A1',bits=3),'CONNECTING')
        self.car.state='READY';self.link.tick()
        self.now+=180;self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY')
        self.phone.authenticated=False
        self.assertEqual(self.event('KHF2','X111A1',3),'NO_PHONE')
        self.assertFalse(self.commands)

    def test_review_requires_real_weak_packets_and_same_owner(self):
        self.link.tuner.profile.far=82
        def obs():
            return self.link.range.observe('KOBS? ABCD0001 ABCDEF012345 AABBCCDDEEFF',True).split()
        first=obs()
        self.assertEqual(first[-2:],['-1','0'])
        for i in range(10):
            self.radio(-88)
            frame=obs()
        self.assertEqual(frame[4:6],['MID','-88'])
        self.assertEqual(frame[6],first[6])
        self.assertEqual(frame[7:],['0','1'])
        self.now+=901
        self.assertEqual(obs()[-1],'0')
        self.assertEqual(self.link.usb('KHM2? ABCD0001 '+frame[3]+' 36'),'KERR STALE')
        self.phone.secure_links+=1
        self.assertEqual(obs()[6],'-')
        self.assertNotEqual(obs()[6],first[6])
        self.assertEqual(self.commands,[])

    def test_review_locked_never_relocks_and_checks_power(self):
        self.proximity(36,'L111A1')
        self.assertEqual(self.event('KHF2','L111A1',36),'CHECK_OFF')
        self.assertEqual(self.event('KHF2','L111D1',36),'CHECK_OFF')
        self.now+=220
        self.assertEqual(self.event('KHF2','L111D1',36),'POWERED_OFF')
        self.assertEqual(self.event('KHF2','L111A1',36),'STALE')
        self.assertEqual(self.commands,[9])

    def test_review_unlocked_locks_once_verifies_then_powers_off_without_windows(self):
        self.assertEqual(self.auto_locked(38),'CHECK_OFF')
        self.assertEqual(self.commands,[7,9])
        self.assertEqual(self.event('KHF2','L111D1',38),'CHECK_OFF')
        self.now+=210
        self.assertEqual(self.event('KHF2','L111D1',38),'LOCKED_OFF')
        self.assertEqual(self.commands,[7,9])

    def test_review_fails_closed(self):
        for bits,value in ((36,'L111A1'),(38,'U111A1')):
            for changed in ('X111A1','L111D1','U111D1','U111X1','L111X1',value[0]+'101A1',
                            value[0]+'011A1',value[0]+'110A1','LU'[bits==36]+'111A1'):
                self.setUp()
                self.proximity(bits,value)
                self.event('KHF2',changed,bits)
                self.assertEqual(self.commands,[])
            self.setUp()
            self.proximity(bits,value)
            self.radio(-50)
            self.assertEqual(self.event('KHF2',value,bits),'NO_RANGE')
            self.assertEqual(self.commands,[])
            self.setUp()
            self.proximity(bits,value)
            self.phone.secure_links+=1
            self.assertEqual(self.event('KHF2',value,bits),'CHANGED')
            self.assertEqual(self.commands,[])

    def test_near_two_strong_new_samples_then_fresh_post_auth_confirmation(self):
        self.proximity(17,'L111D1')
        self.assertEqual(self.event('KHF2','L111D1',17),'UNLOCKING')
        self.car.state='READY';self.car.result='UNLOCKED';self.link.tick()
        self.assertEqual(self.event('KHF2','U111D1',17),'UNLOCKED')
        self.assertEqual(self.event('KHF2','U111D1',17),'STALE')
        self.assertEqual(self.commands,[5])

    def test_no_lock_without_initial_near_reliable_address_and_live_session(self):
        self.poll()
        for _ in range(12):
            self.radio(-90)
            self.assertEqual(self.poll()[4],'MID')
        for _ in range(2):
            self.radio(-60,address=b'other1')
            self.assertEqual(self.poll()[4],'MID')
        self.radio(-61);self.poll();self.radio(-61);tag=self.poll()[3]
        self.now+=1501
        self.assertEqual(self.poll()[4],'NO_SIGNAL')
        self.assertEqual(self.link.usb('KHM2? ABCD0001 '+tag+' 17'),'KERR STALE')
        self.phone.authenticated=False
        self.assertEqual(self.poll()[4],'NO_PHONE')
        self.assertEqual(self.commands,[])

    def test_new_owner_does_not_inherit_previous_near_signal(self):
        self.poll()
        self.radio(-60);self.poll();self.radio(-60)
        sample = self.poll()
        self.assertEqual(sample[4],'NEAR')
        self.phone.secure_links += 1
        self.assertEqual(self.poll()[4],'NO_PHONE')
        self.assertEqual(self.link.usb('KHM2? ABCD0001 '+sample[3]+' 17'),'KERR STALE')
        self.assertEqual(self.poll()[4],'NO_SIGNAL')
        for _ in range(14):
            self.radio(-90)
            self.assertEqual(self.poll()[4],'MID')
        self.assertFalse(self.commands)

    def test_auto_lock_only_checks_closed_park_zero_scope_and_unlocked(self):
        for power in 'DAX':
            self.setUp()
            self.proximity(18,'U111'+power+'1')
            self.assertEqual(self.event('KHF2','U111'+power+'1',18),'LOCKING')
            self.car.state='READY';self.car.result='LOCKED';self.link.tick()
            self.assertEqual(self.event('KHF2','L111'+power+'1',18),'LOCKED')
            self.assertEqual(self.commands,[7])

    def test_changed_motion_scope_lock_or_phone_cannot_submit(self):
        for report in ('U011A1','U101A1','U110A1','L111D1','X111A1','U111A0'):
            self.setUp();self.proximity(18,'U111A1')
            self.assertNotEqual(self.event('KHF2',report,18),'LOCKING')
            self.assertFalse(self.commands)
        self.setUp();self.proximity(18,'U111A1');self.phone.authenticated=False
        self.assertEqual(self.event('KHF2','U111A1',18),'NO_PHONE')
        self.assertFalse(self.commands)
        self.setUp();self.proximity(18,'U111A1');self.radio(-59,100)
        self.assertEqual(self.event('KHF2','U111A1',18),'NO_RANGE')
        self.assertFalse(self.commands)

    def test_wrong_or_missing_automatic_ticket_is_not_accepted(self):
        self.assertEqual(self.event(bits=18),'STALE')
        self.trigger(18)
        self.assertEqual(self.event(bits=30),'STALE')
        self.assertFalse(self.commands)

    def test_one_oem_close_then_only_after_ack_power_and_confirm(self):
        self.assertEqual(self.auto_locked(30),'CLOSING')
        self.assertEqual(self.event('KHF2','L111A1',30),'STALE')
        self.assertEqual(self.commands,[7,12])
        self.car.state='READY';self.car.result='WINDOW_ACK';self.link.tick()
        self.assertEqual(self.event('KHF2','L111A1',30),'AFTER_WINDOWS')
        self.now+=250
        self.assertEqual(self.event('KHF2','L111A1',30),'CHECK_OFF')
        self.car.state='READY';self.car.result='POWER_ACK';self.link.tick()
        self.assertEqual(self.event('KHF2','L111D1',30),'CHECK_OFF')
        self.now+=250
        self.assertEqual(self.event('KHF2','L111D1',30),'LOCKED_OFF')
        self.assertEqual(self.commands,[7,12,9])

    def test_optional_actions_are_independent_and_not_retried(self):
        self.assertEqual(self.auto_locked(22),'CHECK_OFF')
        self.assertEqual(self.commands,[7,9])
        self.setUp();self.assertEqual(self.auto_locked(26),'CLOSING')
        self.car.state='READY';self.car.result='WINDOW_ACK';self.link.tick()
        self.assertEqual(self.link.phase,'WINDOW_ACCEPTED')
        self.assertEqual(self.commands,[7,12])
        for outcome in ('REJECTED','DISCONNECTED','TIMEOUT','CANCELLED','CHANGED'):
            self.setUp();self.assertEqual(self.auto_locked(30),'CLOSING')
            if outcome=='TIMEOUT':self.now+=6501
            elif outcome=='CANCELLED':self.link.usb('KHX2 '+self.ticket)
            elif outcome=='CHANGED':
                self.car.state='READY';self.car.result='WINDOW_ACK';self.link.tick()
                self.event('KHF2','L110A1',30)
            else:self.car.state='READY';self.car.result=outcome
            self.link.tick()
            self.assertFalse(self.link.busy())
            self.assertEqual(self.event('KHF2','L111A1',30),'STALE')
            self.assertEqual(self.commands,[7,12])

    def ordered(self,bits=94):
        self.trigger(bits,state_only=True)
        self.assertEqual(self.event(bits=bits,value='U111A'),'CONNECTING')
        self.car.state='READY'
        self.link.tick()
        for _ in range(2):
            self.radio(-86)
            self.link.tick()
        self.assertEqual(self.link.phase,'VERIFY')
        self.assertEqual(self.feedback('VERIFY',bits=bits),'BEFORE')
        self.assertEqual(self.feedback('BEFORE',bits=bits),'BEFORE')
        self.assertFalse(self.commands)
        self.now+=210
        self.assertEqual(self.feedback('BEFORE',bits=bits),'POWERING' if bits&4 else 'WINDOWING')

    def feedback(self,step,value='U111A',bits=94):
        return self.event('KHF2',value+':'+step,bits)

    def ack(self,result):
        self.car.state='READY'
        self.car.result=result
        self.link.tick()

    def test_ordered_rejects_stale_phase_and_duplicate_writes(self):
        self.ordered()
        self.assertEqual(self.feedback('BEFORE'),'STALE')
        self.assertEqual(self.feedback('POWERING'),'STALE')
        self.ack('POWER_ACK')
        self.assertEqual(self.feedback('VERIFY'),'STALE')
        self.assertEqual(self.feedback('OFF_ACK'),'WINDOWING')
        self.assertEqual(self.feedback('OFF_ACK'),'STALE')
        self.ack('WINDOW_ACK')
        self.assertEqual(self.feedback('OFF_ACK'),'STALE')
        self.assertEqual(self.feedback('WIN_ACK'),'LOCKING')
        self.assertEqual(self.feedback('WIN_ACK'),'STALE')
        self.ack('LOCKED')
        self.assertEqual(self.feedback('VERIFY_LOCK','L111D'),'VERIFY_LOCK')
        self.now+=210
        self.assertEqual(self.feedback('VERIFY_LOCK','L111A'),'FINAL_LOCK')
        self.assertEqual(self.feedback('VERIFY_LOCK','L111D'),'STALE')
        self.assertEqual(self.commands,[9,12,7])

    def test_ordered_never_uses_stale_or_unsafe_evidence(self):
        for step in ['OFF_ACK','WIN_ACK']:
            for state in ('U011A','U101A','U110A','L111D','X111D'):
                self.setUp()
                self.ordered()
                self.ack('POWER_ACK')
                if step=='WIN_ACK':
                    self.assertEqual(self.feedback('OFF_ACK'),'WINDOWING')
                    self.ack('WINDOW_ACK')
                self.assertEqual(self.feedback(step,state),'UNCONFIRMED')
                self.assertEqual(self.commands,[9] if step=='OFF_ACK' else [9,12])
                self.assertFalse(self.link.busy())

    def test_ordered_disconnect_return_reconfiguration_expiry_and_link_failure(self):
        for fault in ('phone','rev','return','timeout','vehicle','wrong_ack','owner','cancel'):
            self.setUp()
            self.ordered()
            if fault=='vehicle':
                self.car.state='ERROR'
                self.link.tick()
            elif fault=='wrong_ack':
                self.ack('WINDOW_ACK')
            elif fault=='cancel':
                self.link.usb('KHX2 '+self.ticket)
            else:
                self.ack('REJECTED')
                self.assertEqual(self.link.phase,'OFF_DENIED')
                if fault=='phone':self.phone.authenticated=False
                if fault=='owner':self.phone.secure_links+=1
                if fault=='rev':self.link.tuner.profile.rev+=1
                if fault=='return':self.radio(-60)
                if fault=='timeout':self.now+=1501
            self.feedback('OFF_DENIED')
            self.assertFalse(self.link.busy(),fault)
            self.assertEqual(self.commands,[9],fault)

    def test_ordered_ack_is_not_proof_of_a_locked_or_powered_off_car(self):
        self.ordered(86)
        self.ack('POWER_ACK')
        self.assertEqual(self.feedback('OFF_ACK',bits=86),'LOCKING')
        self.ack('LOCKED')
        self.assertEqual(self.feedback('VERIFY_LOCK','U111A',86),'VERIFY_LOCK')
        self.now+=3001
        self.link.tick()
        self.assertNotIn(self.link.phase,('FINAL_LOCK','FINAL_OFF'))
        self.assertEqual(self.commands,[9,7])

    def test_exact_threshold_can_settle_from_the_other_side(self):
        self.poll()
        for _ in range(10):
            self.radio(-62);self.poll()
        for _ in range(3):
            self.radio(-82);state=self.poll()[4]
        self.assertEqual(state,'FAR')
        for _ in range(3):
            self.radio(-70);state=self.poll()[4]
        self.assertEqual(state,'NEAR')

    def test_radio_lease_expires_and_revision_change_discards_evidence(self):
        session=self.poll()[3]
        self.radio(-60);self.radio(-60)
        self.assertEqual(self.poll()[4],'NEAR')
        self.now+=2301;self.link.tick()
        self.assertEqual(self.link.usb('KHM2? ABCD0001 '+session+' 17'),'KERR STALE')
        self.assertEqual(self.poll()[4],'NO_SIGNAL')
        self.radio(-60);self.radio(-60)
        self.link.tuner.profile.rev+=1
        self.assertEqual(self.poll()[4],'NO_SIGNAL')
        self.assertEqual(self.commands,[])

    def test_reopened_or_moving_after_first_locked_read_skips_all_followups(self):
        for new in ('L101A1','L011A1','L110A1','U111A1','X111A1'):
            self.setUp()
            self.proximity(30,'U111A1')
            self.assertEqual(self.event('KHF2','U111A1',30),'LOCKING')
            self.car.state='READY';self.car.result='LOCKED';self.link.tick()
            self.assertEqual(self.event('KHF2','L111A1',30),'VERIFY_LOCK')
            self.now+=220
            self.assertEqual(self.event('KHF2',new,30),'LOCKED_OFF_UNCONFIRMED')
            self.assertEqual(self.commands,[7])

    def trend_frame(self,raw,step=600,enhanced=True):
        self.now+=step
        self.link.tuner.trend=tuning.ApproachTrend
        self.link.tuner.profile.far=84
        self.link.read_rssi=lambda handle:raw
        watch=self.link.range
        suffix=' ABCD0001 ABCDEF012345 AABBCCDDEEFF'
        frame=tuning.ApproachTrend.observe(watch,'KTRD?'+suffix,True) if enhanced else watch.observe('KOBS?'+suffix,True)
        return frame.split()

    def trend_walk(self):
        trace=[self.trend_frame(db,600 if n<3 else 250) for n,db in enumerate((-82,-79,-77,-75,-73,-72,-71))]
        self.assertEqual(trace[2][-1],'BOOST')
        self.assertEqual(trace[-1][4],'NEAR')
        self.assertEqual(trace[-1][-1],'ASSIST')
        return trace[-1][3]

    def test_trend_rejects_spike_bounce_step_stale_loss_and_below_floor(self):
        for seq in [(-87,-87,-87,-71,-87,-87),(-82,-81,-71,-71,-71,-71),
                    (-82,-79,-77,-74,-74,-74),(-82,-77,-81,-75,-76,-72),
                    (-82,-79,-76,None,-73,-72),(-81,-79,-76,-75,-73,-71)]:
            self.setUp()
            for n,raw in enumerate(seq):
                step=1800 if seq[-1]==-71 and n==3 else 600
                self.assertNotEqual(self.trend_frame(raw,step)[4],'NEAR')
        for raw in (-82,-79,-77,-75,-73,-72,-71):
            self.assertNotEqual(self.trend_frame(raw,600,False)[4],'NEAR')
        self.assertFalse(self.commands)

    def test_trend_bound_to_profile_session_and_client(self):
        for mode in ('phone','rev','normal','stale'):
            self.setUp()
            session=self.trend_walk()
            if mode=='phone':
                self.phone.secure_links+=1
                self.assertEqual(self.trend_frame(-71)[4],'NO_PHONE')
            elif mode=='rev':
                self.link.tuner.profile.rev+=1
                self.assertEqual(self.trend_frame(-71)[4],'MID')
            elif mode=='normal':
                self.assertEqual(self.trend_frame(-71,enhanced=False)[4],'MID')
            else:
                self.now+=1600
            self.assertEqual(self.link.usb('KHM2? STATEU ABCD0001 '+session+' 17'),'KERR STALE')

    def test_trend_new_pair_after_auth_and_stationary_recheck(self):
        for raw in (-73,-74,None):
            for condition in ('L111A','L110A','L101A','L011A','U111A'):
                self.setUp()
                session=self.trend_walk()
                answer=self.link.usb('KHM2? STATEU ABCD0001 '+session+' 17')
                self.assertTrue(answer.startswith('KHT2 '))
                self.ticket=answer[5:];self.digest=''
                self.assertEqual(self.event('KHM2','L111A',17),'CONNECTING')
                self.car.state='READY';self.link.tick()
                self.link.read_rssi=lambda h:raw
                self.now+=160;self.link.tick()
                self.assertEqual(self.link.phase,'PROXIMITY')
                self.now+=230;self.link.tick()
                if raw==-73:
                    self.assertEqual(self.link.phase,'VERIFY')
                    self.event('KHF2',condition,17)
                else:
                    self.assertEqual(self.link.phase,'PROXIMITY')
                self.assertEqual(len(self.commands),int(raw==-73 and condition=='L111A'))

    def test_trend_boost_expires_and_original_full_strength_uses_original_gate(self):
        for n in range(17):
            frame=self.trend_frame(-82+min(6,2*n),250)
            if n==2:self.assertEqual(frame[-1],'BOOST')
        self.assertEqual(frame[-1],'BASE')
        for raw in (-68,-67,-67):
            frame=self.trend_frame(raw)
        self.assertEqual((frame[4],frame[-1]),('NEAR','BASE'))
        self.assertTrue(self.link.usb('KHM2? STATEU ABCD0001 '+frame[3]+' 17').startswith('KHT2 '))
        self.assertFalse(self.link.next_assisted)
