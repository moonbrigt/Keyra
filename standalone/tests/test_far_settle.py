"""Negotiated pre-command pause. Fake clocks, vehicle feedback and radio only."""
from unittest import TestCase
import test_guarded_departure as fixture


class FarSettleTests(TestCase):
    def begin(self, bits=94):
        c=fixture.DepartureGuardTests()
        c.setUp()
        self.case,self.f,self.p,self.v,self.tick=c,c.f,c.p,c.v,c.tick
        self.p.tuner.profile.near,self.p.tuner.profile.far=70,80
        for _ in range(10):c.sample(-65)
        for level in (-80,-81):frame=c.sample(level)
        self.assertEqual(frame[4],'FAR')
        reply=c.r.dispatch('KHM2? FAR3 ABCD0001 '+frame[3]+' '+str(bits))
        self.assertTrue(reply.startswith('KHT2 '),reply)
        self.f.ticket=reply[5:]
        self.assertEqual(self.f.event(bits=bits,value='U111A'),'CONNECTING')
        self.assertTrue(self.p.settling())
        self.v.state='READY'

    def test_first_observed_failure_paths_can_recover_without_early_send(self):
        for tail in ((-77,),(-79,-79),(-79,-81,-79),(-70,-81,None)):
            self.begin()
            for value in tail+(-80,):
                self.assertEqual(self.tick(value),'CONNECTING')
                self.assertEqual(self.f.commands,[])
            self.assertEqual(self.tick(-82),'VERIFY')
            self.assertEqual(self.f.feedback('VERIFY'),'BEFORE')
            self.assertEqual(self.f.commands,[])
            self.tick(-84)
            self.assertEqual(self.f.feedback('BEFORE'),'POWERING')
            self.assertEqual(self.f.commands,[9])

    def test_no_return_or_timeout_can_be_revived(self):
        for tail,want in [([(-70,220),(-69,220)],'FAR_NEAR'),
                          ([(-78,220),(-78,1760),(-82,240)],'FAR_TIMEOUT'),
                          ([(-79,220),(-82,1780),(-82,220)],'FAR_TIMEOUT'),
                          ([(-78,220),(None,2000)],'FAR_TIMEOUT'),
                          ([(-77,220),(-82,3001)],'FAR_EXPIRED')]:
            self.begin()
            for val,ms in tail:self.tick(val,ms)
            self.assertEqual(self.p.phase,want)
            self.assertEqual(self.tick(-82),want)
            self.assertEqual(self.f.commands,[])

    def test_disconnect_changed_phone_or_revision_cancels_drift(self):
        for reason in ('disconnect','owner','settings'):
            self.begin(18)
            self.assertEqual(self.tick(-77),'CONNECTING')
            if reason=='disconnect':self.f.phone.handle=None
            elif reason=='owner':self.f.phone.secure_links+=1
            else:self.p.tuner.profile.rev+=1
            self.assertIn(self.tick(-81),('PHONE_LOST','CHANGED'))
            self.assertEqual(self.f.commands,[])

    def test_fresh_report_after_long_hold_must_still_be_safe(self):
        for report in ('U111A','U011A','U101A','U110A','L111A','X111A'):
            self.begin(18)
            self.assertEqual(self.tick(-80),'VERIFY')
            for level in [-77]*6+[-81]:
                self.tick(level)
                self.assertEqual(self.f.event('KHF2','U111A',18),'FAR_WAIT')
                self.assertEqual(self.f.commands,[])
            self.tick(-80)
            self.f.event('KHF2',report,18)
            self.assertEqual(self.f.commands,[7] if report=='U111A' else [])

    def test_no_relaxation_after_first_command(self):
        self.begin()
        self.assertEqual(self.tick(-81),'VERIFY')
        self.assertEqual(self.f.feedback('VERIFY'),'BEFORE')
        self.tick(-81)
        self.assertEqual(self.f.feedback('BEFORE'),'POWERING')
        self.assertFalse(self.p.settling())
        self.f.ack('POWER_ACK')
        self.tick(-77)
        self.assertEqual(self.f.feedback('OFF_ACK'),'FAR_RETURN')
        self.assertEqual(self.f.commands,[9])

    def test_cannot_restart_budget_or_reuse_one_reading(self):
        self.begin()
        for raw,ms in [(-77,220),(-82,220),(-82,20),(-79,220),(-80,220),(-78,220)]:
            self.assertEqual(self.tick(raw,ms),'CONNECTING')
        self.assertEqual(self.tick(-84,1150),'FAR_TIMEOUT')
        self.assertFalse(self.f.commands)

    def test_stable_signal_no_delay_and_legacy_unchanged(self):
        self.begin(18)
        self.assertEqual(self.tick(-80),'VERIFY')
        self.assertEqual(self.f.event('KHF2','U111A',18),'LOCKING')
        self.assertEqual(self.f.commands,[7])
        for review in ('','U'):
            c=fixture.DepartureGuardTests()
            c.setUp()
            self.assertEqual(c.begin(18,review=review),'CONNECTING')
            self.assertFalse(c.p.settling())
            self.assertEqual(c.tick(-97),'FAR_RETURN')
            self.assertFalse(c.f.commands)
