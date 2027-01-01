"""Physical press and authenticated ranging."""
import hashlib
import os
import time


def nonce():
	return ''.join('%02X' % n for n in os.urandom(6))


class HandleLink:
	def __init__(self, tuner, vehicle):
		self.tuner = tuner
		self.phone = tuner.probe
		self.vehicle = vehicle
		self.pending = self.token = self.deadline = self.cool = None
		self.phase = 'IDLE'
		self.peer = self.previous = self.last = None
		self.scanning = False
		self.owned = False
		self.owner = None
		self.revision = None

	def busy(self):
		return self.phase in ('CONNECTING', 'PROXIMITY', 'VERIFY', 'SENT')

	def trusted(self):
		phone = self.phone
		return (phone.saved and phone.authenticated and phone.state == 'KNOWN_LINK'
				and phone.handle is not None and self.peer is not None)

	def irq(self, event, data):
		if event == 1 and self.phone.handle == data[0]:
			self.peer = (data[1], bytes(data[2]))
			self.previous = self.last = None
		elif event == 2 and self.phone.handle is None:
			self.peer = self.previous = self.last = None
		elif event == 5 and self.scanning and not self.read_rssi and self.trusted():
			if data[0] != self.peer[0] or bytes(data[1]) != self.peer[1]:
				return
			now = time.ticks_ms()
			self.measure(data[3],now)

	read_rssi = None

	def read_link(self, owner):
		handle = self.phone.handle
		if not self.trusted() or self.phone.secure_links != owner:
			return 0
		try:
			raw = self.read_rssi(handle)
		except (ValueError, OSError):
			return 0
		if (not self.trusted() or self.phone.handle != handle or self.phone.secure_links != owner
				or type(raw) is not int or not -127 <= raw < 0):
			return 0
		return raw

	def measure(self, raw, now):
		# A physical press needs a fresh reading regardless of signal strength.
		if not (self.bits & 48):
			if self.owner == self.phone.secure_links and -127 <= raw < 0:
				self.last = (now, raw)
			return
		departure = bool(self.bits & 32) or (self.bits & 18) == 18
		if raw < (-100 if departure else -95) or raw >= 0:
			self.previous = self.last = None
		elif departure and (raw > -self.tuner.profile.far or
				(self.last is not None and raw-self.last[1]>=3)):
			self.previous = self.last = None
		elif self.last is None or time.ticks_diff(now, self.last[0]) >= (400 if departure else 150):
			self.previous, self.last = self.last, (now, raw)

	def poll_link(self, now):
		if self.scanning and self.read_rssi and time.ticks_diff(now,self.next_read)>=0:
			self.next_read = time.ticks_add(now,220)
			value = self.read_link(self.owner)
			if not value:
				self.previous = self.last = None
			else:
				self.measure(value,time.ticks_ms())

	def scan_signal(self, now):
		self.previous = self.last = None
		self.phase = 'PROXIMITY'
		self.scanning = True
		self.deadline = time.ticks_add(now, 3200)
		self.next_read = time.ticks_add(now,120)
		if not self.read_rssi:
			self.phone.ble.gap_scan(3000, 30000, 30000, False)

	def press_signal(self):
		return (self.scanning and self.trusted() and self.owner == self.phone.secure_links
				and self.last is not None and 0 <= time.ticks_diff(time.ticks_ms(), self.last[0]) <= 1500)

	def near(self, margin=0):
		if self.previous is None or self.last is None:
			return False
		now = time.ticks_ms()
		threshold = -self.tuner.profile.near - margin
		return all(0 <= time.ticks_diff(now, sample[0]) <= 3000 and sample[1] >= threshold
				   for sample in (self.previous, self.last))

	def finish(self, state):
		self.phase = state
		if self.scanning:
			self.scanning = False
			if not self.read_rssi:self.phone.ble.gap_scan(None)
		if self.owned:
			self.owned = False
			self.vehicle.disconnect()

	def response(self):
		return 'KHA ' + self.token + ' ' + self.phase

	def validate_report(self, report, pending_lock=False, allow_unknown_power=False, state_only=False):
		if self.vehicle.state == 'KEY_STORAGE_ERROR':
			return 'STORAGE'
		if not self.vehicle.material:
			return 'NO_KEY'
		if not self.trusted():
			return 'NO_PHONE'
		if self.owner != self.phone.secure_links or self.revision != self.tuner.profile.rev:
			return 'CHANGED'
		if len(report) != (5 if state_only else 22) or report[0] not in ('LUX' if pending_lock else 'LU') or report[4] not in ('DAX' if allow_unknown_power else 'DA'):
			return 'UNKNOWN'
		if not state_only:
			if report[5] != '1':
				return 'NO_SCOPE'
			digest = hashlib.sha256((self.token + self.vehicle.material['vin']).encode()).digest()
			if ''.join('%02X' % n for n in digest[:8]) != report[6:]:
				return 'MISMATCH'
		if report[1:4] != '111':
			return 'NOT_PARKED'
		return None

	def check(self, report):
		error = self.validate_report(report)
		if error:
			return error
		if report[0] != self.initial:
			return 'CHANGED'
		if self.initial == 'L':
			if not self.bits & 1:
				return 'DISABLED'
			if report[4] != 'D':
				return 'POWERED'
		elif not self.bits & 2:
			return 'DISABLED'
		elif report[4] != 'D' and self.bits & 4:
			return 'OFF_UNSUPPORTED'
		return None

	def tick(self):
		if not self.busy():
			return
		now = time.ticks_ms()
		self.poll_link(now)
		now = time.ticks_ms()
		v = self.vehicle
		if self.phase == 'SENT':
			if v.state == 'READY' and v.result in ('LOCKED', 'UNLOCKED', 'REJECTED'):
				expected = 'UNLOCKED' if self.initial == 'L' else 'LOCKED'
				self.finish(v.result if v.result in (expected, 'REJECTED') else 'UNCONFIRMED')
			elif v.state != 'CONTROL' or time.ticks_diff(now, self.deadline) >= 0:
				self.finish('UNCONFIRMED')
			return
		if (not self.trusted() or self.owner != self.phone.secure_links or self.tuner.mode
				or self.revision != self.tuner.profile.rev):
			self.finish('CHANGED')
		elif time.ticks_diff(now, self.deadline) >= 0:
			self.finish('NO_RANGE' if self.phase == 'PROXIMITY' else 'EXPIRED')
		elif self.phase == 'CONNECTING':
			if v.state == 'READY':
				self.scan_signal(now)
			elif v.state not in ('SCANNING', 'FOUND', 'CONNECTING', 'SERVICES', 'CHARACTERISTICS',
								 'DESCRIPTORS', 'NOTIFICATIONS', 'SUBSCRIBING', 'WAKING', 'RANDOM', 'AUTHENTICATING'):
				self.finish('AUTH_FAILED')
		elif self.phase == 'PROXIMITY' and self.press_signal():
			self.verify(now)

	def verify(self, now):
		self.phase = 'VERIFY'
		self.deadline = time.ticks_add(now, min(700, time.ticks_diff(self.deadline, now)))

	def usb(self, line):
		now = time.ticks_ms()
		if line == 'KHB?':
			state = ('STORAGE' if self.vehicle.state == 'KEY_STORAGE_ERROR' else
					 'NO_KEY' if not self.vehicle.material else
					 'NO_PHONE' if not self.trusted() else 'STANDBY')
			return 'KHB ' + self.tuner.profile.tag + ' ' + state
		if line == 'KHM?':
			if self.busy() or self.vehicle.state == 'CONTROL':
				return 'KERR BUSY'
			self.pending = self.tuner.profile.tag + ' ' + nonce()
			self.until = time.ticks_add(now, 700)
			return 'KHT ' + self.pending
		if line.startswith('KHS '):
			return self.response() if line[4:] == self.token else 'KERR STALE'
		if line.startswith('KHX '):
			if line[4:] != self.token:
				return 'KERR STALE'
			if self.busy() and self.phase != 'SENT':
				self.finish('CANCELLED')
			return self.response()
		fields = line.split(' ')
		if len(fields) != 5 or fields[3] not in ('1','2','3','6','7') or len(fields[4]) != 22:
			return 'KERR CHECK'
		tag = fields[1] + ' ' + fields[2]
		if fields[0] == 'KHM':
			if self.busy() or self.pending != tag or time.ticks_diff(now, self.until) >= 0:
				return 'KERR STALE'
			self.token, self.pending = tag, None
			self.bits = int(fields[3])
			self.initial = fields[4][0]
			self.owner = self.phone.secure_links
			self.revision = self.tuner.profile.rev
			why = self.check(fields[4])
			if why:
				self.finish(why)
			elif self.cool is not None and time.ticks_diff(now, self.cool) < 0:
				self.finish('COOLDOWN')
			elif self.vehicle.state in ('CONTROL','READY') or self.vehicle.handle is not None:
				self.finish('BUSY')
			else:
				self.phase = 'CONNECTING'
				self.deadline = time.ticks_add(now, 5000)
				self.owned = True
				self.vehicle.connect()
		elif fields[0] == 'KHF':
			if self.phase != 'VERIFY' or tag != self.token or int(fields[3]) != self.bits:
				return 'KERR STALE'
			why = self.check(fields[4])
			if why:
				self.finish(why)
			elif time.ticks_diff(now,self.deadline) >= 0 or self.vehicle.state != 'READY':
				self.finish('EXPIRED')
			elif not self.press_signal():
				self.finish('NO_RANGE')
			else:
				self.phase = 'SENT'
				self.cool = time.ticks_add(now, 30000)
				self.deadline = time.ticks_add(now, 6500)
				if not self.vehicle.act(5 if self.initial == 'L' else 7):
					self.finish('REJECTED')
		else:
			return 'KERR CHECK'
		return self.response()


class RangeWatch:
	"""One authenticated phone per ranging session."""
	def __init__(self, link):
		self.link = link
		self.session = None
		self.last_owner = self.identity = None
		self.scanning = False

	def stop(self):
		self.session = None
		if self.scanning:
			self.scanning = False
			if not self.link.read_rssi:self.link.phone.ble.gap_scan(None)

	def reset(self, now, client, enhanced=False):
		self.trend = self.link.tuner.trend() if enhanced else None
		self.client = client
		self.owner = self.link.phone.secure_links
		self.rev = self.link.tuner.profile.rev
		self.start = self.poll = now
		self.clear()
		self.session = nonce()

	def clear(self):
		self.at = self.near_at = self.previous_raw = self.far_start = None
		self.strong = self.inside = 0
		self.since = None

	def valid(self, now):
		p = self.link
		return (self.session and p.trusted() and self.owner == p.phone.secure_links
				and self.rev == p.tuner.profile.rev and not p.tuner.mode
				and 0 <= time.ticks_diff(now,self.poll) <= 2300)

	def irq(self, event, data):
		if event == 6:
			self.scanning = False
		if self.link.read_rssi or event != 5 or not self.scanning or not self.session:
			return
		p = self.link
		now = time.ticks_ms()
		if not self.valid(now) or data[0] != p.peer[0] or bytes(data[1]) != p.peer[1]:
			return
		self.measure(data[3],now)

	def measure(self,raw,now):
		if not -100 <= raw < 0:
			if self.trend:
				self.trend.reset()
			self.clear()
			return
		if self.at is not None:
			gap = time.ticks_diff(now,self.at)
			if gap < 150:
				return
			if gap > 3000:
				self.clear()
		prof = self.link.tuner.profile
		if self.trend:
			self.trend.feed(raw,now,prof)
		self.at, self.raw = now, raw
		avg = raw if self.previous_raw is None else (self.previous_raw + raw) / 2
		self.previous_raw = raw
		self.strong = min(2,self.strong+1) if min(raw,avg) >= -prof.near else 0
		self.inside = min(2,self.inside+1) if min(raw,avg) > -prof.far else 0
		if self.inside == 2:
			self.near_at = now
		if raw > -prof.far or time.ticks_diff(now,self.start) < 4000:
			self.far_start = self.since = None
			return
		if self.far_start is None:
			self.far_start = now
		# Only review checks rebound.
		if avg > -prof.far:
			self.since = None
		elif self.since is None or avg-self.low >= 3:
			self.since,self.low = now,avg
		else:
			self.low = min(self.low,avg)

	def state(self, now):
		if not self.valid(now) or self.at is None or not 0 <= time.ticks_diff(now,self.at) <= 1500:
			return 'NO_SIGNAL'
		if self.strong == 2 or self.assisted():
			return 'NEAR'
		if (self.far_start is not None and self.near_at is not None
				and time.ticks_diff(self.at,self.far_start) >= 400
				and 0 < time.ticks_diff(self.far_start,self.near_at) <= 900000):
			return 'FAR'
		return 'MID'

	def assisted(self):
		return bool(self.strong != 2 and self.trend and self.trend.eligible)

	def departing(self, now):
		return (self.state(now) != 'NO_SIGNAL' and self.since is not None
				and time.ticks_diff(self.at,self.since) >= 400
				and 0 <= time.ticks_diff(now, self.at) <= 900)

	def observe(self, line, available):
		frame = self.sample(line, available)
		if not frame.startswith('KRNG '):
			return frame
		now = time.ticks_ms()
		if not self.valid(now):
			return 'KOBS '+frame[5:]+' - -1 0'
		key = (self.owner, self.rev)
		if self.identity != key:
			self.identity = key
			self.tag = nonce()
		age = -1 if self.state(now) == 'NO_SIGNAL' else time.ticks_diff(now, self.at)
		if age < 0:
			frame = ' '.join(frame.split(' ')[:4])+' NO_SIGNAL 0'
		return 'KOBS '+frame[5:]+' '+self.tag+' '+str(age)+(' 1' if self.departing(now) else ' 0')

	def sample(self, line, available):
		fields = line.split(' ')
		p = self.link
		if (len(fields)!=4 or fields[1]!=p.tuner.profile.tag or len(fields[2])!=12 or len(fields[3])!=12
				or any(c not in '0123456789ABCDEF' for c in fields[2]+fields[3])):
			return 'KERR CHECK'
		prefix = 'KRNG '+fields[1]+' '+fields[3]+' '
		if not available or not p.trusted() or not p.vehicle.material:
			self.stop()
			return prefix+'- '+('BUSY' if not available else 'NO_PHONE' if not p.trusted() else 'NO_KEY')+' 0'
		now = time.ticks_ms()
		changed = self.last_owner is not None and self.last_owner != p.phone.secure_links
		self.last_owner = p.phone.secure_links
		if changed:
			self.stop()
			return prefix+'- NO_PHONE 0'
		enhanced = fields[0] == 'KTRD?'
		if not self.valid(now) or self.client != fields[2] or bool(self.trend) != enhanced:
			self.stop()
			self.reset(now,fields[2],enhanced)
		self.poll = now
		if p.read_rssi:
			raw = p.read_link(self.owner)
			now = time.ticks_ms()
			if not self.valid(now):
				self.stop()
				return prefix+'- NO_PHONE 0'
			self.measure(raw,now)
		elif not self.scanning:
			try:
				p.phone.ble.gap_scan(2100,50000,30000,False)
				self.scanning = True
			except OSError:
				self.stop()
				return prefix+'- BUSY 0'
		state = self.state(now)
		return prefix+self.session+' '+state+' '+str(0 if state=='NO_SIGNAL' else self.raw)


class DepartureLink(HandleLink):
	"""Opt-in host. An unsettled crossing never permits a command."""
	guarded=early=settle=direct=False
	drift=fault=None
	def settling(self):
		return self.settle and not self.sent

	def drift_expired(self,at):
		if self.drift is None:return False
		if self.settling():
			if time.ticks_diff(at,self.hold_start)<2000:return False
			self.fault='FAR_TIMEOUT'
		else:
			if time.ticks_diff(at,self.drift)<600:return False
			self.fault='FAR_UNSTABLE'
		return True

	def after_unlock(self,proof,now):
		return (self.phase in ('UNLOCKED','SIDE_UNLOCKED') and self.button and self.state_only
				and self.owner==self.phone.secure_links and self.revision==self.tuner.profile.rev
				and self.token==self.tuner.profile.tag+' '+proof
				and 0<=time.ticks_diff(now,self.confirmed_at)<120000)

	def poll_far(self,now):
		if self.direct:return
		if self.fault or not self.far_sample or time.ticks_diff(now,self.next_read)<0:
			return
		self.next_read=time.ticks_add(now,220)
		raw=self.read_link(self.owner)
		at=time.ticks_ms()
		if not self.in_range():
			self.fault='FAR_EXPIRED'
		elif self.drift_expired(at):
			pass
		elif raw and raw > -self.tuner.profile.far:
			if self.settling():
				if self.hold_start is None:self.hold_start=at
				self.drift=at
				self.recovered=False
				near=raw>=-self.tuner.profile.near
				if near and self.returning:self.fault='FAR_NEAR'
				self.returning=near
				self.drift_expired(at)
			elif not self.guarded or raw+self.tuner.profile.far>=3 or self.drift is not None:
				self.fault='FAR_RETURN'
			else:
				self.drift=at
				self.recovered=False
		elif self.drift is not None:
			self.returning=False
			valid=-100<=raw<0
			if valid and self.recovered:
				self.drift=None
				self.far_sample=(at,raw)
			self.recovered=valid
		elif -100<=raw<0:
			self.far_sample=(at,raw)
		if self.fault:self.far_sample=()

	def far_status(self):
		if not self.in_range():
			self.finish((self.fault or 'FAR_EXPIRED') if self.guarded else 'NO_RANGE')
			return True
		if self.drift is None:return False
		if self.drift_expired(time.ticks_ms()):
			self.finish(self.fault)
		return True

	def in_range(self):
		# FAR4 consumes a fresh, stable crossing once. Connection identity and
		# the bounded transaction remain valid; RSSI is no longer a veto.
		if self.direct:
			return (bool(self.far_sample) and self.trusted() and not self.tuner.mode
					and self.owner==self.phone.secure_links and self.revision==self.tuner.profile.rev
					and 0<=time.ticks_diff(time.ticks_ms(),self.direct_at)<30000)
		if self.far_sample is not None:
			return bool(self.far_sample) and 0<=time.ticks_diff(time.ticks_ms(),self.far_sample[0])<=3000
		if not (self.bits & 48):
			return self.press_signal()
		if self.bits & 32 or (self.bits & 18) == 18:
			if self.previous is None or self.last is None:
				return False
			now = time.ticks_ms()
			return (time.ticks_diff(self.last[0],self.previous[0]) >= 400
					and self.last[1] - self.previous[1] < 3 and
					all(0 <= time.ticks_diff(now,s[0]) <= 3000 and s[1] <= -self.tuner.profile.far
						for s in (self.previous,self.last)))
		return self.near(3 if self.assisted and self.bits == 17 else 0)



class SleepReview(RangeWatch):
    # The only allowed result is a journal row. No control path or replay.
    def __init__(self,rest):
        super().__init__(rest.link)
        self.r=rest
        self.kind=self.last=None
        self.reading=False

    def arm(self,line):
        p=self.link
        now=time.ticks_ms()
        if (not self.r.extra or not p.token or self.last==p.token or self.kind or p.busy() or p.unlocking
                or not p.state_only or not p.bits&2 or not p.trusted()
                or p.owner!=p.phone.secure_links or p.revision!=p.tuner.profile.rev
                or self.r.fault or self.r.driving or not p.vehicle.material or p.retry_key is not p.vehicle.material
                or not p.read_rssi or not 0<=time.ticks_diff(now,p.ended)<=1500
                or p.phase not in ('FINAL_OFF','FINAL_LOCK','LOCKED','LOCKED_OFF','LOCKED_OFF_REJECTED',
                                    'REJECTED','AUTH_FAILED','UNCONFIRMED','LOCKED_OFF_UNCONFIRMED')):
            return 'KERR CHECK'
        kind='M' if p.button else 'A'
        if line!='KRV '+p.token+' '+kind:return 'KERR CHECK'
        self.reset(p.ended,'review')
        self.kind=kind
        self.last=p.token
        self.key=p.vehicle.material
        self.away=False
        self.far=not p.button
        self.value='-'
        self.ready=None
        self.signal=0
        return 'KRV '+p.token+' OK'

    def end(self,why):
        if not self.kind:return
        kind=self.kind
        self.kind=None
        r=self.r
        if self.reading:
            self.reading=False
            if r.vehicle.reader is self.reader:r.vehicle.disconnect()
        if why:
            ms=max(0,min(999999,time.ticks_diff(time.ticks_ms(),self.start)))
            r.events.add([r.wall,'RV',self.signal,kind+why,str(ms)+'.'+self.value])

    def tick(self,now,free):
        if not self.kind:return
        r=self.r
        p=self.link
        if not self.valid(now):return self.end('LOST')
        # Only the independent approach sets 'started' in solo mode. It can
        # reach stable near before the review's slower sample. Keep the stop time.
        approach=r.started is not None
        if (r.fault or r.driving or self.key is not r.vehicle.material or p.token!=self.last
                or not free or approach and not (r.solo and self.far)):return self.end('CHANGE')
        if approach:
            self.signal=r.signal
            return self.end('BACK')
        if r.host is None:self.away=True
        age=time.ticks_diff(now,self.start)
        if age<0 or age>133000:return self.end('LATE')
        if time.ticks_diff(now,self.poll)>=400:
            self.poll=now
            self.signal=p.read_link(self.owner)
            now=time.ticks_ms()
            if not self.valid(now):return self.end('LOST')
            age=time.ticks_diff(now,self.start)
            if age<0 or age>133000:return self.end('LATE')
            self.measure(self.signal,now)
            if self.departing(now):self.far=True
            if self.far and self.state(now)=='NEAR':return self.end('BACK')
        if age<120000:return
        if r.host is not None:
            # Give the live host its normal review window. A final heartbeat
            # just before sleep may expire while this window is still open.
            if self.reading or age>=121800:self.end('HOST' if self.reading or self.away else None)
            return
        if not self.departing(now) or self.signal>-p.tuner.profile.far:return self.end('WEAK')
        self.inspect(now,age)

    def inspect(self,now,age):
        r=self.r
        v=r.vehicle
        if not self.reading:
            if age>121800:return self.end('LATE')
            if (v.handle is not None or v.deadline is not None or r.owned or r.tail is not None
                    or r.air and r.air.on or self.link.prep and self.link.prep.active):
                return self.end('BUSY')
            self.reading=True
            try:v.connect()
            finally:self.reader=v.reader
        elif v.reader is not self.reader:return self.end('AUTH')
        elif v.state=='READY' and v.handle is not None:
            if self.ready is None:self.ready=now
            if time.ticks_diff(now,self.ready)>=3000:return self.end('READ')
        elif age>130000:return self.end('AUTH')
