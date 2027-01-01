"""Offline original dispatcher with simulated clock, radio and car; never opens devices."""
from unittest import TestCase
import test_guarded_departure as fixture


class DepartureV2Tests(TestCase):
    def start(self,bits=94,warm=None,client=None,busy=False):
        self.c=fixture.DepartureGuardTests();self.c.setUp()
        self.f,self.p,self.v=self.c.f,self.c.p,self.c.v
        self.r=self.c.r
        self.p.tuner.profile.near,self.p.tuner.profile.far=70,80
        if warm is not None:self.r.start(ready=warm)
        for _ in range(10):
            self.c.sample(-65)
            if warm is not None:self.r.ping(ms=0)
        for raw in (-80,-81):
            frame=self.c.sample(raw)
            if warm is not None:self.r.ping(ms=0)
        query='KHM2? FAR5 ABCD0001 '+frame[3]+' '+str(bits)
        if warm is not None:query+=' '+(client or self.r.client)
        ticket=self.r.dispatch(query)
        self.assertTrue(ticket.startswith('KHT2 '),ticket)
        self.f.ticket=ticket[5:]
        if busy:self.v.state='READY';self.v.handle=7
        self.assertEqual(self.f.event(bits=bits,value='U111A'),'RETRY_WAIT' if busy else 'CONNECTING')
        self.p.read_rssi.reset_mock()
        self.bits=bits

    def feedback(self,phase,value='U111A'):
        if self.bits==18:return self.f.event('KHF2',value,18)
        return self.f.feedback(phase,value)

    def retry(self,cause='TIMEOUT'):
        self.v.state=cause;self.v.handle=None
        self.p.tick()
        self.assertEqual(self.p.phase,'RETRY_WAIT')
        self.assertEqual(self.p.retries,1)
        self.f.now+=800;self.p.tick()
        self.assertEqual(self.p.phase,'RETRY_CHECK')

    def complete(self):
        self.v.state='READY';self.p.tick()
        self.assertEqual(self.p.phase,'VERIFY')
        if self.bits==18:
            self.assertEqual(self.feedback('VERIFY'),'LOCKING')
        else:
            self.assertEqual(self.feedback('VERIFY'),'BEFORE')
            self.f.now+=220
            self.assertEqual(self.feedback('BEFORE'),'POWERING')
            self.f.ack('POWER_ACK')
            self.assertEqual(self.feedback('OFF_ACK','U111D'),'WINDOWING')
            self.f.ack('WINDOW_ACK')
            self.assertEqual(self.feedback('WIN_ACK','U111D'),'LOCKING')
        self.f.ack('LOCKED')
        self.feedback('VERIFY_LOCK','L111D')
        if self.bits!=18:
            self.f.now+=220;self.feedback('VERIFY_LOCK','L111D')
        self.assertEqual(self.p.phase,'LOCKED' if self.bits==18 else 'FINAL_OFF')

    def test_reuses_only_current_ready_or_in_progress_standby_without_reconnecting(self):
        for bits in (18,94):
            for ready in (True,False):
                self.start(bits,ready)
                self.assertEqual(self.v.connect.call_count,1)
                self.assertEqual(self.p.reused,1 if ready else 2)
                self.complete()
                self.assertEqual(self.v.connect.call_count,1)
                self.assertEqual(self.f.commands,[7] if bits==18 else [9,12,7])
                self.p.read_rssi.assert_not_called()
                # Departure releases the vehicle after completion, allowing sleep.
                self.assertFalse(self.r.prep.active)
                self.assertFalse(self.p.owned)

    def test_old_or_different_standby_client_requires_new_authentication(self):
        self.start(warm=True,client='000000000000')
        self.assertEqual(self.p.reused,0)
        self.assertEqual(self.v.connect.call_count,2)
        self.assertEqual(self.f.commands,[])

    def test_transient_failure_retries_once_after_fresh_report_then_preserves_order(self):
        for bits in (18,94):
            for cause in ('TIMEOUT','CAR_NOT_FOUND'):
                self.start(bits);self.retry(cause)
                self.assertEqual(self.v.connect.call_count,1)
                self.assertEqual(self.feedback('RETRY_CHECK'),'CONNECTING')
                self.assertEqual(self.v.connect.call_count,2)
                self.complete()
                self.assertEqual(self.f.commands,[7] if bits==18 else [9,12,7])
                self.p.read_rssi.assert_not_called()
                diag=self.r.dispatch('KDT5 '+self.f.ticket)
                self.assertTrue(diag.endswith(' 0 1 -81 -80 '+cause),diag)
                self.assertLess(len(diag),96)

    def test_second_failure_and_explicit_rejection_never_retry_again(self):
        for cause in ('AUTH_REJECTED','PROTOCOL_ERROR','WRITE_FAILED','DISCONNECTED','SESSION_EXHAUSTED'):
            self.start();self.v.state=cause;self.p.tick()
            self.assertEqual(self.p.phase,'AUTH_FAILED')
            self.assertEqual(self.p.retries,0)
            self.assertEqual(self.v.connect.call_count,1)
        self.start();self.retry();self.feedback('RETRY_CHECK')
        self.v.state='TIMEOUT';self.p.tick()
        self.assertEqual(self.p.phase,'AUTH_FAILED')
        self.assertEqual(self.v.connect.call_count,2)
        self.assertEqual(self.f.commands,[])

    def test_every_driving_or_identity_change_blocks_retry_without_tick(self):
        for change in ('gear','speed','door','unknown','lock','phone','security','key','revision','mode','expired'):
            self.start();self.retry()
            value={'gear':'U011A','speed':'U101A','door':'U110A','unknown':'X111A','lock':'L111A'}.get(change,'U111A')
            if change=='phone':self.f.phone.secure_links+=1
            if change=='security':self.f.phone.authenticated=False
            if change=='key':self.v.material={'different':True}
            if change=='revision':self.p.tuner.profile.rev+=1
            if change=='mode':self.p.tuner.mode=True
            if change=='expired':self.f.now+=701
            self.feedback('RETRY_CHECK',value)
            self.assertFalse(self.p.busy(),change)
            self.assertEqual(self.v.connect.call_count,1,change)
            self.assertFalse(self.f.commands)

    def test_after_any_actuator_attempt_never_retries(self):
        for stage in ('POWERING','WINDOWING','LOCKING'):
            self.start();self.v.state='READY';self.p.tick()
            self.feedback('VERIFY');self.f.now+=220;self.feedback('BEFORE')
            if stage in ('WINDOWING','LOCKING'):
                self.f.ack('POWER_ACK');self.feedback('OFF_ACK','U111D')
            if stage=='LOCKING':
                self.f.ack('WINDOW_ACK');self.feedback('WIN_ACK','U111D')
            self.assertEqual(self.p.phase,stage)
            self.v.state='TIMEOUT';self.p.tick()
            self.assertFalse(self.p.busy())
            self.assertEqual(self.p.retries,0)
            self.assertEqual(self.v.connect.call_count,1)

    def test_busy_connection_is_not_disconnected_or_reused(self):
        self.start(busy=True)
        self.v.disconnect.assert_not_called()
        self.f.now+=800;self.p.tick()
        self.assertEqual(self.feedback('RETRY_CHECK'),'BUSY')
        self.v.disconnect.assert_not_called()
        self.v.connect.assert_not_called()
        self.assertFalse(self.f.commands)

    def test_busy_channel_can_continue_once_if_its_owner_releases_it(self):
        self.start(busy=True)
        self.f.now+=800;self.p.tick()
        self.v.state='IDLE';self.v.handle=None
        self.assertEqual(self.feedback('RETRY_CHECK'),'CONNECTING')
        self.v.connect.assert_called_once_with(False)
        self.complete()
        self.assertEqual(self.f.commands,[9,12,7])

    def test_deadline_only_retries_unfinished_connection_not_explicit_rejection(self):
        self.start();self.f.now=self.p.deadline;self.p.tick()
        self.assertEqual(self.p.phase,'RETRY_WAIT')
        for state in ('AUTH_REJECTED','PROTOCOL_ERROR','WRITE_FAILED','DISCONNECTED','SESSION_EXHAUSTED'):
            self.start();self.v.state=state;self.f.now=self.p.deadline;self.p.tick()
            self.assertFalse(self.p.busy())
            self.assertEqual(self.p.retries,0)
            self.v.connect.assert_called_once_with(False)

    def test_retry_keeps_original_thirty_second_budget_and_cannot_replay(self):
        self.start();self.retry();self.feedback('RETRY_CHECK')
        self.f.now=self.p.direct_at+30000;self.p.tick()
        self.assertFalse(self.p.busy())
        self.assertFalse(self.f.commands)
        self.assertEqual(self.feedback('RETRY_CHECK'),'STALE')

    def test_capability_is_opt_in_and_diagnostics_are_read_only(self):
        self.start()
        self.assertEqual(self.r.dispatch('KFD? ABCD0001 112233445566'),'KFD ABCD0001 112233445566 1')
        self.assertEqual(self.r.dispatch('KFD? ABCD0001 112233445566 2'),'KFD ABCD0001 112233445566 2')
        self.assertEqual(self.r.dispatch('KFD? ABCD0001 112233445566 3'),'KERR CHECK')
        self.assertEqual(self.r.dispatch('KDT5 ABCD0001 000000000000'),'KERR STALE')
        for _ in range(10):self.r.dispatch('KDT5 '+self.f.ticket)
        self.assertEqual(self.v.connect.call_count,1)
        self.assertFalse(self.f.commands)
