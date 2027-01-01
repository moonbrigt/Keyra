"""Actual bond storage and pairing state machine, synthetic peers only."""
import importlib.util
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import test_presence as fixture

spec = importlib.util.spec_from_file_location('book', fixture.ROOT / 'board/provision.py')
prov = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prov)


class PhoneTests(unittest.TestCase):
    def setUp(self):
        self.ctx = fixture.PresenceTests()
        self.ctx.setUp()
        prov.time = self.ctx.module.time
        self.ctx.enroll()
        self.t = SimpleNamespace(profile=SimpleNamespace(tag='A5C8E7F6'),
                                 pin=SimpleNamespace(value=lambda: self.pin))
        self.pin = self.num = 1
        self.restart()

    def restart(self):
        self.b = prov.PhoneBook()
        self.p = self.ctx.module.PresenceProbe(migrate_legacy=True, book=self.b)

    def begin(self, slot, op='ADD'):
        self.num += 1
        self.args = ' A5C8E7F6 %08X %d %012X' % (self.b.rev, slot, self.num)
        self.assertIsNone(self.b.usb('KPH '+op+self.args, self.t, True))

    def button(self, duration=120):
        for self.pin, delay in ((1,0),(0,30),(1,duration)):
            self.ctx.clock += delay
            self.b.tick(self.t.pin)

    def apply(self):
        self.button()
        self.assertIsNone(self.b.usb('KPH APPLY'+self.args,self.t,False))

    def finish(self, key):
        p = self.p
        p.irq(1,(7,0,key))
        p.irq(31,(7,4,1234))
        p.command('KC3P YES '+self.b.sid)
        self.assertTrue(p.irq(30,(1,key,b'test-value')))
        p.irq(28,(7,True,True,True,16))
        self.ctx.clock += 1001
        p.tick()

    def add(self, slot, key):
        self.begin(slot)
        self.apply()
        self.finish(key)
        self.assertEqual(self.b.phase,'ADDED')
        self.restart()

    def connect(self, key, slot):
        self.p.irq(1,(9,0,key))
        self.p.irq(29,(1,0,key))
        self.p.irq(28,(9,True,True,True,16))
        self.assertEqual(self.p.authenticated,bool(slot))
        self.assertEqual(self.b.peer,slot)

    def test_usb_pair_without_pin_keeps_confirmation_and_original(self):
        self.begin(2,'PAIR')
        self.assertEqual(self.b.phase,'PAIR')
        self.assertEqual(self.p.state,'OPEN')
        self.assertIsNotNone(self.b.usb('KPH APPLY'+self.args,self.t,False))
        self.finish(b'two')
        self.assertEqual(self.b.phase,'ADDED')
        self.restart()
        self.assertEqual(sum(bool(row) for row in self.b.rows),2)
        self.begin(2,'REMOVE')
        self.assertEqual(self.b.phase,'PRESS')
        self.assertIsNotNone(self.b.usb('KPH APPLY'+self.args,self.t,False))
        self.assertIsNotNone(self.b.rows[1])

    def test_direct_cannot_replace_or_skip_phone_comparison(self):
        self.assertIsNotNone(self.b.usb('KPH PAIR A5C8E7F6 00000001 1 ABCDEF012345',self.t,True))
        self.begin(2,'PAIR')
        self.assertIsNone(self.b.usb('KPH CANCEL'+self.args,self.t,False))
        self.restart()
        self.assertEqual(sum(bool(row) for row in self.b.rows),1)

    def test_pairing_stage_before_comparison_survives_disconnect(self):
        self.begin(2)
        self.apply()
        self.p.irq(1,(7,0,b'two'))
        self.p.irq(28,(7,False,False,False,0))
        self.p.irq(2,(7,0,b'two'))
        self.assertEqual(self.p.diag,9)
        self.assertEqual(self.b.phase,'REJECTED')
        self.begin(2)
        self.apply()
        self.assertEqual(self.p.diag,0)

    def test_pairing_stage_after_comparison_without_user_confirmation(self):
        self.begin(2)
        self.apply()
        self.p.irq(1,(7,0,b'two'))
        self.p.irq(31,(7,4,321456))
        self.p.irq(28,(7,False,False,False,0))
        self.assertEqual(self.p.diag,11)
        self.assertEqual(self.b.phase,'REJECTED')
        self.assertIsNone(self.p.pending)
        self.assertNotIn('321456',self.b.info())

    def test_pairing_stage_completed_and_not_overwritten_by_reconnection(self):
        self.begin(2)
        self.apply()
        self.finish(b'two')
        self.assertEqual(self.p.diag,255)
        self.p.irq(2,(7,0,b'two'))
        self.connect(b'two',2)
        self.assertEqual(self.p.diag,255)
        self.restart()
        self.assertEqual(self.p.diag,0)

    def test_preserves_other_phones_on_removal_and_slot_reuse(self):
        vault = fixture.NVS.data
        original = vault['bond']
        self.assertTrue(original.startswith(b'HP1'))
        vault['key1'], vault['range'] = b'unchanged', 123
        self.add(2,b'two')
        self.add(3,b'three')
        self.add(4,b'four')
        before = self.b.rows[:]
        self.assertTrue(self.b.usb('KPH ADD A5C8E7F6 %08X 4 ABCDEF012345'%self.b.rev,self.t,True))
        self.connect(b'three',3)
        self.begin(2,'REMOVE')
        self.apply()
        self.assertTrue(self.p.authenticated)
        self.assertFalse(self.ctx.radio.dropped)
        self.assertEqual(self.b.phase,'REMOVED')
        self.restart()
        self.connect(b'two',0)
        self.restart()
        self.add(2,b'new')
        self.assertNotEqual(self.b.rows[1][0],before[1][0])
        for slot,key in ((1,b'fake-peer'),(3,b'three'),(4,b'four')):
            self.assertEqual(self.b.rows[slot-1],before[slot-1])
            self.restart()
            self.connect(key,slot)
        self.assertEqual((vault['key1'],vault['range']),(b'unchanged',123))
        self.assertNotIn('fake-peer',self.b.info())

    def test_removed_owner_late_encryption_cannot_restore_access(self):
        self.add(2,b'two')
        self.connect(b'two',2)
        self.begin(2,'REMOVE')
        self.apply()
        self.assertFalse(self.p.authenticated)
        self.p.irq(29,(1,0,b'fake-peer'))
        self.p.irq(28,(9,True,True,True,16))
        self.assertFalse(self.p.authenticated)
        self.p.irq(2,(9,0,b'two'))
        self.connect(b'fake-peer',1)

    def test_remove_last_never_revives_legacy(self):
        fixture.NVS.data['bond1'] = b'BT1'+fixture.NVS.data['bond'][3:]
        self.connect(b'fake-peer',1)
        self.begin(1,'REMOVE')
        self.apply()
        self.assertFalse(self.p.authenticated)
        self.assertEqual(self.ctx.radio.dropped,[9])
        self.restart()
        self.assertFalse(self.p.saved)
        self.assertFalse(self.p.records)
        self.add(1,b'other')
        self.connect(b'fake-peer',0)

    def test_cancel_timeout_duplicate_preserve_original(self):
        original = fixture.NVS.data['bond']
        for how in ('cancel','expire','duplicate'):
            self.begin(2)
            self.apply()
            if how == 'cancel':
                self.b.usb('KPH CANCEL'+self.args,self.t,False)
            elif how == 'expire':
                self.ctx.clock += 110001
                self.p.tick()
            else:
                self.finish(b'fake-peer')
                self.assertEqual(self.b.phase,'STORAGE')
            self.assertEqual(fixture.NVS.data['bond'],original)
            self.assertTrue(self.p.saved)
            self.restart()
        self.connect(b'fake-peer',1)

    def test_no_unconfirmed_or_stale_removal(self):
        original = fixture.NVS.data['bond']
        self.assertIsNone(self.p.command('KC3P OPEN 000000000001'))
        self.begin(1,'REMOVE')
        self.button(5)
        self.assertEqual(self.b.phase,'PRESS')
        self.assertTrue(self.b.usb('KPH APPLY'+self.args,self.t,False))
        self.button()
        for altered in (self.args[:-1]+'F', self.args.replace(' 1 ',' 2 '),self.args.replace('A5','A6')):
            self.assertTrue(self.b.usb('KPH APPLY'+altered,self.t,False))
        self.ctx.clock += 5001
        self.assertTrue(self.b.usb('KPH APPLY'+self.args,self.t,False))
        self.assertEqual(fixture.NVS.data['bond'],original)

    def test_storage_uncertain_suspends_authorization(self):
        self.begin(1,'REMOVE')
        with patch.object(self.p.vault,'set_blob',side_effect=OSError()):
            self.apply()
        self.assertFalse(self.p.saved)
        self.assertTrue(self.b.locked)
        self.restart()
        self.connect(b'fake-peer',1)

    def test_corruption_rejected_no_partial_load(self):
        self.add(2,b'two')
        data = fixture.NVS.data['bond']
        for damaged in (data[:-1], data[:-3]+b'XYZ', b'HP2'):
            fixture.NVS.data['bond'] = damaged
            with self.assertRaises(ValueError):
                self.restart()

    def test_reconnect_not_based_on_index_or_mixed_lookups(self):
        self.add(2,b'two')
        self.p.irq(1,(8,0,b'phone'))
        self.assertIsNotNone(self.p.irq(29,(1,1,None)))
        self.assertFalse(self.p.known_lookup)
        for peer in (b'fake-peer',b'two'):
            self.p.irq(29,(1,0,peer))
        self.p.irq(28,(8,True,True,True,16))
        self.assertFalse(self.p.authenticated)
