"""Actual board dispatch and fake clocks, radios and body. No serial or BLE access."""
from unittest import TestCase
import test_prep


class DepartureGuardTests(TestCase):
    def setUp(self):
        r = test_prep.PrepareTests()
        r.setUp()
        self.r, self.f, self.p, self.v = r, r.f, r.p, r.v
        self.p.tuner.profile.near, self.p.tuner.profile.far = 80, 100

    def sample(self, dbm):
        self.f.now += 600
        self.p.read_rssi.return_value = dbm
        return self.r.dispatch("KOBS? ABCD0001 123456789ABC 112233445566").split()

    def window(self, review=False):
        for _ in range(10):
            frame = self.sample(-100 if review else -65)
        for _ in range(4):
            frame = self.sample(-100)
        self.assertEqual(frame[4], "MID" if review else "FAR")
        self.assertEqual(frame[8], "1")
        return frame[3]

    def begin(self, bits=18, proof="", review="", level="U"):
        session = self.window(bool(review))
        req = "KHM2? " + ("AGAIN" if review else "FAR") + " ABCD0001 " + session + " " + str(bits)
        ticket = self.r.dispatch(req + (" " + (review or proof) if review or proof else ""))
        self.assertTrue(ticket.startswith("KHT2 "), ticket)
        self.f.ticket = ticket[5:]
        return self.f.event(bits=bits, value=level+"111A")

    def tick(self, raw, delay=220):
        self.p.read_rssi.return_value = raw
        self.f.now += delay
        self.p.tick()
        return self.p.phase

    def test_disconnect_is_not_a_departure_at_the_lower_limit(self):
        for tail in ((-99,-99),(-99,-100),(-100,-101),(-100,-99),(-100,-100)):
            self.setUp()
            for _ in range(10):
                self.sample(-65)
            first,second=[self.sample(dbm)[4] for dbm in tail]
            self.assertEqual(first,"MID")
            self.assertEqual(second,"FAR" if tail==(-100,-100) else "NO_SIGNAL" if tail[-1]<-100 else "MID")
            self.f.phone.handle=None
            self.assertEqual(self.sample(-100)[4],"NO_PHONE")
            self.assertFalse(self.f.commands)

    def test_recover_on_two_consecutive_far_without_early_actuation(self):
        self.assertEqual(self.begin(), "CONNECTING")
        self.v.state = "READY"
        self.assertEqual(self.tick(-99), "CONNECTING")
        self.assertEqual(self.tick(-100), "CONNECTING")
        self.assertFalse(self.f.commands)
        self.assertEqual(self.tick(-100), "VERIFY")
        self.assertEqual(self.f.event("KHF2","U111A",18),"LOCKING")
        self.assertEqual(self.f.commands,[7])

    def test_wait_is_bounded_even_if_no_further_reading(self):
        for value,ms,result in ((-99,220,"FAR_RETURN"),(-96,220,"FAR_RETURN"),(None,600,"FAR_UNSTABLE"),(-100,601,"FAR_UNSTABLE")):
            self.setUp()
            self.assertEqual(self.begin(),"CONNECTING")
            self.assertEqual(self.tick(-99),"CONNECTING")
            self.assertEqual(self.tick(value,ms),result)
            self.assertFalse(self.f.commands)

    def test_clear_return_expiry_loss_or_bad_guard(self):
        for kind,result in (("jump","FAR_RETURN"),("stale","FAR_EXPIRED"),("lost","PHONE_LOST"),("rev","CHANGED")):
            self.setUp()
            self.assertEqual(self.begin(),"CONNECTING")
            if kind=="lost":self.f.phone.handle=None
            if kind=="rev":self.p.tuner.profile.rev+=1
            self.assertEqual(self.tick(-97 if kind=="jump" else -100,3001 if kind=="stale" else 220),result)
            self.assertFalse(self.f.commands)

    def test_wait_between_steps_retains_ack_and_requires_fresh_car(self):
        for bad in (True,False):
            self.setUp()
            self.assertEqual(self.begin(94),"CONNECTING")
            self.v.state="READY"
            self.assertEqual(self.tick(-100),"VERIFY")
            self.assertEqual(self.f.feedback("VERIFY"),"BEFORE")
            self.tick(-100)
            self.assertEqual(self.f.feedback("BEFORE"),"POWERING")
            self.f.ack("POWER_ACK")
            self.tick(-99)
            self.assertEqual(self.f.feedback("OFF_ACK"),"FAR_WAIT")
            self.tick(-100)
            self.assertEqual(self.f.feedback("OFF_ACK"),"FAR_WAIT")
            self.assertEqual(self.f.commands,[9])
            self.tick(-100)
            self.f.feedback("OFF_ACK","U110A" if bad else "U111A")
            self.assertEqual(self.f.commands,[9] if bad else [9,12])

    def test_held_verify_cannot_commit_until_recovered(self):
        self.begin()
        self.v.state="READY"
        self.tick(-100)
        self.tick(-99)
        self.assertEqual(self.f.event("KHF2","U111A",18),"FAR_WAIT")
        self.assertFalse(self.f.commands)
        self.tick(-100)
        self.tick(-100)
        self.assertEqual(self.f.event("KHF2","U111A",18),"LOCKING")
        self.assertEqual(self.f.commands,[7])

    def unlock(self):
        self.r.start()
        self.assertEqual(self.r.press("L111A"),"CONNECTING")
        self.r.signal()
        self.assertEqual(self.f.event("KHF2","L111A",3),"UNLOCKING")
        self.f.ack("UNLOCKED")
        self.assertEqual(self.f.event("KHF2","U111A",3),"UNLOCKED")
        return self.f.ticket.split()[-1]

    def test_only_matched_physical_unlock_can_depart_inside_cooldown(self):
        for fault in ("","nonce","stale","phone","revision","no_proof"):
            self.setUp()
            proof=self.unlock()
            if fault=="stale":self.f.now+=120000
            if fault=="phone":self.f.phone.secure_links+=1
            if fault=="revision":self.p.tuner.profile.rev+=1
            if fault=="nonce":proof="000000000000" if proof!="000000000000" else "111111111111"
            if fault=="no_proof":
                self.assertEqual(self.begin(),"COOLDOWN")
            elif fault:
                session=self.window()
                self.assertEqual(self.r.dispatch("KHM2? FAR ABCD0001 "+session+" 18 "+proof),"KERR EXIT")
            else:
                self.assertEqual(self.begin(proof=proof),"CONNECTING")
                self.v.state="READY"
                self.assertEqual(self.tick(-100),"VERIFY")
                self.assertEqual(self.f.event("KHF2","U111A",18),"LOCKING")
            self.assertEqual(self.f.commands,[5] if fault else [5,7])

    def test_review_never_relocks_confirmed_locked_car(self):
        self.assertEqual(self.begin(94,review="L",level="L"),"CONNECTING")
        self.v.state="READY"
        self.tick(-100)
        self.assertEqual(self.f.feedback("VERIFY","L111A"),"BEFORE")
        self.tick(-100)
        self.assertEqual(self.f.feedback("BEFORE","L111A"),"POWERING")
        self.f.ack("POWER_ACK")
        self.assertEqual(self.f.feedback("OFF_ACK","L111D"),"WINDOWING")
        self.f.ack("WINDOW_ACK")
        self.assertEqual(self.f.feedback("WIN_ACK","L111D"),"REVIEW_DONE")
        self.assertEqual(self.f.commands,[9,12])

    def test_review_lock_only_on_explicit_unlocked_state(self):
        for snapshot in ("U111A","L111A","X111A","U101A","U110A","U011D"):
            self.setUp()
            self.assertEqual(self.begin(18,review="U"),"CONNECTING")
            self.v.state="READY"
            self.tick(-100)
            self.f.event("KHF2",snapshot,18)
            self.assertEqual(self.f.commands,[7] if snapshot=="U111A" else [])

    def test_review_snapshot_change_blocks_next_action(self):
        self.assertEqual(self.begin(90,review="L",level="L"),"CONNECTING")
        self.v.state="READY"
        self.tick(-100)
        self.assertEqual(self.f.feedback("VERIFY","L111A",90),"BEFORE")
        self.tick(-100)
        self.assertEqual(self.f.feedback("BEFORE","U111A",90),"CHANGED")
        self.assertFalse(self.f.commands)
