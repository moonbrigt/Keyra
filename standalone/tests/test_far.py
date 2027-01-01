"""Native connected-phone RSSI tests. No radio, USB or vehicle is opened."""
import unittest
import test_power as fixture


class DepartureTests(unittest.TestCase):
    def begin(self, bits=94, issue=True):
        c = fixture.PowerTests()
        c.setUp()
        self.c, self.p = c, c.link
        self.rssi = -60
        self.p.read_rssi = lambda handle: self.rssi
        for _ in range(11):
            c.now += 500
            frame = c.poll()
        self.assertEqual('NEAR', frame[4])
        self.rssi = -91
        for _ in range(5):
            c.now += 500
            frame = c.poll()
        self.assertEqual('FAR', frame[4])
        self.session = frame[3]
        self.at = c.now
        if not issue:
            return
        response = self.p.usb('KHM2? STATE ABCD0001 '+self.session+' '+str(bits))
        self.assertTrue(response.startswith('KHT2 '), response)
        c.ticket = response[5:]
        c.digest = ''
        self.rssi = None
        self.assertEqual('CONNECTING', c.event(bits=bits, value='L111A' if bits==36 else 'U111A'))
        c.car.state = 'AUTHENTICATING'

    def ready(self):
        self.c.car.state='READY'
        self.c.now+=100
        self.p.tick()
        self.assertEqual(self.p.phase, 'VERIFY')

    def ordered(self):
        self.begin()
        c=self.c
        self.ready()
        self.assertEqual(c.feedback('VERIFY'), 'BEFORE')
        c.now+=210
        self.assertEqual(c.feedback('BEFORE'), 'POWERING')
        self.assertEqual([9], c.commands)

    def test_isolated_weak_signal_not_eligible(self):
        self.begin(issue=False)
        c=self.c
        self.rssi=-60
        for _ in range(4):
            c.now+=600
            c.poll()
        self.rssi=-91
        c.now+=600
        self.assertNotEqual('FAR', c.poll()[4])
        self.assertEqual(self.p.usb('KHM2? STATE ABCD0001 '+self.session+' 94'), 'KERR STALE')
        self.assertEqual([], c.commands)

    def test_expiry_measured_from_rssi_not_car_auth_or_ticket(self):
        self.begin()
        self.c.now+=3001
        self.rssi=-92
        self.p.tick()
        self.assertEqual('NO_RANGE',self.p.phase)
        self.assertFalse(self.c.commands)
        self.assertIsNone(self.p.far_sample)
        self.assertEqual('KERR STALE', self.p.usb('KHM2? STATE ABCD0001 '+self.session+' 94'))

    def test_reader_latency_does_not_revive_expired_departure(self):
        self.begin()
        def late(handle):
            self.c.now+=301
            return -94
        self.c.now+=2800
        self.p.read_rssi=late
        self.p.tick()
        self.assertEqual('NO_RANGE', self.p.phase)
        self.assertFalse(self.c.commands)

    def test_car_can_connect_slowly_only_while_same_phone_remains_far(self):
        self.begin()
        self.rssi=-91
        for _ in range(10):
            self.c.now+=400
            self.p.tick()
        self.rssi=None
        self.ready()
        self.assertEqual(self.c.feedback('VERIFY'), 'BEFORE')
        self.c.now+=210
        self.assertEqual(self.c.feedback('BEFORE'), 'POWERING')

    def test_lock_only_and_optional_steps_do_not_need_second_pair(self):
        for bits,command in ((18,7),(86,9),(90,12),(94,9)):
            self.begin(bits)
            self.ready()
            if bits==18:
                self.assertEqual('LOCKING',self.c.event('KHF2','U111A',bits))
            else:
                self.assertEqual(self.c.feedback('VERIFY',bits=bits),'BEFORE')
                self.c.now+=210
                self.c.feedback('BEFORE',bits=bits)
            self.assertEqual([command],self.c.commands)

    def inside(self):
        self.begin(issue=False)
        self.rssi=-60
        for _ in range(3):
            self.c.now+=600
            self.c.poll()

    def measure(self,raw,gap):
        self.rssi=raw
        self.c.now+=gap
        return self.c.poll()[4]

    def test_trigger_first_stable_pair_including_equal_threshold(self):
        for first,second in ((-82,-82),(-91,-88),(-91,-82),(-82,-100)):
            self.inside()
            self.assertEqual('MID',self.measure(first,500))
            self.assertEqual('FAR',self.measure(second,400))
            self.assertTrue(self.p.usb('KHM2? STATE ABCD0001 '+self.session+' 94').startswith('KHT2 '))

    def test_one_sample_or_399_ms_is_not_enough(self):
        self.inside()
        self.assertEqual('MID',self.measure(-83,600))
        self.assertEqual('MID',self.measure(-90,399))
        self.assertEqual('KERR STALE',self.p.usb('KHM2? STATE ABCD0001 '+self.session+' 94'))
        self.assertEqual('FAR',self.measure(-82,200))

    def test_return_unknown_or_gap_breaks_initial_window(self):
        for middle in (-81,-70,None,-101):
            self.inside()
            self.assertEqual('MID',self.measure(-90,500))
            self.assertNotEqual('FAR',self.measure(middle,300))
            self.assertNotEqual('FAR',self.measure(-90,300))
        self.inside()
        self.assertEqual('MID',self.measure(-90,500))
        self.assertNotEqual('FAR',self.measure(-90,3001))

    def test_rebound_inside_far_side_does_not_cancel_any_step(self):
        for signal in (-88,-82,None):
            self.begin()
            self.rssi=signal
            self.ready()
            self.assertEqual('BEFORE',self.c.feedback('VERIFY'))
            self.c.now+=230
            self.p.tick()
            self.assertEqual('POWERING',self.c.feedback('BEFORE'))
            self.rssi=-96
            self.c.now+=240
            self.c.ack('POWER_ACK')
            self.rssi=signal
            self.c.now+=240
            self.p.tick()
            self.assertEqual('WINDOWING',self.c.feedback('OFF_ACK'))
            self.rssi=-100
            self.c.now+=240
            self.c.ack('WINDOW_ACK')
            self.rssi=signal
            self.c.now+=240
            self.p.tick()
            self.assertEqual('LOCKING',self.c.feedback('WIN_ACK'))
            self.assertEqual([9,12,7],self.c.commands)

    def test_lock_only_rebound_and_exact_return_boundary(self):
        for raw in (-82,-81,-88,None):
            self.begin(18)
            self.rssi=raw
            self.c.car.state='READY'
            self.p.tick()
            if raw==-81:
                self.assertEqual(self.p.phase,'NO_RANGE')
                self.assertFalse(self.c.commands)
            else:
                self.assertEqual(self.p.phase,'VERIFY')
                self.assertEqual('LOCKING',self.c.event('KHF2','U111A',18))
                self.assertEqual([7],self.c.commands)

    def test_review_trend_remains_independent(self):
        self.inside()
        self.assertEqual('MID',self.measure(-95,600))
        self.assertEqual('FAR',self.measure(-95,600))
        self.assertFalse(self.p.range.departing(self.c.now))
        self.assertEqual('FAR',self.measure(-95,500))
        self.assertTrue(self.p.range.departing(self.c.now))
        self.assertEqual('FAR',self.measure(-87,500))
        self.assertFalse(self.p.range.departing(self.c.now))
        self.assertEqual('KERR STALE',self.p.usb('KHM2? STATE ABCD0001 '+self.session+' 36'))

    def test_scope_does_not_survive_session_change_or_reconfigure(self):
        for change in ('phone','revision','invalid','lost'):
            self.inside()
            self.assertEqual('MID',self.measure(-90,600))
            self.assertEqual('FAR',self.measure(-82,400))
            if change=='phone':self.c.phone.secure_links+=1
            if change=='revision':self.p.tuner.profile.rev+=1
            if change=='invalid':self.measure(0,200)
            if change=='lost':self.c.phone.authenticated=False
            self.assertEqual('KERR STALE',self.p.usb('KHM2? STATE ABCD0001 '+self.session+' 94'))
            self.assertFalse(self.c.commands)

    def test_connection_return_or_change_prevents_first_send(self):
        for fault in ('strong','one_db_inside','owner','rev','link','disconnect','time','mode'):
            self.begin()
            if fault=='strong':self.rssi=-60
            if fault=='one_db_inside':self.rssi=-81
            if fault=='owner':self.c.phone.secure_links+=1
            if fault=='rev':self.p.tuner.profile.rev+=1
            if fault=='link':self.c.phone.authenticated=False
            if fault=='disconnect':self.c.phone.handle=None
            if fault=='time':self.c.now+=3001
            if fault=='mode':self.p.tuner.mode=True
            self.p.tick()
            self.assertFalse(self.p.busy(),fault)
            self.assertFalse(self.c.commands,fault)
            self.assertIsNone(self.p.far_sample)

    def test_recheck_before_first_command(self):
        for state in ('U011A','U101A','U110A','X111A','L111A'):
            self.begin()
            self.ready()
            self.assertEqual(self.c.feedback('VERIFY'),'BEFORE')
            self.c.now+=210
            self.c.feedback('BEFORE',state)
            self.assertFalse(self.p.busy(),state)
            self.assertEqual([],self.c.commands)

    def test_each_step_rechecks_every_guard(self):
        for after_windows in (False,True):
            for cause in ('phone','owner','rev','age','return','gear','speed','door','cancel'):
                self.ordered()
                c=self.c
                c.ack('POWER_ACK')
                if after_windows:
                    self.assertEqual('WINDOWING',c.feedback('OFF_ACK'))
                    c.ack('WINDOW_ACK')
                phase='WIN_ACK' if after_windows else 'OFF_ACK'
                value={'gear':'U011A','speed':'U101A','door':'U110A'}.get(cause,'U111A')
                if cause=='owner':c.phone.secure_links+=1
                if cause=='phone':c.phone.authenticated=False
                if cause=='rev':self.p.tuner.profile.rev+=1
                if cause=='cancel':self.p.usb('KHX2 '+c.ticket)
                if cause=='return':
                    self.rssi=-50
                    c.now+=240
                    self.p.tick()
                    self.rssi=-91
                    c.now+=240
                    self.p.tick()
                if cause=='age':c.now+=3001
                c.feedback(phase,value)
                self.assertFalse(self.p.busy(),(after_windows,cause))
                self.assertEqual([9,12] if after_windows else [9],c.commands,cause)
                self.assertIsNone(self.p.far_sample)

    def test_expiry_during_ack_wait_does_not_lose_result_or_send_next(self):
        self.ordered()
        self.c.now+=3100
        self.c.ack('POWER_ACK')
        self.assertEqual(self.p.phase,'OFF_ACK')
        self.assertEqual(self.c.feedback('OFF_ACK'),'NO_RANGE')
        self.assertEqual(self.c.commands,[9])

    def test_review_does_not_inherit_departure(self):
        self.begin(36)
        self.c.car.state='READY'
        self.p.tick()
        self.assertEqual('PROXIMITY',self.p.phase)
        self.c.now+=3201
        self.p.tick()
        self.assertEqual('NO_RANGE',self.p.phase)
        self.assertFalse(self.c.commands)

    def test_cancelled_ticket_never_reused_by_next_press(self):
        self.begin()
        self.p.usb('KHX2 '+self.c.ticket)
        self.assertIsNone(self.p.far_sample)
        self.c.car.state='IDLE'
        self.c.ticket=self.p.usb('KHM2? STATE BUTTON')[5:]
        self.assertEqual('CONNECTING',self.c.event(bits=3,value='U111A'))
        self.c.car.state='READY'
        self.p.tick()
        self.assertEqual('PROXIMITY',self.p.phase)
        self.assertFalse(self.c.commands)

    def test_return_after_host_read_still_reports_range_reason(self):
        for stage in ('VERIFY','BEFORE'):
            self.begin()
            self.ready()
            if stage=='BEFORE':
                self.assertEqual(self.c.feedback('VERIFY'),'BEFORE')
            self.rssi=-55
            self.c.now+=240
            self.p.tick()
            self.assertEqual('NO_RANGE', self.c.feedback(stage))
            self.assertEqual([], self.c.commands)
            self.assertFalse(self.p.busy())

    def test_final_lock_readback_still_required_after_signal_lapses(self):
        self.ordered()
        self.c.ack('POWER_ACK')
        self.assertEqual(self.c.feedback('OFF_ACK'), 'WINDOWING')
        self.c.ack('WINDOW_ACK')
        self.assertEqual(self.c.feedback('WIN_ACK'), 'LOCKING')
        self.c.now+=3001
        self.c.ack('LOCKED')
        self.assertEqual(self.c.feedback('VERIFY_LOCK','L111D'),'VERIFY_LOCK')
        self.c.now+=250
        self.assertEqual(self.c.feedback('VERIFY_LOCK','L111D'),'FINAL_OFF')
        self.assertEqual([9,12,7],self.c.commands)
        self.assertIsNone(self.p.far_sample)
