"""Bounded USB-only provisioning. No credentials in replies; no implicit control."""
import hashlib
import struct
import json
import os
import time


class Provision:
    def __init__(self, board, read, write, available, applied):
        self.board, self.read, self.write = board, read, write
        self.available, self.applied = available, applied
        self.token = None
        self.until = None
        self.previous = None

    def active(self):
        if self.until is not None and time.ticks_diff(time.ticks_ms(), self.until) >= 0:
            self.clear()
        return self.token is not None

    def clear(self):
        self.token = self.until = self.previous = None

    def reply(self, state, token=''):
        value = self.read()
        return 'KKEY/1 ' + json.dumps(dict(board=self.board, state=state, session=token,
            has_key=value is not None, vin_tail=value['vin'][-6:] if value else ''))

    def usb(self, line):
        try:
            if line == 'KKEY?':
                return self.reply('OPEN' if self.active() else 'IDLE', self.token or '')
            parts = line.split(' ')
            if len(parts) == 3 and parts[:2] == ['KKEY', 'OPEN']:
                if parts[2] != self.board:
                    return 'KERR CHECK'
                if not self.available() or self.active():
                    return 'KERR BUSY'
                self.previous = self.read()
                self.token = os.urandom(12).hex().upper()
                self.until = time.ticks_add(time.ticks_ms(), 240000)
                return self.reply('OPEN', self.token)
            if len(parts) < 3 or not self.active() or parts[2] != self.token:
                return 'KERR CHECK'
            if len(parts) == 3 and parts[1] == 'CANCEL':
                self.clear()
                return self.reply('IDLE')
            if len(parts) != 4 or parts[1] != 'WRITE' or len(parts[3]) > 768:
                return 'KERR CHECK'
            if not self.available() or self.read() != self.previous:
                self.clear()
                return 'KERR BUSY'
            token = self.token
            self.clear()  # One attempt, even if the receipt is lost.
            value = json.loads(bytes.fromhex(parts[3]).decode())
            self.write(value)  # Existing NVS schema, commit and exact readback.
            self.applied(value)
            return self.reply('SAVED', token)
        except (ValueError, TypeError, OSError):
            self.clear()
            return 'KERR STORE'


class PhoneBook:
    """One NVS record. No BLE address, key or user label on the USB interface."""
    def __init__(self):
        self.rows = [None] * 4
        self.rev = 0
        self.slot = self.peer = 0
        self.sid = '-'
        self.phase = 'IDLE'
        self.locked = False

    def attach(self, p):
        self.p = p
        if p.saved and self.rev:
            raise ValueError('BOND_FORMAT')
        if p.saved:
            self.rev = 1
            self.rows[0] = (1, p.records)
        self.restore()

    def combine(self, rows):
        records = {}
        for row in rows:
            if row:
                for k, v in row[1].items():
                    if k in records or not k[1] or not v:
                        raise ValueError('BOND_CONFLICT')
                    records[k] = v
        return records

    def restore(self):
        p = self.p
        p.records = self.combine(self.rows) if not self.locked else {}
        p.saved, p.dirty = bool(p.records), False

    def decode(self, blob):
        # The explicit empty HP2 record keeps a deleted legacy BT1 from reappearing.
        if len(blob) < 39 or hashlib.sha256(blob[:-32]).digest() != blob[-32:]:
            raise ValueError('BOND_FORMAT')
        self.rev = struct.unpack('<I', blob[3:7])[0]
        if self.rev < 2:
            raise ValueError('BOND_FORMAT')
        pos, end = 7, len(blob)-32
        while pos < end:
            slot, uid, size = struct.unpack('<BIH', blob[pos:pos+7])
            pos += 7
            if (not 1 <= slot <= 4 or self.rows[slot-1] or not 0 < uid <= self.rev
                    or any(row and row[0] == uid for row in self.rows)
                    or not 7 <= size <= 2045 or pos+size > end):
                raise ValueError('BOND_FORMAT')
            limit, records = pos+size, {}
            while pos < limit:
                kind, kl, vl = struct.unpack('<BHH', blob[pos:pos+5])
                pos += 5
                key = (kind, blob[pos:pos+kl])
                if not kl or not vl or pos+kl+vl > limit or key in records:
                    raise ValueError('BOND_FORMAT')
                records[key] = blob[pos+kl:pos+kl+vl]
                pos += kl+vl
            self.rows[slot-1] = (uid, records)

    def commit(self, records):
        p = self.p
        rev = max(2, self.rev+1)
        if rev > 0xffffffff:
            raise ValueError('BOND_SIZE')
        rows = self.rows[:]
        rows[self.slot-1] = (rev, records) if records else None
        combined = self.combine(rows)
        blob = bytearray(b'HP2')
        blob.extend(struct.pack('<I', rev))
        for index, row in enumerate(rows):
            if row:
                body = bytearray()
                for (kind, key), value in row[1].items():
                    body.extend(struct.pack('<BHH', kind, len(key), len(value)))
                    body.extend(key)
                    body.extend(value)
                if not 7 <= len(body) <= 2045:
                    raise ValueError('BOND_SIZE')
                blob.extend(struct.pack('<BIH', index+1, row[0], len(body)))
                blob.extend(body)
        blob.extend(hashlib.sha256(blob).digest())
        check = bytearray(len(blob))
        self.locked = True
        p.vault.set_blob('bond', blob)
        p.vault.commit()
        if p.vault.get_blob('bond', check) != len(blob) or check != blob:
            raise ValueError('BOND_VERIFY')
        self.rows, self.rev = rows, rev
        p.records, p.saved, p.dirty = combined, bool(combined), False
        self.locked = False

    def lookup(self, key):
        for i, row in enumerate(self.rows):
            if row and key in row[1]:
                self.peer = i+1 if self.peer in (0, i+1) else -1
                self.p.known_lookup = self.peer > 0
                if self.peer < 0:
                    self.p.drop()
                break

    def active(self):
        return self.phase in ('PRESS', 'ARMED', 'PAIR')

    def info(self):
        p = self.p
        ids = ['%08X' % self.rev] + ['%08X' % (row[0] if row else 0) for row in self.rows]
        current = self.peer if p.authenticated and p.handle is not None and self.peer > 0 else 0
        return ' '.join(('.'.join(ids), str(current), self.phase, self.sid, str(self.slot)))

    def end(self, phase):
        p = self.p
        if self.locked:
            self.phase = 'UNCERTAIN'
            p.records, p.saved = {}, False
            p.ble.gap_advertise(None)
            p.drop()
            return
        if self.phase == 'PAIR':
            self.restore()
            if p.saved:
                p.state = 'WAIT_PHONE'
                if p.handle is None:
                    p.advertise()
        self.phase = phase

    def enroll(self, records):
        if self.op != 'ADD' or self.rows[self.slot-1] or not records:
            raise ValueError('BOND_SLOT')
        self.commit(records)
        self.peer = self.slot
        self.phase = 'ADDED'

    def tick(self, pin):
        if self.phase not in ('PRESS', 'ARMED'):
            return
        now = time.ticks_ms()
        if time.ticks_diff(now, self.until) >= 0:
            self.end('EXPIRED')
        elif self.phase == 'PRESS':
            if pin.value():
                if self.down is not None and 45 <= time.ticks_diff(now, self.down) < 1800:
                    self.phase = 'ARMED'
                    self.until = time.ticks_add(now, 5000)
                self.released, self.down = True, None
            elif self.released and self.down is None:
                self.down = now

    def usb(self, line, tuner, available):
        f = line.split(' ')
        if (self.locked or len(f) != 6 or f[2] != tuner.profile.tag or f[3] != '%08X' % self.rev
                or f[4] not in ('1','2','3','4') or len(f[5]) != 12
                or any(c not in '0123456789ABCDEF' for c in f[5])):
            return 'KERR CHECK'
        p, op, slot, sid = self.p, f[1], int(f[4]), f[5]
        self.tick(tuner.pin)
        if op in ('ADD', 'REMOVE', 'PAIR'):
            if self.active() or not available or (op != 'REMOVE' and p.handle is not None):
                return 'KERR BUSY'
            if bool(self.rows[slot-1]) != (op == 'REMOVE') or sid == self.sid:
                return 'KERR CHECK'
            self.sid, self.slot, self.op = sid, slot, op
            # Explicit USB enrollment on the head unit. Removal still needs the pin.
            if op == 'PAIR':
                self.op = 'ADD'
                tuner.held = None
                return self.open_phone(p, sid)
            self.phase = 'PRESS'
            self.down, self.released = None, False
            self.until = time.ticks_add(time.ticks_ms(), 30000)
            tuner.held = None
            return
        if self.slot != slot or self.sid != sid or not self.active():
            return 'KERR CHECK'
        if op == 'CANCEL':
            if self.phase != 'PAIR':
                self.end('CANCEL')
            elif p.state not in ('WAIT','SAVING'):
                p.fail('CANCEL')
            return
        if op != 'APPLY' or self.phase != 'ARMED':
            return 'KERR CHECK'
        if self.op == 'REMOVE':
            try:
                self.commit(None)
            except (OSError, ValueError, MemoryError):
                self.end('STORAGE')
                return
            self.phase = 'REMOVED'
            if p.handle is not None and (self.peer == slot or not p.authenticated):
                p.drop()
            if not p.saved:
                p.ble.gap_advertise(None)
                p.state = 'IDLE'
            return
        return self.open_phone(p, sid)

    def open_phone(self, p, sid):
        if p.handle is not None:
            self.end('CANCEL')
            return 'KERR BUSY'
        p.ble.gap_advertise(None)
        if p.handle is not None:
            self.end('CANCEL')
            return 'KERR BUSY'
        self.phase = 'PAIR'
        p.records, p.saved, p.dirty = {}, False, False
        p.diag = 0
        p.token, p.state = sid, 'OPEN'
        p.deadline = time.ticks_add(time.ticks_ms(), 110000)
        p.advertise()
