"""Connection lifecycle only. Deterministic synthetic BLE callbacks, no hardware."""
import unittest
from unittest.mock import Mock
import test_phonebook, test_vehicle, test_presence


class Recovery(unittest.TestCase):
    def setUp(self):
        self.sim = test_phonebook.PhoneTests()
        self.sim.setUp()
        self.p = self.sim.p
        self.radio = self.sim.ctx.radio
        self.radio.adverts.clear()
        self.radio.approvals.clear()  # Discard the setup fixture's first enrollment.
        self.radio.gap_pair = Mock()

    def tick(self, ms):
        self.sim.ctx.clock += ms
        self.p.tick()

    def test_prelink_failure_reopens_only_the_active_enrollment_window(self):
        self.sim.begin(2,'PAIR')
        self.assertEqual([None,75000],self.radio.adverts)
        self.p.irq(2,(0,255,bytes(6)))
        self.tick(1100)
        self.assertEqual([None,75000,75000],self.radio.adverts)
        self.assertEqual('OPEN',self.p.state)
        self.p.irq(2,(0,255,bytes(6)))
        self.sim.b.usb('KPH CANCEL'+self.sim.args,self.sim.t,False)
        self.tick(1500)
        self.assertEqual('WAIT_PHONE',self.p.state)
        self.assertEqual(125000,self.radio.adverts[-1])
        self.assertEqual(2,self.radio.adverts.count(75000))

    def test_prelink_failure_while_waiting_for_known_phone_does_not_enable_enrollment(self):
        self.p.irq(2,(0,255,bytes(6)))
        self.tick(1100)
        self.assertEqual([125000],self.radio.adverts)
        self.assertEqual('WAIT_PHONE',self.p.state)
        self.assertTrue(self.p.saved)
        self.assertFalse(self.p.authenticated)
        self.assertEqual('IDLE',self.sim.b.phase)

    def test_idle_fault_does_not_permanently_silence_bound_board(self):
        original = test_presence.NVS.data['bond']
        self.p.fail('ERROR')
        self.tick(1100)
        self.assertEqual('WAIT_PHONE',self.p.state)
        self.assertEqual(125000,self.radio.adverts[-1])
        self.assertEqual(original,test_presence.NVS.data['bond'])

    def test_advertising_retry_does_not_outlive_deadline_or_enroll(self):
        self.sim.begin(2,'PAIR')
        self.tick(109950)
        self.p.irq(2,(0,255,bytes(6)))
        self.tick(1050)
        self.assertEqual(1,self.radio.adverts.count(75000))
        self.assertEqual(125000,self.radio.adverts[-1])
        self.assertEqual('EXPIRED',self.sim.b.phase)

    def test_duplicate_final_notification_does_not_abort_saving(self):
        self.sim.begin(2,'PAIR')
        p=self.p
        p.irq(1,(7,0,b'two'))
        p.irq(31,(7,4,1234))
        p.command('KC3P YES '+self.sim.b.sid)
        self.assertTrue(p.irq(30,(1,b'two',b'sim')))
        for _ in range(2):p.irq(28,(7,True,True,True,16))
        self.tick(1001)
        self.assertEqual('ADDED',self.sim.b.phase)
        self.assertEqual('NEW_LINK',p.state)
        self.assertEqual(1,p.secure_links)
        self.assertEqual(2,self.sim.b.rev)

    def test_only_just_saved_link_is_released_once_for_verified_reconnect(self):
        self.sim.begin(2,'PAIR')
        self.sim.finish(b'two')
        self.assertEqual('NEW_LINK',self.p.state)
        self.assertFalse(self.radio.dropped)
        self.tick(4000)
        self.tick(7000)
        self.assertEqual([7],self.radio.dropped)
        self.assertFalse(self.p.authenticated)
        self.p.irq(2,(7,0,b'two'))
        self.sim.connect(b'two',2)
        self.assertEqual('KNOWN_LINK',self.p.state)
        self.tick(26000)
        self.assertEqual([7],self.radio.dropped)
        self.radio.gap_pair.assert_not_called()
        self.assertTrue(self.p.authenticated)

    def test_natural_reconnect_before_release_cancels_stale_timer(self):
        self.sim.begin(2,'PAIR')
        self.sim.finish(b'two')
        self.p.irq(2,(7,0,b'two'))
        self.sim.connect(b'two',2)
        self.tick(17000)
        self.assertFalse(self.radio.dropped)
        self.assertEqual('KNOWN_LINK',self.p.state)

    def test_identity_lookup_only_can_prompt_existing_bond_security_once(self):
        p=self.p
        p.irq(1,(8,0,b'unknown'))
        self.tick(1000)
        self.radio.gap_pair.assert_not_called()
        p.irq(2,(8,0,b'unknown'))
        p.irq(1,(9,0,b'known'))
        p.irq(29,(1,0,b'fake-peer'))
        self.tick(900)
        self.tick(1000)
        self.radio.gap_pair.assert_called_once_with(9)
        self.assertFalse(p.authenticated)
        p.irq(28,(9,True,True,True,16))
        self.assertEqual('KNOWN_LINK',p.state)
        self.assertTrue(p.authenticated)

    def test_known_link_never_opens_compare_for_foreign_phone(self):
        self.p.irq(1,(7,0,b'other'))
        self.p.irq(31,(7,4,123456))
        self.tick(800)
        self.radio.gap_pair.assert_not_called()
        self.assertFalse(self.p.authenticated)
        self.assertEqual([7],self.radio.dropped)
        self.assertFalse(self.radio.approvals)

    def test_duplicate_secure_event_does_not_rotate_connection_id(self):
        self.sim.connect(b'fake-peer',1)
        links=self.p.secure_links
        self.p.irq(28,(9,True,True,True,16))
        self.assertEqual(links,self.p.secure_links)
        self.p.irq(28,(9,False,False,False,0))
        self.assertFalse(self.p.authenticated)


class CarConnections(unittest.TestCase):
    def setUp(self):
        fx=test_vehicle.VehicleTests()
        fx.setUp()
        self.fx=fx
        self.v=fx.vehicle
        self.radio=fx.radio

    def found(self):
        self.v.irq(5,(0,bytes(range(1,7)),0,-40,b''))
        self.v.tick()

    def test_only_second_search_after_no_packets_uses_passive_listening(self):
        self.v.connect()
        self.assertEqual(('gap_scan',(10000,30000,30000,True)),self.radio.calls[-1])
        self.v.irq(6,())
        self.v.tick()
        self.assertEqual('CAR_NOT_FOUND',self.v.state)
        self.v.connect(manual=True)
        self.assertEqual(('gap_scan',(10000,30000,30000,False)),self.radio.calls[-1])
        self.v.irq(5,(0,bytes(6),0,-40,b''))
        self.v.tick()
        self.assertEqual('SCANNING',self.v.state)
        self.found()
        self.assertEqual('CONNECTING',self.v.state)
        self.assertFalse(any(x=='gattc_write' for x,_ in self.radio.calls))

    def test_do_not_try_to_connect_to_nonconnectable_beacon(self):
        self.v.connect()
        for kind in (2,3):
            self.v.irq(5,(0,bytes(range(1,7)),kind,-40,b''))
            self.v.tick()
        self.assertEqual('SCANNING',self.v.state)
        self.found()
        self.assertEqual('CONNECTING',self.v.state)

    def test_connect_failure_is_not_misreported_as_missing_radio_or_authentication(self):
        self.v.connect()
        self.found()
        self.v.irq(8,(0,255,bytes(6)))
        self.v.tick()
        self.assertEqual('CONNECT_FAILED',self.v.state)
        self.assertFalse(any(x=='gattc_write' for x,_ in self.radio.calls))
        self.assertEqual(1,sum(x=='gap_connect' for x,_ in self.radio.calls))

    def test_uuid_filter_empty_list_rechecks_exact_service_once_on_same_link(self):
        v=self.v
        v.connect()
        self.found()
        v.irq(7,(7,0,bytes(range(1,7))));v.tick()
        stop=v.deadline
        v.irq(10,(7,0));v.tick()
        self.assertEqual(('gattc_discover_services',(7,)),self.radio.calls[-1])
        self.assertEqual(stop,v.deadline)
        v.irq(9,(7,1,9,'other'))
        v.irq(9,(8,10,40,v.service_uuid))
        v.irq(10,(7,0));v.tick()
        self.assertEqual('SERVICE_MISSING',v.state)
        self.assertEqual(2,sum(x=='gattc_discover_services' for x,_ in self.radio.calls))
        self.assertFalse(any(x=='gattc_write' for x,_ in self.radio.calls))

    def test_unfiltered_result_requires_correct_uuid_and_handle(self):
        v=self.v
        v.connect()
        self.found()
        v.irq(7,(7,0,bytes(range(1,7))));v.tick()
        v.irq(10,(7,0));v.tick()
        v.irq(9,(7,1,9,'other'))
        v.irq(9,(7,10,40,v.service_uuid))
        v.irq(10,(7,0));v.tick()
        self.assertEqual(('gattc_discover_characteristics',(7,10,40)),self.radio.calls[-1])
        self.assertFalse(any(x=='gattc_write' for x,_ in self.radio.calls))

    def test_stack_failure_does_not_interrupt_phone_monitor_or_trigger_control(self):
        self.radio.gap_scan=Mock(side_effect=[None,OSError(16)])
        self.v.connect()
        self.assertEqual('SCAN_FAILED',self.v.state)
        self.assertIsNone(self.v.deadline)
        self.assertIsNone(self.v.handle)
        self.assertFalse(any(x=='gattc_write' for x,_ in self.radio.calls))
