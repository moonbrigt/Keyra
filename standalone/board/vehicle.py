"""Single-car BLE client. Authenticated controls and passive notification observation."""
import bluetooth
import os
import time
from dk_codec import app_random_frame, auth_frame, control_frame, FrameReader, vehicle_random, auth_result, control_result


class Vehicle:
    def __init__(self, ble, material):
        self.ble = ble
        self.material = material
        self.on_condition = None
        self.notice = None
        # Opt-in readback for the diagnostic build. Store counts and event ages,
        # never a vehicle payload. No BLE requests or changes to action state.
        self.pn=self.pf=self.pd=self.pe=self.ps=0
        self.pl=2
        self.pt=None
        self.pq=[]
        self.state = 'IDLE' if material else 'NO_KEY'
        self.result = 'NONE'
        self.handle = None
        self.service = None
        self.tx = self.rx = self.cccd = None
        self.properties = 0
        self.rx_properties = 0
        self.definitions = []
        self.tx_mode = 0
        self.reader = FrameReader()
        self.queue = []
        self.deadline = None
        self.schedule = None
        self.stages = None
        self.button = False
        self.counter = 0
        self.command = None
        self.app_random = self.car_random = None
        self.uuid = bluetooth.UUID
        self.service_uuid = self.uuid('42594420-4155-544F-E0A9-E50E24DCCA9E')
        self.tx_uuid = self.uuid('42590002-4155-544F-E0A9-E50E24DCCA9E')
        self.rx_uuid = self.uuid('42590003-4155-544F-E0A9-E50E24DCCA9E')

    def mark(self, index):
        if self.stages is not None and len(self.stages)==index:
            now = time.ticks_ms()
            value = time.ticks_diff(now,self.marked)
            if value<0 or value>65535:
                self.stages = None
                return
            self.stages.append(value)
            self.marked = now

    def timings(self):
        return ''.join('%04X' % d for d in self.stages) if self.stages else '-'

    def arm(self, state, ms=10000):
        self.state = state
        self.deadline = time.ticks_add(time.ticks_ms(), ms)

    def disconnect(self):
        self.ble.gap_scan(None)
        if self.handle is not None:
            self.ble.gap_disconnect(self.handle)
        self.handle = None
        self.state = 'IDLE' if self.material else 'NO_KEY'
        self.deadline = self.schedule = None
        self.button = False
        self.counter = 0
        self.app_random = self.car_random = None
        self.queue = []
        self.reader = FrameReader()

    def fail(self, reason):
        self.disconnect()
        self.state = reason

    def connect(self, button=False, manual=False):
        self.stages = None
        if not self.material:
            return
        passive = manual and not button and self.state == 'CAR_NOT_FOUND'
        self.disconnect()
        self.result = 'NONE'
        self.service = self.tx = self.rx = self.cccd = None
        self.definitions = []
        self.rx_properties = 0
        self.button = button
        if button:
            self.stages = []
            self.marked = time.ticks_ms()
        self.arm('SCANNING', 12000)
        try:
            self.ble.gap_scan(10000, 30000, 30000, not passive)
        except OSError:
            # A controller that cannot start a scan must not tear down phone BLE.
            self.state, self.deadline = 'SCAN_FAILED', None

    def irq(self, event, data):
        # Copy only owned link data; do all GATT operations outside the IRQ callback.
        if event == 5 and self.state == 'SCANNING':
            addr_type, addr, adv_type, rssi, advert = data
            if adv_type in (0,1,4) and bytes(addr) == bytes.fromhex(self.material['mac'].replace(':', '')):
                self.state = 'FOUND'
                self.queue.append(('found', addr_type, bytes(addr)))
        elif event == 6 and self.state == 'SCANNING':
            self.queue.append(('error', 'CAR_NOT_FOUND'))
        elif event == 7:
            handle, addr_type, addr = data
            if self.state == 'CONNECTING' and bytes(addr) == bytes.fromhex(self.material['mac'].replace(':', '')):
                self.handle = handle
                self.queue.append(('connected',))
            else:
                self.ble.gap_disconnect(handle)
        elif event == 8 and self.handle is None and self.state == 'CONNECTING' and data[1]==255:
            self.queue.append(('error', 'CONNECT_FAILED'))
        elif event == 8 and data[0] == self.handle:
            self.handle = None
            self.queue.append(('error', 'DISCONNECTED'))
        elif event == 9 and data[0] == self.handle and data[3] == self.service_uuid:
            self.service = (data[1], data[2])
        elif event == 10 and data[0] == self.handle:
            self.queue.append(('service_done', data[1]))
        elif event == 11 and data[0] == self.handle:
            _, definition, value, properties, uuid = data
            self.definitions.append(definition)
            if uuid == self.tx_uuid:
                self.tx, self.properties = value, properties
            elif uuid == self.rx_uuid:
                self.rx = value
                self.rx_properties = properties
        elif event == 12 and data[0] == self.handle:
            self.queue.append(('char_done', data[1]))
        elif event == 13 and data[0] == self.handle and self.state == 'NOTIFICATIONS':
            if self.cccd is None and self.rx < data[1] <= self.rx_end and data[2] == self.uuid(0x2902):
                self.cccd = data[1]
        elif event == 14 and data[0] == self.handle and self.state == 'NOTIFICATIONS':
            self.queue.append(('desc_done', data[1]))
        elif event == 17 and data[0] == self.handle:
            self.queue.append(('write_done', data[1], data[2]))
        elif event == 18 and data[0] == self.handle and data[1] == self.rx:
            self.queue.append(('notify', bytes(data[2]),time.ticks_ms()))
        if len(self.queue) > 48:
            self.queue = [('error', 'OVERFLOW')]

    def send(self, frame):
        if self.handle is None or self.tx is None:
            raise ValueError('NO_LINK')
        self.ble.gattc_write(self.handle, self.tx, frame, self.tx_mode)

    def act(self, command):
        if self.state != 'READY' or command not in (5, 7, 9, 12):
            return False
        if self.counter >= 65535:
            self.fail('SESSION_EXHAUSTED')
            return False
        self.counter += 1
        self.command = command
        self.result = 'WAITING'
        self.arm('CONTROL', 6000)
        self.send(control_frame(bytes.fromhex(self.material['dk']), self.car_random,
                                self.app_random, command, self.counter))
        return True

    def observe(self,code,at,fields=None):
        if self.notice and self.handle is not None and self.state in ('READY','CONTROL'):
            try:self.notice(code,at,fields)
            except (ValueError,OSError,MemoryError):self.notice=None

    def tap23(self,p,at):
        self.pn=(self.pn+1)&65535
        if p[0]==61:self.pd=(self.pd+1)&65535
        if p[0]!=35:return
        self.pf=(self.pf+1)&65535
        x=p[7]
        x=x if x<2 else 2
        if x!=2:self.pt=at
        if x==1 and self.pl!=1:
            # A high on the first frame is unconfirmed. Separate in-command samples.
            k=3 if self.state=='CONTROL' else (1 if self.pl==0 else 2)
            self.pe=(self.pe+1)&65535
            self.pq=self.pq[-3:]+[(self.ps&255,k,at)]
        self.pl=2 if x==0 and self.state=='CONTROL' else x

    def trace23(self):
        now=time.ticks_ms()
        def age(t):
            n=time.ticks_diff(now,t) if t is not None else -1
            return n if 0<=n<65535 else 65535
        head=' P%04X%04X%04X%04X%04X%04X%X'%(self.ps,self.pn,self.pd,self.pf,self.pe,age(self.pt),self.pl)
        return head+''.join('%02X%X%04X'%(s,k,age(t)) for s,k,t in self.pq)

    def payload(self, payload, at=None):
        if len(payload)==16:
            if self.handle is not None and self.state in ('READY','CONTROL'):
                try:self.tap23(payload,at)
                except (ValueError,TypeError,MemoryError):self.pl=2
            # For authenticated 0x3D only, exclude type and trailing frame checksum.
            self.observe('EX' if payload[:3]==b'\x24\xe5\xfb' else '%02X'%payload[0],at,
                         payload[1:15] if payload[0]==61 else None)
        if self.state == 'RANDOM' and payload[:2] == b'\x2a\xd6':
            self.car_random = vehicle_random(payload)
            self.mark(4)
            self.arm('AUTHENTICATING')
            self.schedule = (time.ticks_add(time.ticks_ms(), 180), 'auth')
        elif self.state == 'AUTHENTICATING' and payload[:2] == b'\x2b\xd8':
            self.mark(6)
            if auth_result(payload):
                self.ps=(self.ps+1)&65535
                self.pl=2
                self.pt=None
                self.state = 'READY'
                self.deadline = None
            else:
                self.fail('AUTH_REJECTED')
        elif self.state == 'READY' and self.on_condition and payload[:1]==b'\x3d':
            self.on_condition(payload)
        elif self.state == 'CONTROL' and payload[:2] == b'\x24\xe5' and payload[2] == self.command:
            self.result = {5:'UNLOCKED',7:'LOCKED',9:'POWER_ACK',12:'WINDOW_ACK'}[self.command] if control_result(payload, self.command) else 'REJECTED'
            self.state = 'READY'
            self.deadline = None

    def tick(self):
        try:
            while self.queue:
                item = self.queue.pop(0)
                kind = item[0]
                if kind == 'found':
                    self.mark(0)
                    self.ble.gap_scan(None)
                    self.arm('CONNECTING')
                    if self.button:
                        # Physical presses only. MicroPython takes intervals in microseconds.
                        self.ble.gap_connect(item[1], item[2], 8000, 15000, 20000)
                    else:
                        self.ble.gap_connect(item[1], item[2], 8000)
                elif kind == 'connected':
                    self.mark(1)
                    self.arm('SERVICES')
                    self.filtered = True
                    self.ble.gattc_discover_services(self.handle, self.service_uuid)
                elif kind == 'service_done' and self.state == 'SERVICES':
                    if not item[1] and self.service is None and self.filtered and self.handle is not None:
                        # Empty filtered discovery on some GATT stacks. Keep the same
                        # connection, exact service UUID and original discovery deadline.
                        self.filtered = False
                        self.ble.gattc_discover_services(self.handle)
                    elif item[1] or self.service is None:
                        self.fail('SERVICE_MISSING')
                    else:
                        self.arm('CHARACTERISTICS')
                        self.ble.gattc_discover_characteristics(self.handle, *self.service)
                elif kind == 'char_done':
                    if item[1] or self.tx is None or self.rx is None or not self.properties & 12 or not self.rx_properties & 16:
                        self.fail('CHARACTERISTIC_MISSING')
                    else:
                        self.tx_mode = 1 if self.properties & 8 else 0
                        boundaries = [x - 1 for x in self.definitions if x > self.rx]
                        self.rx_end = min(boundaries + [self.service[1]])
                        if self.rx_end <= self.rx:
                            self.fail('NOTIFICATION_MISSING')
                            continue
                        self.arm('NOTIFICATIONS')
                        # ESP32-C3 NimBLE begins discovery at start_handle + 1.
                        self.ble.gattc_discover_descriptors(self.handle, self.rx, self.rx_end)
                elif kind == 'desc_done':
                    if item[1] or self.cccd is None:
                        self.fail('NOTIFICATION_MISSING')
                    else:
                        self.arm('SUBSCRIBING')
                        self.ble.gattc_write(self.handle, self.cccd, b'\x01\x00', 1)
                elif kind == 'write_done':
                    if item[2]:
                        self.fail('WRITE_FAILED')
                    elif item[1] == self.cccd and self.state == 'SUBSCRIBING':
                        self.mark(2)
                        self.send(b'\x5a\xa5\xd5\x00\x00\xf5\xfa')
                        self.arm('WAKING')
                        self.schedule = (time.ticks_add(time.ticks_ms(), 300), 'random')
                elif kind == 'notify':
                    frames=self.reader.feed(item[1])
                    if not frames:self.observe('--',item[2])
                    for payload in frames:self.payload(payload,item[2])
                elif kind == 'error':
                    self.fail(item[1])
            now = time.ticks_ms()
            if self.schedule is not None and time.ticks_diff(now, self.schedule[0]) >= 0:
                operation = self.schedule[1]
                self.schedule = None
                if operation == 'random':
                    self.mark(3)
                    self.app_random = os.urandom(8)
                    self.arm('RANDOM')
                    self.send(app_random_frame(self.app_random, self.material['key_no']))
                elif operation == 'auth':
                    self.mark(5)
                    self.send(auth_frame(bytes.fromhex(self.material['dk']), self.car_random, self.app_random))
            if self.deadline is not None and time.ticks_diff(now, self.deadline) >= 0:
                if self.state == 'CONTROL':
                    self.result = 'UNCONFIRMED'
                self.fail('TIMEOUT')
        except (ValueError, OSError):
            self.fail('PROTOCOL_ERROR')


class Broadcast:
    """Short observation of our provisioned vehicle only. No control path."""
    def __init__(self,r):
        self.r=r
        self.v=r.vehicle
        self.on=False
        self.rows=[]

    def begin(self,now,who):
        r=self.r
        self.start=self.poll=now
        self.wall=r.wall
        self.owner=who
        self.rev=r.link.tuner.profile.rev
        self.key=self.v.material
        self.done=False
        self.tot=[0,0]
        self.n=0
        self.prev={}
        self.times=[]
        self.changes=[]
        self.bins=bytearray(40)
        self.error=False
        self.addr=None
        self.on=True
        try:
            self.addr=bytes.fromhex(self.key['mac'].replace(':',''))
            if len(self.addr)!=6:raise ValueError()
            self.v.ble.gap_scan(20000,30000,30000,True)
        except (KeyError,ValueError,OSError,MemoryError):
            self.done=True
            self.stop(now,8192)

    def irq(self,event,data):
        if not self.on or self.done or self.error:return
        if event==6:
            self.done=True
            return
        if event!=5 or data[2] not in (0,1,2,3,4):return
        try:
            if bytes(data[1])!=self.addr:return
            t=time.ticks_diff(time.ticks_ms(),self.start)
            if not 0<=t<20000:return
            kind=data[2]
            i=int(kind==4)
            raw=bytes(data[4])
            size=len(raw)
            if size>31:raise ValueError()
            n=sum(self.tot)
            mark='%X%04X'%(kind,t)
            if n<600:
                if n%60==0:self.times.append('')
                self.times[-1]+=mark
            self.tot[i]=min(65535,self.tot[i]+1)
            j=2*(t//1000)+i
            self.bins[j]=min(255,self.bins[j]+1)
            prev=self.prev.get(kind)
            if prev==raw:return
            self.prev[kind]=raw
            if self.n<60:
                # Only positions, never the changed values. Length changes count too.
                mask=0
                if prev is not None:
                    for j in range(max(size,len(prev))):
                        if j>=size or j>=len(prev) or raw[j]!=prev[j]:mask|=1<<j
                if self.n%20==0:self.changes.append('')
                self.changes[-1]+=mark+'%02X%08X'%(size,mask)
            self.n=min(65535,self.n+1)
        except (ValueError,MemoryError,IndexError,TypeError):
            self.error=True

    def stop(self,now,why):
        if not self.on:return
        self.on=False
        # An IRQ can arrive after the caller captured its tick, before we stop.
        now=time.ticks_ms()
        if self.error:
            # A partial record cannot be decoded. Mark this window as failed
            # without leaving a malformed page that blocks subsequent imports.
            self.tot=[0,0]
            self.n=0
            self.times=self.changes=[]
            self.bins=bytearray(40)
            why=8192
        if not self.done:
            try:self.v.ble.gap_scan(None)
            except (OSError,ValueError):why=8192
        self.prev=self.key=self.addr=None
        self.r.block=why
        head='%04X%04X%04X%04X%04X'%(max(0,min(20000,time.ticks_diff(now,self.start))),why,self.tot[0],self.tot[1],self.n)
        self.rows.append(('ADV',head+''.join('%02X'%b for b in self.bins)))
        for kind,pages in (('D26',self.changes),('T26',self.times)):
            for i,page in enumerate(pages):
                self.rows.append((kind,head+'%02X'%i+page))
        self.changes=self.times=self.bins=None

    def save(self):
        if self.rows:
            kind,page=self.rows.pop(0)
            self.r.events.add([self.wall,'SCAN',0,kind,page])

    def tick(self,now,why):
        p=self.r.link
        v=self.v
        age=time.ticks_diff(now,self.start)
        if self.error:why=8192
        if not why and (self.key is not v.material or self.owner!=p.phone.secure_links or self.rev!=p.tuner.profile.rev):why=2048
        if not why and (v.handle is not None or v.deadline is not None or p.prep.active):why=8
        if not why and (self.done or not 0<=age<20000):why=1024 if age>=19950 else 4096
        if not why and time.ticks_diff(now,self.poll)>=300:
            self.poll=now
            x=p.read_link(self.owner)
            if not -p.tuner.profile.far<x<0:why=512 if -127<=x<0 else 32768
        if why:self.stop(now,why)


class PressPrep:
    """One authenticated vehicle link per live phone connection. Never acts."""
    def __init__(self,p):
        self.p=p
        self.v=p.vehicle
        self.active=self.lent=False
        self.scope=self.used=self.ticket=None
        p.prep=self

    def cancel(self):
        self.ticket=None
        if self.active:
            self.active=False
            self.v.disconnect()

    def valid(self):
        p=self.p
        return (p.trusted() and p.phone.secure_links==self.owner and not p.tuner.mode
            and p.tuner.profile.rev==self.rev and self.v.material is self.key)

    def tick(self,now):
        if not self.active:return
        v=self.v
        # Stop on loss of the listening service. No lifetime limit on a live pair.
        if (not self.valid() or not 0<=time.ticks_diff(now,self.poll)<=4000
            or v.state not in ('SCANNING','FOUND','CONNECTING','SERVICES','CHARACTERISTICS',
                               'DESCRIPTORS','NOTIFICATIONS','SUBSCRIBING','WAKING','RANDOM',
                               'AUTHENTICATING','READY')
            or (v.state=='READY' and (v.handle is None or v.counter>=65535))):
            self.cancel()

    def update(self,line,available):
        p=self.p
        f=line.split()
        if (len(f)!=6 or f[1]!=p.tuner.profile.tag or len(f[2])!=12 or len(f[3])!=12 or
            any(c not in '0123456789ABCDEF' for c in f[2]+f[3]) or f[4] not in ('0','1','2','3','6','7')
            or f[5]!=('OFF' if f[4]=='0' else 'ON')):
            return 'KERR CHECK'
        reply='KPRE '+f[1]+' '+f[3]+' '
        now=time.ticks_ms()
        self.tick(now)
        bits=int(f[4])
        if not bits:
            self.cancel()
            self.used=None
            return reply+'IDLE'
        if not available or not p.read_rssi or not self.v.material:
            self.cancel()
            return reply+'IDLE'
        if not p.trusted():
            self.cancel()
            return reply+'WAIT'
        who=p.phone.secure_links
        scope=(f[2],who,p.tuner.profile.rev,bits)
        if scope!=self.scope:
            self.cancel()
            self.scope=scope
        self.poll=now
        if self.active:return reply+('READY' if self.v.state=='READY' else 'BUSY')
        if self.used==who:return reply+'DONE'
        self.used=self.owner=who
        self.rev,self.key=p.tuner.profile.rev,self.v.material
        self.active=True
        try:self.v.connect(True)
        except (OSError,ValueError):
            self.cancel()
            return reply+'DONE'
        return reply+'BUSY'

    def challenge(self,line):
        self.ticket=None
        head,_,client=line.rpartition(' ')
        # Versioned automatic requests can borrow standby. The range ticket,
        # current owner and vehicle are still checked independently.
        approach=(head.startswith('KHM2? STATEU ') and head.endswith(' 17')
                  and len(head.split(' '))==5)
        departure=head.startswith('KHM2? FAR5 ') and len(head.split(' '))==5
        if approach or departure or head in ('KHM2? STATE BUTTON','KHM2? STATEU BUTTON'):
            if self.used is not None and self.scope[0]==client:self.ticket=client
            line=head
        if not self.ticket:self.cancel()
        return line

    def claim(self,now):
        self.tick(now)
        p=self.p
        approach=not p.button and p.bits==17 and p.unlock_any
        if (not self.ticket or not p.state_only or p.owner!=self.owner
            or not (approach or (p.departure_v2 and p.far_sample is not None) or (p.button and p.bits==self.scope[3]))
            or not self.valid() or not 0<=time.ticks_diff(now,self.poll)<=4000):
            self.cancel()
            return False
        if not self.active:
            # No live connection. Authenticate normally and keep only a verified link.
            self.lent=True
            return False
        self.active=False
        if p.departure_v2:p.reused=1 if self.v.state=='READY' else 2
        self.v.stages=None
        self.lent=p.owned=True
        p.phase='CONNECTING'
        p.deadline=time.ticks_add(now,15000)
        return True

    def finish(self,confirmed):
        if not self.lent:return
        self.lent=False
        if confirmed and self.p.owned and self.valid() and self.v.state=='READY' and self.v.handle is not None:
            self.p.owned=False
            self.active=True
            self.poll=time.ticks_ms()
