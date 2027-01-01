"""State-machine tests only; no Bluetooth adapter or device is accessed."""
import importlib.util
from pathlib import Path
import sys
import types
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]


class NVS:
    data = {}
    def __init__(self, name):
        self.name = name
    def get_i32(self, key):
        if key not in self.data:
            raise OSError(-4354)
        return self.data[key]
    def set_i32(self, key, value):
        self.data[key] = value
    def get_blob(self, key, output):
        if key not in self.data:
            raise OSError(-4354)
        value = self.data[key]
        output[:len(value)] = value
        return len(value)
    def set_blob(self, key, value):
        self.data[key] = bytes(value)
    def commit(self):
        pass


class Radio:
    def __init__(self):
        self.adverts = []
        self.dropped = []
        self.values = {}
        self.approvals = []
    def irq(self, callback):
        self.callback = callback
    def active(self, value):
        pass
    def config(self, *args, **kwargs):
        return (0, b'\x01\x02\x03\x04\x05\x06') if args else None
    def gatts_register_services(self, services):
        self.services = services
        output, handle = [], 1
        for _, characteristics in services:
            group = []
            for characteristic in characteristics:
                group.append(handle)
                handle += 1
                for descriptor in characteristic[2] if len(characteristic) > 2 else ():
                    group.append(handle)
                    handle += 1
            output.append(tuple(group))
        return tuple(output)
    def gatts_write(self, handle, value):
        self.values[handle] = value
    def gap_advertise(self, value, **kwargs):
        self.adverts.append(value)
    def gap_disconnect(self, handle):
        self.dropped.append(handle)
    def gap_passkey(self, *args):
        self.approvals.append(args)


class PresenceTests(unittest.TestCase):
    def setUp(self):
        NVS.data = {}
        self.clock = 0
        self.radio = Radio()
        bluetooth = types.SimpleNamespace(BLE=lambda: self.radio, UUID=lambda x: x,
            FLAG_READ=2, FLAG_WRITE_NO_RESPONSE=4, FLAG_NOTIFY=16)
        clock = types.SimpleNamespace(ticks_ms=lambda: self.clock,
                                     ticks_add=lambda a, b: a+b, ticks_diff=lambda a, b: a-b)
        with patch.dict(sys.modules, bluetooth=bluetooth, esp32=types.SimpleNamespace(NVS=NVS), time=clock):
            spec = importlib.util.spec_from_file_location('presence_test_module', ROOT / 'probe/presence.py')
            self.module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(self.module)
        self.probe = self.module.PresenceProbe()

    def enroll(self):
        p = self.probe
        p.command('KC3P OPEN 0123456789AB')
        p.irq(1, (7, 0, b'address'))
        p.irq(31, (7, 4, 123456))
        self.assertIsNone(p.command('KC3P YES AAAAAAAAAAAA'))
        self.assertEqual(p.state, 'COMPARE')
        p.command('KC3P YES 0123456789AB')
        self.assertTrue(p.irq(30, (1, b'fake-peer', b'fictional-test-secret')))
        p.irq(28, (7, True, True, True, 16))
        self.clock += 1001
        p.tick()

    def test_retry_failed_advertisement_and_initiate_once_after_idle_link(self):
        p=self.probe
        from unittest.mock import Mock
        radio=self.radio
        radio.gap_advertise=Mock(side_effect=[OSError(16),None])
        radio.gap_pair=Mock()
        p.command('KC3P OPEN 0123456789AB')
        self.clock+=1000;p.tick()
        self.assertEqual(radio.gap_advertise.call_count,2)
        self.assertEqual(radio.gap_advertise.call_args.args[0],75000)
        p.irq(1,(7,0,b'test'));self.clock+=499;p.tick();radio.gap_pair.assert_not_called()
        self.clock+=1;p.tick();self.clock+=5000;p.tick()
        radio.gap_pair.assert_called_once_with(7)
        self.assertEqual(p.state,'LINK')
        p.irq(31,(7,4,123456));p.irq(31,(7,4,123456))
        self.assertEqual(p.state,'COMPARE')
        self.assertFalse(p.authenticated)
        self.assertFalse(radio.approvals)

    def test_comparison_cancels_scheduled_pair_and_no_stale_broadcast(self):
        from unittest.mock import Mock
        p=self.probe
        self.radio.gap_pair=Mock()
        p.command('KC3P OPEN 0123456789AB')
        p.irq(1,(7,0,b'test'));p.irq(31,(7,4,123456))
        self.clock+=1000;p.tick()
        self.radio.gap_pair.assert_not_called()
        p.irq(31,(7,4,654321))
        self.assertFalse(p.authenticated)
        self.assertEqual(p.state,'UNSUPPORTED')
        self.assertFalse(self.radio.approvals)

    def test_neutral_hid_and_explicit_enrollment(self):
        self.assertFalse(self.radio.adverts)
        self.assertEqual(self.radio.services[0][0], 0x1812)
        self.assertTrue(self.module.REPORT_MAP.startswith(bytes.fromhex('05010905')))
        self.assertEqual(self.radio.values[self.probe.report], b'\x00')
        self.assertLessEqual(len(self.probe.packet), 31)
        self.assertFalse(hasattr(self.radio, 'gatts_notify'))
        self.probe.irq(1, (7, 0, b'unknown'))
        self.assertEqual(self.radio.dropped, [7])

    def test_opt_in_legacy_bond_migration_preserves_secret_and_old_record(self):
        import struct
        old = b'BT1' + struct.pack('<BHH', 1, 4, 16) + b'peer' + bytes(range(16))
        NVS.data['bond1'] = old
        ordinary = self.module.PresenceProbe()
        self.assertFalse(ordinary.saved)
        upgraded = self.module.PresenceProbe(migrate_legacy=True)
        self.assertTrue(upgraded.saved)
        self.assertEqual(upgraded.records, {(1,b'peer'):bytes(range(16))})
        self.assertEqual(NVS.data['bond1'], old)
        self.assertEqual(NVS.data['bond'], b'HP1' + old[3:])
        self.assertEqual(self.module.PresenceProbe(migrate_legacy=True).records, upgraded.records)

    def test_confirmed_bond_survives_and_unknown_phone_cannot_replace_it(self):
        self.enroll()
        p = self.probe
        self.assertEqual(p.state, 'NEW_LINK')
        self.assertTrue(p.saved)
        self.assertTrue(p.authenticated)
        self.assertFalse(p.irq(30, (1, b'attacker', b'other-secret')))
        loaded = self.module.PresenceProbe()
        self.assertEqual(loaded.records, p.records)
        self.assertEqual(loaded.boot, 2)
        self.assertNotIn('fictional-test-secret', p.status())
        self.assertNotIn('123456', p.status())

    def test_deferred_advertising_captures_immediate_reconnect(self):
        self.enroll()
        self.radio.adverts.clear()
        p = self.module.PresenceProbe(defer_advertise=True)
        self.assertTrue(p.saved)
        self.assertEqual(self.radio.adverts, [])
        events = []
        def listener(event, data):
            result = p.irq(event, data)
            events.append(event)
            return result
        def immediate(*args, **kwargs):
            self.radio.callback(1, (2, 0, b'address'))
            self.radio.callback(29, (1, 0, b'fake-peer'))
            self.radio.callback(28, (2, True, True, True, 16))
        self.radio.irq(listener)
        self.radio.gap_advertise = immediate
        p.advertise()
        self.assertEqual(events, [1, 29, 28])
        self.assertTrue(p.authenticated)
        self.assertEqual(p.state, 'KNOWN_LINK')
        self.assertEqual(p.secure_links, 1)

    def test_reconnect_requires_matching_saved_secret(self):
        self.enroll()
        p = self.probe
        p.irq(2, (7, 0, b'address'))
        self.assertFalse(p.authenticated)
        self.assertEqual(p.state, 'WAIT_PHONE')
        self.assertEqual(self.radio.adverts[-1], 125000)
        p.irq(1, (8, 0, b'address'))
        p.irq(28, (8, True, True, True, 16))
        self.assertFalse(p.authenticated)
        self.assertEqual(p.state, 'ENCRYPTED')
        p.irq(2, (8, 0, b'address'))
        p.irq(1, (9, 0, b'address'))
        self.assertIsNotNone(p.irq(29, (1, 0, b'fake-peer')))
        p.irq(28, (9, True, True, True, 16))
        self.assertTrue(p.authenticated)
        self.assertEqual(p.state, 'KNOWN_LINK')
        p.irq(2, (9, 0, b'address'))
        self.assertFalse(p.authenticated)

    def test_cancel_expiry_and_short_security_key(self):
        p = self.probe
        p.command('KC3P OPEN 0123456789AB')
        p.command('KC3P CANCEL 0123456789AB')
        self.assertEqual(p.state, 'CANCEL')
        p.command('KC3P OPEN 0123456789AB')
        self.clock += 110001
        p.tick()
        self.assertEqual(p.state, 'EXPIRED')
        p.command('KC3P OPEN 0123456789AB')
        p.irq(1, (7, 0, b'address'))
        p.irq(28, (7, True, True, True, 7))
        self.assertEqual(p.state, 'REJECTED')
        self.assertFalse(p.saved)
        self.assertFalse(p.authenticated)

    def test_human_confirmation_is_not_cut_short_by_reconnect_timeout(self):
        p = self.probe
        p.command('KC3P OPEN 0123456789AB')
        p.irq(1, (7, 0, b'address'))
        p.irq(31, (7, 4, 123456))
        self.clock += 16000
        p.tick()
        self.assertEqual(p.state, 'COMPARE')
        self.assertFalse(self.radio.dropped)
        self.clock = 110001
        p.tick()
        self.assertEqual(p.state, 'EXPIRED')


if __name__ == '__main__':
    unittest.main()
