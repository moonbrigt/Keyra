"""Signal profile and optional approach filter. No vehicle actions."""
import machine
import os
import esp32
import struct
import time
import bluetooth

SERVICE = 'd173f570-15d2-4d8d-9783-0d78c949561e'
VALUE = 'd173f571-15d2-4d8d-9783-0d78c949561e'


def valid_pair(near, far):
    return 30 <= near <= 90 and 40 <= far <= 100 and far - near >= 5


class Profile:
    def __init__(self, store, tag):
        self.store = store
        self.tag = tag
        self.load()

    def load(self):
        try:
            record = self.store.get_i32('range')
        except OSError as ex:
            if ex.args[0] != -4354:
                raise
            self.rev, self.near, self.far = 0, 70, 80
            return
        self.rev = record >> 16
        self.near = (record >> 8) & 255
        self.far = record & 255
        if not (1 <= self.rev <= 32767 and valid_pair(self.near, self.far)):
            raise ValueError('profile damaged')

    def show(self, proposed=None):
        n, f = proposed if proposed else (self.near, self.far)
        return 'K1%s%04X%02X%02X%s' % (self.tag, self.rev, n, f, 'P' if proposed else ('S' if self.rev else 'D'))

    def parse(self, line):
        if len(line) != 20 or line[:12] != 'KSET' + self.tag:
            return None
        if not all(c in '0123456789ABCDEF' for c in line[12:]) or int(line[12:16], 16) != self.rev:
            return None
        n, f = int(line[16:18], 16), int(line[18:], 16)
        return (n, f) if valid_pair(n, f) else None

    def commit(self, pair):
        n, f = pair
        if not valid_pair(n, f):
            raise ValueError('range')
        if self.rev and pair == (self.near, self.far):
            return
        revision = self.rev % 32767 + 1
        self.store.set_i32('range', revision << 16 | n << 8 | f)
        self.store.commit()
        self.load()
        if self.rev != revision or (self.near, self.far) != pair:
            raise ValueError('readback')


class ApproachTrend:
    # Bounded RAM. Independent samples from one secure phone and profile only.
    def __init__(self):
        self.reset()

    def reset(self):
        self.points = []
        self.filtered = None
        self.burst = None
        self.fast = self.eligible = False

    def feed(self, raw, now, prof):
        points = self.points
        self.fast = self.eligible = False
        if points:
            gap = time.ticks_diff(now, points[-1][0])
            if gap < 150:
                return
            if gap > 1500 or abs(raw - points[-1][1]) > 6:
                points.clear()
                self.filtered = None
        if raw < -95:
            points.clear()
            self.filtered = None
            return
        # Follow a confirmed change faster. A single excursion cannot arm.
        if points:
            delta = raw - self.filtered
            previous = points[-1][1]
            confirmed = (previous - self.filtered) * delta > 0 and abs(raw - previous) <= 3
            weight = 3 if confirmed else (1 if abs(delta) >= 5 else 2)
            self.filtered += delta * weight / 4
        else:
            self.filtered = raw
        points.append((now, raw))
        if len(points) > 9:
            points.pop(0)
        if len(points) < 3:
            return
        if (raw >= -prof.near - 14 and raw > -prof.far and raw >= points[-2][1]
                and raw - points[-3][1] >= 3 and points[-2][1] > points[-3][1]):
            if self.burst is None or time.ticks_diff(now, self.burst) >= 6500:
                self.burst = now
        self.fast = (self.burst is not None and 0 <= time.ticks_diff(now,self.burst) < 3000
                     and raw >= points[-2][1] and raw > -prof.far)
        floor = -prof.near - 3
        if (len(points) < 5 or time.ticks_diff(now,points[0][0]) < 1500
                or min(raw, points[-2][1], self.filtered) < floor
                or raw - points[0][1] < 6 or raw < points[-2][1]):
            return
        # Require distributed progress, not a solitary step or a noisy plateau.
        rises = back = 0
        for i in range(1,len(points)):
            step = points[i][1] - points[i-1][1]
            if step > 0:
                rises += 1
            elif step < 0:
                back -= step
        mid = points[len(points)//2][1]
        self.eligible = rises >= 3 and back <= 2 and mid - points[0][1] >= 2 and raw - mid >= 2

    @staticmethod
    def observe(watch, line, available):
        if not watch.link.read_rssi:
            watch.stop()
            return 'KERR CHECK'
        frame = watch.observe(line, available)
        if not frame.startswith('KOBS '):
            return frame
        detail = 'BASE'
        if watch.session and watch.trend:
            if watch.assisted() and frame.split(' ')[4] == 'NEAR':
                detail = 'ASSIST'
            elif watch.trend.fast and frame.split(' ')[4] == 'MID':
                detail = 'BOOST'
        return 'KTRD ' + frame[5:] + ' ' + detail


class Tuner:
    trend = ApproachTrend

    def __init__(self, probe):
        self.probe = probe
        self.profile = Profile(esp32.NVS('ktrange'), ''.join('%02X' % v for v in machine.unique_id()[-4:]))
        self.pin = machine.Pin(9, machine.Pin.IN, machine.Pin.PULL_UP)
        self.held = None
        self.mode = False
        self.peer = self.pending = self.request = None
        self.armed = False
        self.dropped = False
        self.retry_adv = None
        self.challenge = None
        self.receipts = 0
        self.can_open = None

    def usb(self, line):
        if line == 'KGET?':
            return self.profile.show()
        # A receipt only. No vehicle state, action or persistent event history.
        if line == 'KHT?' and not self.mode:
            self.challenge = ''.join('%02X' % v for v in os.urandom(6))
            self.deadline = time.ticks_add(time.ticks_ms(), 700)
            return 'KHT ' + self.profile.tag + ' ' + self.challenge
        if line.startswith('KHP '):
            if (self.mode or self.challenge is None or time.ticks_diff(time.ticks_ms(), self.deadline) >= 0 or
                    line != 'KHP ' + self.profile.tag + ' ' + self.challenge):
                return 'KERR STALE'
            self.challenge = None
            self.receipts += 1
            return 'KHA ' + line[4:]
        if line == 'KEXIT' and self.mode:
            self.until = time.ticks_ms()
            return 'KEXIT'
        if line == 'KMODE' and not self.mode and self.idle():
            self.open()
            return 'KMODE'
        if line.startswith('KSET'):
            if self.mode:
                return 'KERR BUSY'
            pair = self.profile.parse(line)
            if not pair:
                return 'KERR CHECK'
            try:
                self.profile.commit(pair)
                return self.profile.show()
            except (OSError, ValueError):
                return 'KERR STORE'
        if not self.mode:
            return self.probe.command(line)
        return 'KERR BUSY'

    def idle(self):
        return (self.probe.handle is None and self.probe.state in ('IDLE', 'WAIT_PHONE')
                and (self.can_open is None or self.can_open()))

    def open(self):
        self.mode = True
        self.challenge = None
        self.held = None
        b = self.probe.ble
        b.gap_advertise(None)
        b.irq(None)
        b.active(False)
        b.active(True)
        b.config(addr_mode=0, gap_name='KT' + self.profile.tag)
        u = bluetooth.UUID
        ((self.value,),) = b.gatts_register_services(((u(SERVICE), ((u(VALUE), bluetooth.FLAG_READ | bluetooth.FLAG_WRITE),)),))
        b.gatts_set_buffer(self.value, 20)
        b.irq(self.irq)
        self.until = time.ticks_add(time.ticks_ms(), 90000)
        self.advertise()

    def advertise(self):
        self.pending = self.request = None
        self.held = None
        self.probe.ble.gatts_write(self.value, self.profile.show().encode())
        adv = b'\x02\x01\x06\x11\x07' + bytes(bluetooth.UUID(SERVICE))
        name = b'\x0b\x09KT' + self.profile.tag.encode()
        try:
            self.probe.ble.gap_advertise(150000, adv_data=adv, resp_data=name, connectable=True)
        except OSError:
            self.dropped = True
            self.retry_adv = time.ticks_add(time.ticks_ms(), 1000)

    def irq(self, event, data):
        if event == 1:
            if self.peer is None and not self.dropped:
                self.peer = data[0]
            else:
                self.probe.ble.gap_disconnect(data[0])
        elif event == 2 and (self.peer == data[0] or self.peer is None and data[1]==255):
            self.peer = self.pending = self.request = None
            self.dropped = True
        elif event == 3 and self.peer == data[0] and data[1] == self.value:
            if self.pending is None and self.request is None:
                self.request = self.probe.ble.gatts_read(self.value)
            self.probe.ble.gatts_write(self.value, self.profile.show(self.pending).encode())

    def tick(self):
        now = time.ticks_ms()
        down = self.pin.value() == 0
        if not self.mode:
            self.probe.tick()
            if not self.idle():
                self.held = None
            elif down and self.held is None:
                self.held = now
            elif not down and self.held is not None:
                delay = time.ticks_diff(now, self.held)
                self.held = None
                if delay >= 1800:
                    self.open()
            return
        if time.ticks_diff(now, self.until) >= 0:
            if not down:
                machine.reset()
            return
        if self.dropped and (self.retry_adv is None or time.ticks_diff(now,self.retry_adv)>=0):
            self.retry_adv = None
            self.dropped = False
            self.advertise()
        b = self.probe.ble
        if self.request is not None:
            try:
                self.pending = self.profile.parse(self.request.decode())
            except (ValueError, UnicodeError):
                self.pending = None
            self.request = None
            self.expiry = time.ticks_add(now, 25000)
            self.held = None
            self.armed = False
            b.gatts_write(self.value, self.profile.show(self.pending).encode())
        if self.pending is not None:
            if self.peer is None or time.ticks_diff(now, self.expiry) >= 0:
                self.pending = None
                b.gatts_write(self.value, self.profile.show().encode())
            elif not down:
                self.armed = True
                if self.held is not None and time.ticks_diff(now, self.held) >= 1200:
                    proposal = self.pending
                    self.pending = None
                    self.held = None
                    self.profile.commit(proposal)
                    b.gatts_write(self.value, self.profile.show().encode())
                    self.until = time.ticks_add(now, 6500)
                self.held = None
            elif self.armed and self.held is None:
                self.held = now


class WifiTrial:
    # One explicit trial, in RAM. Never feed the outcome into vehicle logic.
    def __init__(self,r):
        self.r=r
        self.ap=self.w=self.sock=self.gap=None
        self.status='IDLE'

    def close(self):
        w,s=self.w,self.sock
        self.w=self.sock=None
        if s:
            try:s.close()
            except Exception:pass
        if w is not None:
            try:w.disconnect()
            except Exception:pass
            w.active(False)

    def stop(self,status):
        self.status=status
        self.ap=None
        self.close()

    def usb(self,line):
        f=line.split(' ')
        if (len(f) not in (4,6) or f[1]!=self.r.link.tuner.profile.tag or len(f[2])!=12
                or any(c not in '0123456789ABCDEF' for c in f[2])):return 'KERR CHECK'
        if f[3]=='RUN' and len(f)==6:
            if self.ap or self.r.driving or self.r.fault:return 'KERR BUSY'
            a,b=bytes.fromhex(f[4]),bytes.fromhex(f[5])
            if not 1<=len(a)<=32 or not 8<=len(b)<=63 or b'\x00' in a+b:return 'KERR CHECK'
            self.ap=(a,b)
            self.gap=None
            self.born=time.ticks_ms()
            self.begin(self.born,0)
        elif f[3]=='STOP' and len(f)==4:self.stop('IDLE')
        elif f[3]!='GET' or len(f)!=4:return 'KERR CHECK'
        return 'KNET '+f[1]+' '+f[2]+' '+self.status

    def reset(self,now):
        self.owner=self.r.link.phone.secure_links
        self.last=self.poll=now
        self.stats=[0,0,0,0,0,0]

    def begin(self,now,delay):
        self.stage=0
        self.status='BASE'
        self.at=now
        self.delay=delay
        self.reset(now)
        self.before=[0]*6
        self.ip=self.udp=self.tcp=-1
        self.auth=False

    def measure(self,now):
        p=self.r.link
        s=self.stats
        s[4]=max(s[4],time.ticks_diff(now,self.last))
        self.last=now
        if time.ticks_diff(now,self.poll)<300:return
        self.poll=now
        if p.trusted() and p.read_rssi:
            if self.owner!=p.phone.secure_links:s[5]=1
            self.auth=True
            raw=p.read_link(self.owner)
            ms=max(0,time.ticks_diff(time.ticks_ms(),now))
            s[0]+=1
            if raw:s[1]+=1
            s[2]+=ms
            s[3]=max(s[3],ms)
        elif self.auth:s[5]=1

    def end(self,why,error=None):
        # Drop all trial references even if the driver fails to shut down.
        try:self.close()
        except Exception as e:
            if error is None:
                error=e
                self.stage=10
        code='S' if self.delay else 'A'
        if error is not None:why='ERR'
        self.status=code+why
        if not self.delay and why=='OK':self.status='WAIT'
        else:self.ap=None
        row=[self.delay,self.ip,self.udp,self.tcp]+self.before+self.stats
        if error is not None:
            # Never serialize exceptions, connection parameters or other text.
            import gc
            kind=0
            for i,t in enumerate((MemoryError,ImportError,OSError,ValueError,TypeError,AttributeError,RuntimeError)):
                if isinstance(error,t):
                    kind=i+1
                    break
            n=error.args[0] if kind==3 and error.args else 0
            heap=gc.mem_free()//1024 if hasattr(gc,'mem_free') else -1
            extra=[self.stage,kind,n if type(n) is int and -99999<=n<=999999 else 0,min(heap,999999)]
            row+=extra
            self.status+='.%d.%d.%d.%d'%tuple(extra)
        self.r.events.add([self.r.wall,'NET',0,code+why,'.'.join(str(min(999999,x)) for x in row)])

    def query(self,tcp):
        import socket
        if self.sock:self.sock.close()
        self.sock=socket.socket(socket.AF_INET,socket.SOCK_STREAM if tcp else socket.SOCK_DGRAM)
        self.sock.setblocking(False)
        # Single ordinary public DNS A lookup, without vehicle data.
        self.packet=os.urandom(2)+b'\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00\x07example\x03com\x00\x00\x01\x00\x01'
        self.status='TCP' if tcp else 'UDP'
        self.buf=b''
        self.out=bytes((0,len(self.packet)))+self.packet if tcp else self.packet
        try:self.sock.connect(('223.5.5.5',53))
        except OSError as e:
            if e.args[0] not in (115,119):raise

    def reply(self,tcp):
        try:
            if self.out:
                n=self.sock.send(self.out)
                if n:self.out=self.out[n:]
                return False
            data=self.sock.recv(512)
        except OSError as e:
            if e.args[0] in (11,115,119):return False
            raise
        if not data:return False
        if tcp:
            self.buf+=data
            if len(self.buf)<2:return False
            size=self.buf[0]*256+self.buf[1]
            if size>1024:raise ValueError()
            if len(self.buf)<size+2:return False
            data=self.buf[2:]
        return (len(data)>len(self.packet) and data[:2]==self.packet[:2] and data[2]&128
                and data[3]&15==0 and data[4:6]==b'\x00\x01' and data[6:8]!=b'\x00\x00'
                and data[12:len(self.packet)]==self.packet[12:])

    def tick(self,now,busy):
        try:self.step(now,busy)
        except Exception as error:self.end('ERR',error)

    def step(self,now,busy):
        r=self.r
        if self.w is not None and not self.ap:return self.close()
        if not self.ap:return
        if r.fault or r.driving or r.link.tuner.mode:return self.end('STOP')
        if self.status=='WAIT':
            if not 0<=time.ticks_diff(now,self.born)<900000:
                self.begin(now,0)
                return self.end('EXPIRE')
            if r.host is not None:
                if self.gap is not None:
                    self.begin(now,max(1,time.ticks_diff(now,self.gap)))
                    return self.end('WAKE')
                return
            if self.gap is None:self.gap=now
            elapsed=time.ticks_diff(now,self.gap)
            if elapsed<115000:return
            if elapsed>117000:
                self.begin(now,elapsed)
                return self.end('LATE')
            self.begin(now,elapsed)
        if self.delay and r.host is not None:return self.end('WAKE')
        if busy or r.owned or r.pending or r.air and r.air.on:return self.end('BUSY')
        self.measure(now)
        age=time.ticks_diff(now,self.at)
        if self.status=='BASE':
            if age<5000:return
            if self.delay:
                self.delay=time.ticks_diff(now,self.gap)
                if self.delay>122000:return self.end('LATE')
            self.before=self.stats
            self.reset(now)
            self.at=now
            self.status='WIFI'
            self.stage=1
            import gc
            gc.collect()
            self.stage=2
            import network
            self.stage=3
            self.w=network.WLAN(network.STA_IF)
            self.stage=4
            self.w.active(True)
            self.stage=5
            self.w.config(reconnects=0)
            self.stage=6
            self.w.connect(*self.ap)
            self.stage=7
            return
        if self.ip<0:
            if not self.w.isconnected():
                if age>11000:return self.end('AP')
                return
            self.ip=age
            self.stage=8
            self.query(False)
        if not self.w.isconnected():return self.end('LOST')
        if self.status=='UDP':
            if self.reply(False):self.udp=age
            if self.udp>=0 or age-self.ip>=2400:
                self.stage=9
                try:self.query(True)
                except OSError:
                    if self.udp<0:raise
                    self.status='DONE'
        elif self.status=='TCP':
            try:
                if self.reply(True):self.tcp=age
            except OSError:
                if self.udp<0:raise
                self.status='DONE'
            if self.tcp>=0:self.status='DONE'
        if age-self.ip>=5500 or (self.status=='DONE' and age>=5000):
            self.end('OK' if max(self.tcp,self.udp)>=0 else 'NET')
