"""HOGP reconnect probe. Contains no vehicle key, vehicle client or control code.

Advertises a one-button gamepad. Its report stays neutral and is never notified.
KC3P status describes a link, never distance, parking state or permission to unlock.
"""
import bluetooth
import gc
import esp32
import struct
import time

REPORT_MAP = bytes.fromhex(
    '05010905a101850105091901290115002501750195018102750795018103c0')


class PresenceProbe:
    # Only changes while booting. USB diagnostics report this number, never a bond or exception string.
    stage = 1

    def __init__(self, migrate_legacy=False, book=None, defer_advertise=False):
        self.book = book
        self.ble = bluetooth.BLE()
        self.vault = esp32.NVS('c3presence')
        self.records = {}
        self.saved = self.dirty = self.dropping = False
        self.handle = self.pending = None
        self.next_adv = self.security_at = None
        self.token = ''
        self.state = 'IDLE'
        self.known_lookup = self.authenticated = False
        self.diag = self.secure_links = self.disconnects = 0
        self.deadline = self.save_at = self.connection_deadline = None
        self.started = time.ticks_ms()
        self.boot = 1
        try:
            self.boot = self.vault.get_i32('boot') + 1
        except OSError as ex:
            if ex.args[0] != -4354:
                raise
        self.load(migrate_legacy)
        if book:
            book.attach(self)
        # Release the temporary bond buffer before the controller and host request their own memory.
        gc.collect()
        boot = PresenceProbe
        boot.stage = 2
        self.vault.set_i32('boot', self.boot)
        boot.stage = 3
        self.vault.commit()
        boot.stage = 4
        self.ble.irq(self.irq)
        boot.stage = 5
        self.ble.active(True)
        boot.stage = 6
        self.ble.config(addr_mode=0, gap_name='Keyra Presence',
                        io=1, bond=True, mitm=True, le_secure=True)
        address = self.ble.config('mac')[1]
        self.label = 'Keyra-P-%02X%02X%02X' % tuple(address[-3:])
        self.ble.config(gap_name=self.label)
        boot.stage = 7
        u = bluetooth.UUID
        read, write = bluetooth.FLAG_READ, bluetooth.FLAG_WRITE_NO_RESPONSE
        # Documented GATT access flags are not exported as named constants on C3 v1.29.
        protected = read | 0x0200 | 0x0400  # encrypted and authenticated reads
        service = (u(0x1812), (
            (u(0x2A4A), read),
            (u(0x2A4B), read),
            (u(0x2A4C), write),
            (u(0x2A4D), protected | bluetooth.FLAG_NOTIFY, ((u(0x2908), read),)),
            (u(0x2A4E), read | write),
        ))
        info = (u(0x180A), ((u(0x2A24), read), (u(0x2A29), read)))
        ((hid_info, report_map, self.control, self.report, report_ref, protocol),
         (model, manufacturer)) = self.ble.gatts_register_services((service, info))
        for handle, value in ((hid_info, b'\x11\x01\x00\x02'), (report_map, REPORT_MAP),
                              (self.report, b'\x00'), (report_ref, b'\x01\x01'),
                              (protocol, b'\x01'), (model, b'Keyra Presence Probe'),
                              (manufacturer, b'Keyra')):
            self.ble.gatts_write(handle, value)
        name = self.label.encode()
        self.packet = (b'\x02\x01\x06\x03\x03\x12\x18\x03\x19\xc4\x03'
                       + bytes((len(name) + 1, 9)) + name)
        if self.saved:
            self.state = 'WAIT_PHONE'
            if not defer_advertise:
                self.advertise()

    def load(self, migrate_legacy=False):
        data = bytearray(8320 if self.book else 2048)
        migrated = False
        try:
            size = self.vault.get_blob('bond', data)
        except OSError as ex:
            if ex.args[0] != -4354:
                raise
            if not migrate_legacy:
                return
            try:
                size = esp32.NVS('c3sysbt').get_blob('bond1', data)
                migrated = True
            except OSError as old:
                if old.args[0] == -4354:
                    return
                raise
        if self.book and not migrated and data[:3] == b'HP2':
            self.book.decode(bytes(data[:size]))
            return
        if not 3 < size <= 2048 or data[:3] != (b'BT1' if migrated else b'HP1'):
            raise ValueError('BOND_FORMAT')
        offset = 3
        while offset < size:
            if offset + 5 > size:
                raise ValueError('BOND_FORMAT')
            kind, kl, vl = struct.unpack('<BHH', data[offset:offset+5])
            offset += 5
            if not kl or not vl or offset + kl + vl > size:
                raise ValueError('BOND_FORMAT')
            slot = (kind, bytes(data[offset:offset+kl]))
            if slot in self.records:
                raise ValueError('BOND_FORMAT')
            self.records[slot] = bytes(data[offset+kl:offset+kl+vl])
            offset += kl + vl
        self.saved = True
        if migrated:
            self.save()  # Read-back verified copy; the old record stays available for rollback.

    def save(self):
        if self.book and self.book.phase == 'PAIR':
            self.book.enroll(self.records)
            return
        data = bytearray(b'HP1')
        for (kind, key), value in self.records.items():
            data.extend(struct.pack('<BHH', kind, len(key), len(value)))
            data.extend(key)
            data.extend(value)
        if not 3 < len(data) <= 2048:
            raise ValueError('BOND_SIZE')
        self.vault.set_blob('bond', data)
        self.vault.commit()
        check = bytearray(len(data))
        if self.vault.get_blob('bond', check) != len(data) or check != data:
            raise ValueError('BOND_VERIFY')
        self.saved = True
        self.dirty = False

    def advertise(self):
        # Only the user-opened window uses fast advertising. Reconnect keeps
        # its existing interval and authenticated identity checks.
        if self.handle is not None or self.state not in ('OPEN','WAIT_PHONE'):return
        try:
            self.ble.gap_advertise(75000 if self.state=='OPEN' else 125000,adv_data=self.packet,connectable=True)
            self.next_adv=None
        except OSError:
            self.next_adv=time.ticks_add(time.ticks_ms(),1000)

    def drop(self):
        self.authenticated = self.known_lookup = False
        if self.handle is not None:
            self.dropping = True
            self.ble.gap_disconnect(self.handle)

    def fail(self, state):
        self.pending = self.next_adv = self.security_at = None
        self.deadline = self.save_at = None
        self.state = state
        try:
            self.ble.gap_advertise(None)
        except OSError:
            pass
        self.drop()
        if self.book and self.book.phase == "PAIR":
            self.book.end(state)
        elif self.saved and self.handle is None:
            self.state = 'WAIT_PHONE'
            self.next_adv = time.ticks_add(time.ticks_ms(), 1000)
        elif not self.saved:
            self.records.clear()
            self.dirty = False

    def irq(self, event, data):
        if self.dropping and event in (28, 29, 30, 31):
            return False if event == 30 else None
        if event == 29:
            kind, index, key = data
            if key is not None:
                result = self.records.get((kind, bytes(key)))
                if result is not None and self.saved and self.handle is not None:
                    if self.book:
                        self.book.lookup((kind, bytes(key)))
                    else:
                        self.known_lookup = True
                return result
            for (typ, _), value in self.records.items():
                if kind == typ:
                    if index == 0:
                        return value
                    index -= 1
            return None
        if event == 30:
            kind, key, value = data
            if self.saved or self.state not in ('OPEN', 'LINK', 'COMPARE', 'WAIT', 'SAVING'):
                return False
            slot = (kind, bytes(key))
            if value is None:
                self.records.pop(slot, None)
            else:
                self.records[slot] = bytes(value)
            self.dirty = True
            return True
        if event == 1:
            if self.handle is not None or not (self.saved or self.state == 'OPEN'):
                self.ble.gap_disconnect(data[0])
                return
            if self.book:
                self.book.peer = 0
            self.handle = data[0]
            self.next_adv=None
            if not self.saved:
                self.diag = 1
            self.security_at = time.ticks_add(time.ticks_ms(), 500)
            self.authenticated = self.known_lookup = False
            # First enrollment needs time for the user to compare both displays.
            # Its existing 110-second enrollment deadline remains authoritative.
            self.connection_deadline = (time.ticks_add(time.ticks_ms(), 15000)
                                        if self.saved else None)
            self.state = 'RECONNECT' if self.saved else 'LINK'
        elif event == 2 and self.handle is None and data[1] == 255:
            # NimBLE reports a failed initial connection as a disconnect without
            # a valid handle. It has already stopped the connectable advertisement.
            # The main loop checks the original window and state again before retry.
            if self.state in ('OPEN','WAIT_PHONE'):
                self.next_adv = time.ticks_add(time.ticks_ms(), 1000)
        elif event == 2 and data[0] == self.handle:
            was_saved = self.saved
            self.handle = None
            self.dropping = False
            self.authenticated = self.known_lookup = False
            self.connection_deadline = None
            self.pending = None
            self.security_at=None
            self.disconnects += 1
            if self.book and self.book.locked:
                self.state = 'STORAGE'
            elif was_saved:
                self.state = 'WAIT_PHONE'
                self.advertise()
            elif self.state != 'SAVING':
                self.fail('DROPPED')
        elif event == 31 and data[0] == self.handle:
            if self.saved:
                self.drop()
            elif data[1]==4 and self.state=='COMPARE' and data[2]==self.pending:
                return
            elif data[1] == 4 and self.state == 'LINK':
                self.security_at=None
                self.diag |= 2
                self.pending = data[2]
                self.state = 'COMPARE'
            else:
                self.fail('UNSUPPORTED')
        elif event == 28 and data[0] == self.handle:
            _, encrypted, authenticated, bonded, size = data
            secure = bool(encrypted and authenticated and bonded and size >= 16)
            if not self.saved and self.book and self.book.phase == 'PAIR':
                self.diag |= 8 | int(bool(encrypted))*16 | int(bool(authenticated))*32 | int(bool(bonded))*64 | int(size>=16)*128
            if not secure:
                self.fail('REJECTED')
            elif self.state in ('SAVING','NEW_LINK','KNOWN_LINK'):
                # A duplicate successful report is not another connection. It
                # cannot advance a new phone into the trusted reconnection state.
                return
            elif self.saved:
                # Fail closed for identification if the port does not expose a matching
                # stored-secret lookup for this connection. Test before using as identity.
                self.authenticated = self.known_lookup
                self.state = 'KNOWN_LINK' if self.known_lookup else 'ENCRYPTED'
                if self.known_lookup:
                    self.connection_deadline = None
                    self.secure_links += 1
            elif self.state == 'WAIT':
                self.state = 'SAVING'
                self.save_at = time.ticks_add(time.ticks_ms(), 1000)
            else:
                self.fail('REJECTED')

    def command(self, line):
        parts = line.strip().split()
        if parts == ['KC3P?']:
            return self.status()
        if len(parts) != 3 or parts[0] != 'KC3P':
            return None
        operation, token = parts[1:]
        if operation == 'OPEN' and self.book:
            return None
        if operation == 'OPEN' and not self.saved and self.handle is None:
            if len(token) != 12 or any(x not in '0123456789ABCDEF' for x in token):
                return None
            self.records.clear()
            self.dirty = False
            self.token = token
            self.deadline = time.ticks_add(time.ticks_ms(), 110000)
            self.state = 'OPEN'
            self.advertise()
        elif token != self.token:
            return None
        elif operation == 'COMPARE' and self.state == 'COMPARE' and self.pending is not None:
            return 'KC3P/C %s %06d' % (token, self.pending)
        elif operation == 'YES' and self.state == 'COMPARE' and self.pending is not None:
            self.diag |= 4
            self.state = 'WAIT'
            self.pending = None
            self.ble.gap_passkey(self.handle, 4, 1)
        elif operation == 'CANCEL' and not self.saved and self.state != 'SAVING':
            self.fail('CANCEL')
        return self.status()

    def tick(self):
        now = time.ticks_ms()
        if self.next_adv is not None and time.ticks_diff(now,self.next_adv)>=0:
            self.next_adv=None
            if self.saved or (self.deadline is not None and time.ticks_diff(now,self.deadline)<0):self.advertise()
        if self.security_at is not None and time.ticks_diff(now,self.security_at)>=0:
            self.security_at=None
            first = self.state=='LINK' and self.deadline is not None and time.ticks_diff(now,self.deadline)<0
            known = self.state=='RECONNECT' and self.known_lookup and self.saved
            if self.handle is not None and not self.dropping and (first or known):
                try:self.ble.gap_pair(self.handle)
                except (OSError,AttributeError):pass
        if self.state == 'SAVING' and time.ticks_diff(now, self.save_at) >= 0:
            if not self.records or not self.dirty or self.handle is None:
                self.fail('STORAGE')
            else:
                try:
                    self.save()
                except (ValueError, OSError, MemoryError):
                    self.fail('STORAGE')
                    return
                self.state = 'NEW_LINK'
                self.authenticated = True
                self.secure_links += 1
                self.deadline = self.save_at = None
                # Give the phone time to commit, then request exactly one fresh
                # connection for stored-identity verification. A natural disconnect
                # cancels this deadline, as does any reconnection on the same handle.
                self.connection_deadline = time.ticks_add(now, 3000) if self.book else None
        elif not self.saved and self.deadline is not None and time.ticks_diff(now, self.deadline) >= 0:
            self.fail('EXPIRED')
        elif self.connection_deadline is not None and time.ticks_diff(now, self.connection_deadline) >= 0:
            self.connection_deadline = None
            self.drop()

    def status(self):
        return 'KC3P/1 %s %s %d %d %d %d %d' % (
            self.label, self.state, int(self.saved), self.secure_links, self.disconnects,
            self.boot, max(0, time.ticks_diff(time.ticks_ms(), self.started)) // 1000)
