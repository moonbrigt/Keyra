"""Real board dispatch; simulated clocks, car and phone. No device access."""
from unittest import TestCase
import test_guarded_departure as fixture


class FarDirectTests(TestCase):
    def window(self):
        c=fixture.DepartureGuardTests()
        c.setUp()
        self.c,self.f,self.p,self.v=c,c.f,c.p,c.v
        self.p.tuner.profile.near,self.p.tuner.profile.far=70,80
        for _ in range(10):c.sample(-65)
        for level in (-80,-81):frame=c.sample(level)
        self.assertEqual(frame[4],'FAR')
        return frame[3]

    def begin(self,bits=18,report='U111A'):
        session=self.window()
        reply=self.c.r.dispatch('KHM2? FAR4 ABCD0001 '+session+' '+str(bits))
        self.assertTrue(reply.startswith('KHT2 '),reply)
        self.f.ticket=reply[5:]
        result=self.f.event(bits=bits,value=report)
        self.p.read_rssi.reset_mock()
        return result

    def ready(self,bits=18):
        self.assertEqual(self.begin(bits),'CONNECTING')
        self.v.state='READY'
        self.assertEqual(self.c.tick(None),'VERIFY')

    def test_observed_rebounds_and_missing_rssi_do_not_cancel_or_read_again(self):
        for raw in (-77,-79,-70,-45,None,0):
            with self.subTest(raw=raw):
                self.assertEqual(self.begin(),'CONNECTING')
                self.assertEqual(self.c.tick(raw,3500),'CONNECTING')
                self.v.state='READY'
                self.assertEqual(self.c.tick(raw),'VERIFY')
                self.assertEqual(self.f.event('KHF2','U111A',18),'LOCKING')
                self.assertEqual(self.f.commands,[7])
                self.p.read_rssi.assert_not_called()

    def test_driving_open_door_or_unknown_before_start_never_connects_or_locks(self):
        for report in ('U011A','U101A','U110A','U000X','X111A','L111A'):
            with self.subTest(report=report):
                self.assertNotEqual(self.begin(report=report),'CONNECTING')
                self.v.connect.assert_not_called()
                self.assertEqual(self.f.commands,[])

    def test_new_gear_speed_door_or_lock_change_before_send_stops_lock(self):
        for report in ('U011A','U101A','U110A','U000X','X111A','L111A'):
            with self.subTest(report=report):
                self.ready()
                self.f.event('KHF2',report,18)
                self.assertEqual(self.f.commands,[])
                self.assertFalse(self.p.busy())

    def test_disconnect_security_loss_phone_or_settings_change_blocks_without_tick(self):
        for reason in ('disconnect','security','phone','settings','maintenance','key'):
            with self.subTest(reason=reason):
                self.ready()
                if reason=='disconnect':self.f.phone.handle=None
                elif reason=='security':self.f.phone.authenticated=False
                elif reason=='phone':self.f.phone.secure_links+=1
                elif reason=='settings':self.p.tuner.profile.rev+=1
                elif reason=='maintenance':self.p.tuner.mode=True
                else:self.v.material=None
                self.f.event('KHF2','U111A',18)
                self.assertEqual(self.f.commands,[])

    def test_authentication_failure_and_expired_report_cannot_use_crossing(self):
        for reason in ('auth','connect_timeout','report_timeout'):
            self.assertEqual(self.begin(),'CONNECTING')
            if reason=='auth':
                self.v.state='AUTH_REJECTED';self.c.tick(-81)
            elif reason=='connect_timeout':self.c.tick(-81,15001)
            else:
                self.v.state='READY';self.c.tick(-81)
                self.f.now+=701;self.f.event('KHF2','U111A',18)
            self.assertFalse(self.p.busy())
            self.assertEqual(self.f.commands,[])
            self.f.event('KHF2','U111A',18)
            self.assertEqual(self.f.commands,[])

    def test_success_requires_lock_readback_and_no_second_command(self):
        self.ready()
        self.assertEqual(self.f.event('KHF2','U111A',18),'LOCKING')
        self.assertEqual(self.f.event('KHF2','U111A',18),'STALE')
        self.f.ack('LOCKED')
        self.assertEqual(self.p.phase,'VERIFY_LOCK')
        self.f.event('KHF2','U111A',18)
        self.assertEqual(self.p.phase,'VERIFY_LOCK')
        self.assertEqual(self.f.event('KHF2','L111A',18),'LOCKED')
        self.f.event('KHF2','L111A',18)
        self.assertEqual(self.f.commands,[7])

    def test_ordered_actions_keep_each_new_parking_report_without_rssi(self):
        for change in ('','BEFORE','OFF_ACK','WIN_ACK'):
            with self.subTest(change=change):
                self.ready(94)
                self.assertEqual(self.f.feedback('VERIFY'),'BEFORE')
                self.c.tick(-45)
                self.f.feedback('BEFORE','U101A' if change=='BEFORE' else 'U111A')
                if change=='BEFORE':
                    self.assertEqual(self.f.commands,[]);continue
                self.f.ack('POWER_ACK')
                self.f.feedback('OFF_ACK','U011D' if change=='OFF_ACK' else 'U111D')
                if change=='OFF_ACK':
                    self.assertEqual(self.f.commands,[9]);continue
                self.f.ack('WINDOW_ACK')
                self.f.feedback('WIN_ACK','U110D' if change=='WIN_ACK' else 'U111D')
                self.assertEqual(self.f.commands,[9,12] if change=='WIN_ACK' else [9,12,7])
                self.p.read_rssi.assert_not_called()

    def test_direct_query_cannot_bypass_freeze_with_unlock_proof_or_select_review(self):
        for bits,tail in ((18,' 112233445566'),(36,''),(38,''),(17,''),(7,'')):
            session=self.window()
            reply=self.c.r.dispatch('KHM2? FAR4 ABCD0001 '+session+' '+str(bits)+tail)
            self.assertEqual(reply,'KERR CHECK')
            self.assertEqual(self.f.commands,[])

    def test_direct_rejects_old_crossing_or_wrong_session_and_cannot_replay_ticket(self):
        for reason in ('stale','wrong','no_phone','return'):
            session=self.window()
            if reason=='stale':self.f.now+=1501
            elif reason=='wrong':session='000000000000'
            elif reason=='no_phone':self.f.phone.handle=None
            else:self.c.sample(-65)
            self.assertEqual(self.c.r.dispatch('KHM2? FAR4 ABCD0001 '+session+' 18'),'KERR STALE')
            self.assertFalse(self.f.commands)
        self.ready()
        self.assertEqual(self.f.event(bits=18,value='U111A'),'STALE')
        self.assertEqual(self.f.commands,[])

    def test_direct_total_lifetime_is_bounded_and_finish_clears_crossing(self):
        self.ready(94)
        self.f.feedback('VERIFY')
        self.f.now=self.p.direct_at+30000
        self.assertFalse(self.p.in_range())
        self.f.feedback('BEFORE')
        self.assertEqual(self.f.commands,[])
        self.assertIsNone(self.p.far_sample)

    def test_capability_reply_is_read_only_and_matches_board_and_request(self):
        self.window()
        self.assertEqual(self.c.r.dispatch('KFD? ABCD0001 112233445566'),'KFD ABCD0001 112233445566 1')
        for query in ('KFD? ABCD0002 112233445566','KFD? ABCD0001 1122','KFD? ABCD0001 112233445566 extra'):
            self.assertEqual(self.c.r.dispatch(query),'KERR CHECK')
        self.v.connect.assert_not_called()
        self.assertEqual(self.f.commands,[])
