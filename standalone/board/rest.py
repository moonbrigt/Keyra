"""Local approach when explicitly enabled. Legacy observation and event journal."""
import time
import os
import json
import hashlib
from handle import RangeWatch, SleepReview


def fields(data):
    # Phone parser offsets refer to a decoded 0x3d payload, not the outer frame.
    if len(data) not in (15,16) or data[0] != 61:
        return None
    # Four side doors, tailgate, five lock states, power mode and READY.
    # Values are unverified on the car. Never convert these to permissions.
    a,b,c=data[4:7]
    bits=(a | ((b & 3)<<8) | ((b>>4)<<10) | ((c & 63)<<14)
          | ((data[3] & 31)<<20))
    return '%07X'%bits


class Events:
    def __init__(self,folder):
        self.folder=folder
        try:
            names=os.listdir(folder)
        except OSError:
            os.mkdir(folder)
            names=[]
        self.last=0
        for slot in range(100):
            if str(slot) in names:
                row=self.read(slot)
                if row:self.last=max(row[0],self.last)

    def read(self,slot):
        try:
            with open(self.folder+'/'+str(slot),'rb') as file:
                blob=file.read(513)
            if len(blob)>512 or hashlib.sha256(blob[8:]).digest()[:8]!=blob[:8]:
                return None
            row=json.loads(blob[8:].decode())
            if type(row)==list and len(row)==6 and type(row[0])==int and row[0]>0 and row[0]%100==slot:
                return row
        except (ValueError,OSError,TypeError):
            pass

    def add(self,values):
        self.write(self.last+1,values)

    def write(self,n,values):
        row=[n]+values
        raw=json.dumps(row).encode()
        packet=hashlib.sha256(raw).digest()[:8]+raw
        if len(packet)>512:raise ValueError('size')
        with open(self.folder+'/'+str(n%100),'wb') as file:
            if file.write(packet)!=len(packet):raise OSError('write')
        if self.read(n%100)!=row:raise OSError('verify')
        self.last=n

    def after(self,cursor):
        for n in range(max(cursor,self.last-100)+1,self.last+1):
            row=self.read(n%100)
            if row and row[0]==n:return row


# Only the current autonomous profile accepts bit 4 (faster sampling).
# The legacy margin flag 16 can never select it, including on upgrade.
AUTO_BITS=(0,1,2,3,17,19,33,35,49,51,161,163,165,167,177,179,4096)


class RestWatch:
    def __init__(self,power,store,events):
        self.link=power
        self.vehicle=power.vehicle
        self.watch=RangeWatch(power)
        self.review=SleepReview(self)
        self.extra=False
        self.events=events
        self.store=store
        try:self.bits=store.get_i32('auto')
        except OSError as ex:
            if ex.args[0]!=-4354:raise
            self.bits=0
        self.driving=bool(self.bits&64)
        self.bits&=~64
        if self.bits not in AUTO_BITS:self.bits=0
        self.tail=self.trace=None
        self.mic=self.tried=self.adv=False
        self.air=self.wifi=None
        self.gap=None
        self.block=0
        self.park=self.span=self.probe=None
        self.solo=bool(self.bits&32)
        self.sent=self.borrowed=False
        self.pending=self.seen=self.quiet=self.absent=self.freeze=None
        # Suppress a phone already beside the car during installation or restart.
        self.used=True
        self.host=time.ticks_ms()
        self.clock=self.host
        self.wall=0
        self.started=None
        self.owned=False
        self.fault=False
        self.last=None
        self.vehicle.on_condition=self.receive

    def receive(self,payload):
        v=self.vehicle
        if self.review.reading and v.state=='READY' and v.handle is not None and self.review.reader is v.reader:
            value=fields(payload)
            if value:self.review.value=value
        if self.started is not None and v.handle is not None and v.state=='READY':
            value=fields(payload)
            if value:self.frame=(v.handle,time.ticks_ms(),value)

    def finish(self,why,raw='-'):
        if self.started is None:return
        now=time.ticks_ms()
        if self.solo and self.bits&128:
            elapsed=time.ticks_diff(now,self.started)
            raw='-%d.%d.%d'%(self.auth,self.tx,max(0,min(60000,elapsed)))
        self.started=None
        if self.solo and not self.sent and why=='RETURN':
            self.used=False
            self.strong=0
            self.quiet=time.ticks_add(time.ticks_ms(),1000)
        if self.sent and why not in ('ACK','DENIED'):why='UNKNOWN'
        self.sent=False
        pending=self.pending
        self.pending=None
        try:
            if self.owned:
                self.owned=False
                prep=self.link.prep
                if (self.borrowed and why in ('ACK','CANCEL') and prep.valid()
                        and self.vehicle.state=='READY' and self.vehicle.handle is not None
                        and 0<=time.ticks_diff(time.ticks_ms(),prep.poll)<=4000):
                    prep.active=True
                elif why=='ACK' and self.bits&128 and self.watch.valid(now):
                    # Keep the same authenticated link briefly for passive observation only.
                    self.tail=now
                else:self.vehicle.disconnect()
        finally:
            self.borrowed=False
            row=[self.stamp,self.last,self.signal,('A_' if self.solo else '')+why,raw]
            try:
                if pending:self.events.write(pending,row)
                else:self.events.add(row)
            except (ValueError,MemoryError,OSError):self.fault=True

    def audit(self,now):
        # Passive USB gap. Keep the wait causes, first lease, authenticated state,
        # last BLE stage and first stop. Checkpoint a long wait once, without
        # stopping a later attempt. Don't issue a write inside a vehicle operation.
        g=self.gap
        if g is None:
            if self.host is not None or not self.mic:return
            g=self.gap=[now,self.wall,0,-1,-1,'NONE',-1,0]
            self.checkpoint=False
        if not g:
            if self.host is not None:self.gap=None
            return
        ms=min(99999999,max(0,time.ticks_diff(now,g[0])))
        if self.host is not None:
            if g[6]<0:g[6]=ms
        elif g[6]<0:
            if self.adv and self.tried:
                if g[3]<0:g[3]=ms
                g[5]='BROADCAST'
                if not self.air.on:g[6],g[7]=ms,self.block
            elif self.span is not None:
                if g[3]<0:g[3]=ms
                state=self.vehicle.state
                if state=='TIMEOUT':
                    if not g[5].endswith('_TIMEOUT'):g[5]+='_TIMEOUT'
                else:g[5]=state
                if g[4]<0 and g[5]=='READY' and self.vehicle.handle is not None:g[4]=ms
            elif self.tried:
                g[6]=ms
                g[7]=self.block or 4096
            else:g[2]|=self.block
        if self.pending or self.link.busy():return
        if self.host is not None or (g[6]>=0 and g[4]<0):
            self.gap=None if self.host is not None else []
            data=g[2:]
        elif g[3]<0 and not self.checkpoint and ms>=20000:
            self.checkpoint=True
            data=g[2:6]+[ms,256]
        else:return
        self.events.add([g[1],'SCAN',0,'GAP','.'.join(str(x) for x in data)])

    def monitor(self,now,free):
        # A bounded standby lease, independent of the automatic-unlock option.
        # This routine never requests an actuator or generates a press ticket.
        p=self.link
        a=p.prep
        v=self.vehicle
        if self.host is not None and time.ticks_diff(now,self.host)<2600:return
        # These flags explain the existing gates. Do not read RSSI a second time.
        self.block=(1 if self.driving else 2 if self.park is None else
                    4 if not 0<=time.ticks_diff(now,self.park)<300000 else
                    8 if not free or p.tuner.mode else 16 if self.fault or not self.trace else
                    32 if not p.read_rssi else 64 if not p.trusted() else 128 if not v.material else 0)
        if self.adv:
            if self.air.on:
                self.air.tick(now,self.block)
                return
            if self.tried:return
            # Do not renew a live standby lease or disconnect it for a scan.
            if self.host is not None or a.active or self.air.rows or v.handle is not None or v.deadline is not None:self.block|=8
        valid=self.mic and not self.block
        if self.span is not None:
            if not a.active:
                self.span=None
                return
            if valid and a.valid() and 0<=time.ticks_diff(now,self.span)<20000:
                if time.ticks_diff(now,self.probe)<300:return
                self.probe=now
                sample=p.read_link(a.owner)
                if -p.tuner.profile.far<sample<0:
                    a.poll=now
                    return
                self.block=512 if -127<=sample<0 else 32768
            if a.active:
                if not self.block:self.block=1024 if time.ticks_diff(now,self.span)>=20000 else 2048
                self.span=None
                a.cancel()
            return
        if not valid:
            self.probe=None
            return
        self.block=8
        if self.tried or self.started is not None or self.tail is not None:return
        if self.solo and not self.used and self.freeze is None:
            if self.extra:self.block=65536
            return
        self.block=0
        if self.probe is not None and time.ticks_diff(now,self.probe)<250:return
        who=p.phone.secure_links
        if self.probe is None or self.who!=who or time.ticks_diff(now,self.probe)>1000:self.count=0
        self.probe=now
        self.who=who
        raw=p.read_link(who)
        self.count=self.count+1 if -p.tuner.profile.near<=raw<0 else 0
        if self.count<3:
            self.block=256 if self.count else 16384 if -127<=raw<0 else 32768
            return
        self.block=8
        if self.adv:
            self.tried=True
            self.air.begin(now,who)
            return
        if a.active:
            if not a.valid():return
        else:
            if self.host is not None or v.handle is not None or v.deadline is not None or v.state=='CONTROL':return
            self.tried=True
            a.owner=who
            a.rev=p.tuner.profile.rev
            a.key=v.material
            try:v.connect(True)
            except (ValueError,OSError):
                self.block=8192
                v.disconnect()
                return
            a.active=True
        self.span=a.poll=now
        self.tried=True

    def online(self):
        # Hand the connection back to normal standby and its original 4 s timeout.
        self.span=self.probe=None
        self.host=time.ticks_ms()
        if self.air and self.air.on:self.air.stop(self.host,0)
        if self.solo:return
        self.finish('HOST')
        self.watch.stop()
        self.last=None

    def usb(self,line):
        f=line.split()
        if (len(f) not in (6,7) or f[1]!=self.link.tuner.profile.tag or len(f[2])!=12
                or any(c not in '0123456789ABCDEF' for c in f[2])
                or any(not a.isdigit() or len(a)>10 for a in f[3:])):
            return 'KERR CHECK'
        bits,seconds,cursor=map(int,f[3:6])
        # 4096 is an exclusive, durable inhibit. Only an explicit 8192 exits.
        guard=bits in (4096,8192)
        if bits>=4096 and not guard:return 'KERR CHECK'
        if guard:
            if f[4:]!=['0','0','0'] or self.sent or self.vehicle.state=='CONTROL' or self.link.busy():
                return 'KERR BUSY'
            if bits==8192:bits=0
            self.used=True
            self.last=self.absent=self.at=self.seen=None
            self.watch.stop()
        elif self.bits==4096:
            return 'KERR BUSY'
        keep=bool(bits&1024)
        extra=bool(bits&2048)
        if keep and not extra:return 'KERR CHECK'
        bits&=~3072
        adv=bool(bits&512)
        if adv and (not self.air or bits not in (768,770)):return 'KERR CHECK'
        bits&=~512
        mic=bool(bits&256)
        bits&=~256
        if mic and (len(f)!=7 or bits not in (0,2,161,163,165,167,177,179)):return 'KERR CHECK'
        pause,move=divmod(int(f[6]) if len(f)==7 else 0,10)
        if (bits not in AUTO_BITS or seconds>4102444800
                or pause>120 or move>2 or bits&32 and len(f)!=7):return 'KERR CHECK'
        if self.review.kind and (not keep or move==2 or (bits^self.bits)&~4 or mic!=self.mic or adv!=self.adv):
            self.review.end('CHANGE' if self.review.reading else 'HOST' if self.review.away else None)
        if bits==4096 and not guard:return 'KERR CHECK'
        self.online()
        driving=move==2 or (not move and self.driving)
        if self.solo and (not bits&32 or pause or driving and not self.driving):
            self.finish('DRIVE' if driving else 'CANCEL')
            self.end_tail()
            self.watch.stop()
            if not driving:self.used=True
        if self.bits!=bits or driving!=self.driving:
            saved=bits|(64 if driving else 0)
            try:
                self.store.set_i32('auto',saved)
                self.store.commit()
                if self.store.get_i32('auto')!=saved:raise OSError('verify')
            except OSError:
                self.fault=True
                raise
            self.driving=driving
            self.watch.trend=None
            self.bits=bits
            self.solo=bool(bits&32)
        self.extra=extra
        self.mic=mic
        self.adv=adv
        self.tried=False
        if driving or not mic:self.park=None
        elif move==1:self.park=self.host
        self.freeze=time.ticks_add(self.host,pause*1000) if pause else None
        if seconds>=1577836800:
            self.clock=self.host
            self.wall=seconds*1000
        prefix='KREST '+f[1]+' '+f[2]+' '
        if self.fault:return prefix+'FAULT'
        if guard:return prefix+'OK'
        row=self.events.after(cursor)
        if row and self.pending==row[0]:return prefix+'OK'
        return prefix+(' '.join(str(x) for x in row) if row else 'OK')

    def end_tail(self):
        if self.tail is not None:
            self.tail=None
            self.vehicle.disconnect()

    def interrupt(self,line):
        if line.startswith('KHM2?') and '17' in line.split()[3:5]:return True
        if line.startswith(('KHM2?','KHM?','KHB?','KCAR ','KPH ','KKEY ','KC3 ','KSET','KMODE')):
            if self.sent:return True
            self.finish('CANCEL')
            self.end_tail()
            self.watch.stop()
            self.used=True
            self.quiet=time.ticks_add(time.ticks_ms(),20000)
        return False

    def sample(self,now,raw):
        p=self.link.tuner.profile
        if self.at is None or not 0<time.ticks_diff(now,self.at)<=1500:
            self.strong=self.weak=0
        self.at=now
        if -100<=raw<=-p.far:
            if not self.weak:self.left=now
            self.weak=min(3,self.weak+1)
            if self.started is None and self.weak>=3 and time.ticks_diff(now,self.left)>=600 and not self.driving:
                self.used=False
                if self.last!='FAR':
                    self.last='FAR'
                    if self.bits&2 and self.host is None:
                        self.events.add([self.wall,'FAR',raw,'NO_MOTION','-'])
        else:self.weak=0
        # The 8 dB stability check is for entry only. After entry a new strong
        # sample must not invalidate a still-near authenticated approach.
        if not max(-95,-p.near)<=raw<0:
            self.strong=0
            return False
        if not self.strong or (self.started is None and max(raw,self.high)-min(raw,self.low)>8):
            self.strong=0
            self.first=now
            self.high=self.low=raw
        self.low=min(raw,self.low)
        self.high=max(raw,self.high)
        self.strong=min(3,self.strong+1)
        return self.strong==3 and time.ticks_diff(now,self.first)>=400

    def advance(self,now):
        v=self.vehicle
        p=self.link
        w=self.watch
        if self.sent:
            if v.result=='REJECTED':return self.finish('DENIED')
            if v.state=='READY' and v.result=='UNLOCKED':return self.finish('ACK')
            if v.state!='CONTROL' or time.ticks_diff(now,self.sent_at)>6200:
                self.finish('UNKNOWN')
            return
        if self.driving:return self.finish('DRIVE')
        age=time.ticks_diff(now,self.started)
        if not 0<=age<12000:return self.finish('AUTH' if self.auth<0 else 'LATE')
        if v.state!='READY':
            if v.state not in ('SCANNING','FOUND','CONNECTING','SERVICES','CHARACTERISTICS',
                    'DESCRIPTORS','NOTIFICATIONS','SUBSCRIBING','WAKING','RANDOM','AUTHENTICATING'):
                self.finish('AUTH')
            return
        if v.handle is None:return self.finish('LOST')
        if self.auth<0:self.auth=age
        if v.queue or self.strong<3 or time.ticks_diff(now,self.first)<400:return
        h=v.handle
        # Write ahead. A reboot between the write and the reply cannot replay a command.
        if not self.pending:
            self.events.add([self.stamp,'NEAR',self.signal,'A_UNKNOWN','-'])
            self.pending=self.events.last
        raw=p.read_link(w.owner)
        now=time.ticks_ms()
        if not w.valid(now) or self.key is not v.material or h!=v.handle or v.state!='READY':
            return self.finish('LOST')
        if not 0<=time.ticks_diff(now,self.at)<=1500 or not -p.tuner.profile.near<=raw<0:
            self.strong=0
            self.at=self.dip=now
            return
        # Drain notifications on the next vehicle tick. Never issue twice or
        # release a retained connection solely because a notification arrived.
        if v.queue:return
        self.tx=time.ticks_diff(now,self.started)
        if not 0<=self.tx<12000:return self.finish('LATE')
        self.sent=True
        self.sent_at=now
        self.quiet=time.ticks_add(now,30000)
        try:
            if not v.act(5):self.finish('UNKNOWN')
        except (ValueError,OSError):self.finish('UNKNOWN')

    def solo_tick(self,now,available):
        p=self.link
        w=self.watch
        v=self.vehicle
        if self.sent:return self.advance(now)
        if self.tail is not None and (not available or not w.valid(now) or v.state!='READY'
                or self.key is not v.material or time.ticks_diff(now,self.tail)>=15000):
            self.end_tail()
        if self.quiet is not None and time.ticks_diff(now,self.quiet)>=0:self.quiet=None
        if p.token and not p.busy() and self.seen!=p.token:
            self.seen=p.token
            if p.sent:
                self.quiet=time.ticks_add(now,20000)
                self.used=not (p.guarded and not p.button and p.lock_confirmed)
        if not p.trusted():
            if self.absent is None:self.absent=now
            if not self.driving and time.ticks_diff(now,self.absent)>=30000:
                self.used=False
        else:self.absent=None
        if (not available or not p.trusted() or not p.read_rssi or p.tuner.mode or self.fault
                or self.freeze is not None and time.ticks_diff(self.freeze,now)>0):
            self.finish('LOST')
            w.stop()
            return
        self.freeze=None
        if not w.valid(now):
            self.finish('LOST')
            self.at=None
            w.reset(now,'solo')
        if self.started is not None and v.material is not self.key:return self.finish('LOST')
        # A rising trace changes the next read only. Neither the margin nor
        # the old enhanced range decision is used for autonomous approach.
        eligible=self.bits&4 and not (self.used or self.driving) and self.quiet is None
        if not eligible:w.trend=None
        if self.at is None or time.ticks_diff(now,self.at)>=(200 if w.trend and w.trend.fast else 220):
            w.poll=now
            raw=p.read_link(w.owner)
            now=time.ticks_ms()
            if not w.valid(now):return self.finish('LOST')
            if eligible and -95<=raw<0 and raw>-p.tuner.profile.far:
                if not w.trend:w.trend=p.tuner.trend()
                w.trend.feed(raw,now,p.tuner.profile)
            else:w.trend=None
            stable=self.sample(now,raw)
            if self.started is not None:
                if stable:self.dip=None
                elif self.dip is None:self.dip=now
                elif time.ticks_diff(now,self.dip)>=1500:return self.finish('RETURN')
            if stable and not self.used and self.quiet is None and self.started is None:
                self.used=True
                self.last='NEAR'
                self.key=v.material
                self.signal=raw
                self.stamp=self.wall
                self.started=now
                self.auth=self.tx=-1
                self.dip=None
                if self.driving:return self.finish('DRIVE')
                if not v.material:return self.finish('NO_KEY')
                prep=p.prep
                self.borrowed=bool(prep and prep.active and prep.valid())
                if self.borrowed:
                    prep.active=False
                    self.owned=True
                elif v.handle is not None or v.deadline is not None:return self.finish('BUSY')
                else:
                    self.owned=True
                    try:v.connect()
                    except (ValueError,OSError):return self.finish('AUTH')
        if self.started is not None:self.advance(now)

    def inspect(self,now):
        v=self.vehicle
        if not self.watch.valid(now):return self.finish('LOST')
        if self.frame and v.state=='READY' and v.handle==self.frame[0] and 0<=time.ticks_diff(now,self.frame[1])<=500:
            return self.finish('UNVERIFIED',self.frame[2])
        if time.ticks_diff(now,self.started)>5000:
            return self.finish('NO_FRAME' if v.state=='READY' else 'AUTH')
        if v.state not in ('SCANNING','FOUND','CONNECTING','SERVICES','CHARACTERISTICS',
                           'NOTIFICATIONS','SUBSCRIBING','WAKING','RANDOM','AUTHENTICATING','READY'):
            self.finish('AUTH')

    def tick(self,now,available):
        elapsed=time.ticks_diff(now,self.clock)
        self.clock=now
        if self.wall:self.wall=self.wall+elapsed if elapsed>=0 else 0
        if self.host is not None and not 0<=time.ticks_diff(now,self.host)<=4200:self.host=None
        if self.review.kind:
            try:self.review.tick(now,available)
            except (OSError,MemoryError,ValueError):self.review.end('ERROR')
            if self.review.reading:
                self.block=8
                return
        if self.bits==4096:return
        if self.mic:self.monitor(now,available)
        if self.solo:return self.solo_tick(now,available)
        if self.link.prep and self.link.prep.active and self.span is None:available=False
        if self.host is not None:return
        p=self.link
        w=self.watch
        if (self.fault or not self.bits or not available or not p.read_rssi
                or not p.trusted() or p.tuner.mode):
            self.finish('LOST')
            self.last=None
            w.stop()
            return
        if not w.valid(now):
            self.finish('LOST')
            self.last=None
            w.reset(now,'rest',bool(self.bits&16))
            self.at=None
        if self.started is not None:self.inspect(now)
        if self.at is not None and time.ticks_diff(now,self.at)<(250 if w.trend and w.trend.fast else 600):return
        w.poll=now
        raw=p.read_link(w.owner)
        now=time.ticks_ms()
        if not w.valid(now):return self.finish('LOST')
        self.at=now
        w.measure(raw,now)
        state=w.state(now)
        if self.started is not None and (not raw or raw < -p.tuner.profile.near-3):
            self.finish('RETURN')
        if state not in ('NEAR','FAR') or state==self.last or self.started is not None:return
        self.last=state
        if not self.bits & (1 if state=='NEAR' else 2):return
        self.started=now
        self.stamp=self.wall
        self.signal=raw
        self.frame=None
        if state=='FAR':return self.finish('NO_MOTION')
        v=self.vehicle
        if not v.material:return self.finish('NO_KEY')
        if v.handle is not None or v.deadline is not None:
            if v.state!='READY':self.finish('BUSY')
            return
        self.owned=True
        try:v.connect()
        except (ValueError,OSError):self.finish('AUTH')
