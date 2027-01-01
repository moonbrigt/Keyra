"""Physical press, automatic actions and post-command feedback."""
import time
from handle import DepartureLink, RangeWatch, nonce


REVIEW = ('36','38')
# 64: lock last
ORDERED = ('86','90','94')
AUTO = ('17','18','22','26','30') + REVIEW + ORDERED
NEXT = ('BEFORE','OFF_ACK','OFF_DENIED','OFF_SKIP','OFF_UNKNOWN','WIN_ACK','WIN_DENIED')
READ = ('RETRY_CHECK','VERIFY','VERIFY_LOCK','VERIFY_UNLOCK','CHECK_OFF','AFTER_WINDOWS') + NEXT


class PowerLink(DepartureLink):
	far_sample=check_lock=None
	prep=None
	departure_v2=False
	def __init__(self, tuner, vehicle):
		super().__init__(tuner, vehicle)
		self.sent = False
		self.lock_confirmed = False
		self.off_sample = None
		self.range = RangeWatch(self)
		self.assisted = self.next_assisted = False
		self.auto_ticket = None
		self.reverse = None
		self.button = self.next_button = False
		self.state_only = self.next_state_only = False
		self.unlock_any = self.next_unlock_any = False

	def irq(self, event, data):
		super().irq(event,data)
		self.range.irq(event,data)

	def busy(self):
		return self.phase in READ or self.phase in ('RETRY_WAIT','CONNECTING','PROXIMITY','LOCKING','UNLOCKING',
				'CLOSING','POWERING','WINDOWING')

	def retry(self, now, cause):
		# Only this transaction knows whether any actuator write was attempted.
		if (not self.departure_v2 or self.sent or self.retries or not self.in_range()
				or self.vehicle.material is not self.retry_key):return False
		self.retries=1
		self.retry_cause=cause
		if self.owned:self.vehicle.disconnect()
		self.phase='RETRY_WAIT'
		self.deadline=time.ticks_add(now,800)
		return True

	def response(self):
		return 'KHA2 ' + self.token + ' ' + self.phase

	def uncertain(self):
		if self.phase == 'CLOSING':
			return 'WINDOW_UNCONFIRMED'
		return 'LOCKED_OFF_UNCONFIRMED' if self.lock_confirmed and self.bits & 4 else 'UNCONFIRMED'

	def report(self, value, expected=None, pending=False):
		if self.departure_v2 and self.vehicle.material is not self.retry_key:return 'CHANGED'
		choosing = self.button and not self.sent
		if value[0]=='R' and self.button and self.state_only and (choosing or (self.unlock_any and self.phase=='VERIFY_UNLOCK')):
			value='X'+value[1:]
		why = self.validate_report(value, pending or choosing,
								   (self.bits & 18) == 18 or (self.unlock_any and self.unlocking)
								   or (self.button and not self.unlocking and not self.sent),
								   state_only=self.state_only)
		if why:
			return why
		if self.bits & 32 and value[0] not in 'LU':
			return 'UNKNOWN'
		if not choosing and not pending and expected is not None and value[0] != expected:
			return 'CHANGED'
		return None

	def choose_unlock(self, value):
		return bool(self.bits & 1) and value[0]=='L' and (self.unlock_any or value[4]=='D')

	def initial_check(self, value):
		why = self.report(value, self.initial)
		if why:
			return why
		if self.button:
			if self.reverse and self.reverse[2] and value[0]=='X' and time.ticks_diff(self.cool,time.ticks_ms())>0:
				return 'COOLDOWN'
			if self.unlocking != self.choose_unlock(value):
				return 'CHANGED'
			if self.unlocking or self.bits & 2:
				return None
			return 'POWERED' if value[0]=='L' else 'DISABLED'
		if self.bits & 32:
			return None if value[4]=='A' and self.initial==('L' if self.bits==36 else 'U') else 'CHANGED'
		if self.bits == 8:
			return None
		if self.check_lock:
			return None if self.initial==self.check_lock else 'CHANGED'
		if self.bits & 16:
			if self.initial != ('L' if self.bits == 17 else 'U'):
				return 'CHANGED'
		if self.initial == 'L':
			if not self.bits & 1:
				return 'DISABLED'
			if not self.unlock_any and value[4] != 'D':
				return 'POWERED'
		elif not self.bits & 2:
			return 'DISABLED'
		return None

	def finish(self, state):
		self.ended=time.ticks_ms()
		self.far_sample=None
		confirmed=self.button and self.state_only and state in ('LOCKED','LOCKED_OFF','UNLOCKED','SIDE_UNLOCKED')
		if self.prep:self.prep.finish(confirmed or (self.bits==17 and state=='UNLOCKED'))
		if confirmed:
			self.confirmed_at=self.press_at
			self.reverse = (self.unlocking,time.ticks_add(time.ticks_ms(),1000),state=='SIDE_UNLOCKED')
		super().finish(state)

	def cooldown(self, now):
		if self.cool is None or time.ticks_diff(now, self.cool) >= 0:
			return None
		if self.early:return None
		if self.button and self.state_only and self.reverse and self.unlocking != self.reverse[0]:
			return 'PRESS_WAIT' if time.ticks_diff(self.press_at, self.reverse[1]) < 0 else None
		return 'COOLDOWN'

	def verify(self, now):
		self.phase = 'VERIFY'
		self.deadline = time.ticks_add(now, 700)

	def send(self, command, now):
		self.sent = True
		self.reverse = None
		self.cool = time.ticks_add(now, 30000)
		try:
			accepted = self.vehicle.act(command)
		except (ValueError, OSError):
			self.finish(self.uncertain())
			return
		if not accepted:
			self.finish('LOCKED_OFF_REJECTED' if command == 9 and self.lock_confirmed else 'REJECTED')
			return
		self.phase = {5:'UNLOCKING',7:'LOCKING',9:'CHECK_OFF',12:'CLOSING'}[command]
		if self.bits & 64 and command != 7:
			self.phase = 'POWERING' if command == 9 else 'WINDOWING'
		self.deadline = time.ticks_add(now, 8000 if command == 9 else 6500)
		self.off_sample = None

	def advance(self, value, now):
		step = self.phase
		if self.tuner.mode or not self.in_range():
			self.finish('NO_RANGE')
		elif step == 'VERIFY':
			self.phase = 'BEFORE'
			self.extra_at = now
			self.deadline = time.ticks_add(now,1500)
		elif step == 'BEFORE' and time.ticks_diff(now,self.extra_at) < 200:
			return
		elif step == 'BEFORE' and self.bits & 4:
			if value[4] == 'A':
				self.send(9,now)
			else:
				self.phase = 'OFF_SKIP' if value[4]=='D' else 'OFF_UNKNOWN'
				self.deadline = time.ticks_add(now,1500)
		elif self.bits & 8 and step not in ('WIN_ACK','WIN_DENIED'):
			self.send(12,now)
		elif self.check_lock=='L':
			self.finish('REVIEW_DONE')
		else:
			self.extra_at = None
			self.send(7,now)

	def after_lock(self, value, now):
		if self.bits & 48 and self.bits & 12:
			if self.bits & 64 and value[4]!='D':
				self.off_sample = None
			if self.extra_at is None:
				if self.bits & 64 and value[4]=='D':
					self.off_sample = now
				self.extra_at = now
				return
			if time.ticks_diff(now,self.extra_at) < 200:
				return
			if self.bits & 64:
				self.finish('FINAL_OFF' if self.off_sample is not None else 'FINAL_LOCK')
				return
			if self.phase == 'VERIFY_LOCK' and self.bits & 8:
				self.send(12, now)
				return
		if not self.bits & 4:
			self.finish('WINDOW_ACCEPTED' if self.bits & 8 else 'LOCKED')
		elif value[4] == 'D':
			self.phase = 'CHECK_OFF'
			self.off_sample = now
			self.deadline = time.ticks_add(now,8000)
		elif value[4] == 'A':
			if self.bits & 32 and not self.in_range():
				self.finish('LOCKED_OFF_UNCONFIRMED')
				return
			self.send(9, now)
		else:
			self.finish('LOCKED_OFF_UNCONFIRMED')

	def tick(self):
		if self.range.session and not self.range.valid(time.ticks_ms()):
			self.range.stop()
		if not self.busy():
			return
		now = time.ticks_ms()
		if self.far_sample is None:self.poll_link(now)
		else:self.poll_far(now)
		now = time.ticks_ms()
		v = self.vehicle
		if (not self.trusted() or self.owner != self.phone.secure_links or self.tuner.mode
				or self.revision != self.tuner.profile.rev):
			if self.guarded and not self.trusted() and self.phase not in ('LOCKING','VERIFY_LOCK'):
				self.finish('PHONE_LOST')
			else:
				self.finish(self.uncertain() if self.sent else 'CHANGED')
			return
		if self.departure_v2:
			if self.vehicle.material is not self.retry_key or not self.in_range():
				self.finish(self.uncertain() if self.sent else 'CHANGED')
				return
			if self.phase=='RETRY_WAIT':
				if time.ticks_diff(now,self.deadline)>=0:
					self.phase='RETRY_CHECK'
					self.deadline=time.ticks_add(now,700)
				return
		if time.ticks_diff(now, self.deadline) >= 0:
			if (self.phase=='CONNECTING' and v.state in ('SCANNING','FOUND','CONNECTING','SERVICES','CHARACTERISTICS',
					'DESCRIPTORS','NOTIFICATIONS','SUBSCRIBING','WAKING','RANDOM','AUTHENTICATING','TIMEOUT','CAR_NOT_FOUND')
					and self.retry(now,'TIMEOUT')):return
			self.finish(self.uncertain() if self.sent else ('NO_RANGE' if self.phase == 'PROXIMITY' else 'EXPIRED'))
			return
		if self.phase == 'CONNECTING':
			if self.far_sample is not None and self.far_status():
				return
			elif v.state == 'READY':
				if self.bits != 8 and self.far_sample is None:
					self.scan_signal(now)
				else:
					self.verify(now)
			elif v.state not in ('SCANNING','FOUND','CONNECTING','SERVICES','CHARACTERISTICS',
								 'DESCRIPTORS','NOTIFICATIONS','SUBSCRIBING','WAKING','RANDOM','AUTHENTICATING'):
				if v.state in ('TIMEOUT','CAR_NOT_FOUND') and self.retry(now,v.state):return
				self.finish('AUTH_FAILED')
		elif self.phase == 'PROXIMITY' and self.in_range():
			self.verify(now)
		elif self.phase in ('LOCKING','UNLOCKING'):
			expected = 'LOCKED' if self.phase == 'LOCKING' else 'UNLOCKED'
			if v.state == 'READY' and v.result == expected:
				self.lock_confirmed = expected == 'LOCKED'
				self.phase = 'VERIFY_LOCK' if self.lock_confirmed else 'VERIFY_UNLOCK'
				self.deadline = time.ticks_add(now, 3000)
			elif v.result == 'REJECTED':
				self.finish('REJECTED')
			elif v.state != 'CONTROL':
				self.finish('UNCONFIRMED')
		elif self.phase in ('POWERING','WINDOWING'):
			if v.state == 'CONTROL':
				return
			off = self.phase == 'POWERING'
			if v.state != 'READY' or v.result not in ('REJECTED','POWER_ACK' if off else 'WINDOW_ACK'):
				self.finish('UNCONFIRMED')
			else:
				self.phase = ('OFF_' if off else 'WIN_') + ('DENIED' if v.result=='REJECTED' else 'ACK')
				self.deadline = time.ticks_add(now,1500)
		elif self.phase == 'CLOSING':
			if v.state == 'READY' and v.result == 'WINDOW_ACK':
				if self.bits & 4:
					self.phase = 'AFTER_WINDOWS'
					self.extra_at = None
					self.deadline = time.ticks_add(now,3000)
				else:
					self.finish('WINDOW_ACCEPTED')
			elif v.result == 'REJECTED':
				self.finish('WINDOW_REJECTED')
			elif v.state != 'CONTROL':
				self.finish('WINDOW_UNCONFIRMED')
		elif self.phase == 'CHECK_OFF' and v.result == 'REJECTED':
			self.finish('LOCKED_OFF_REJECTED' if self.lock_confirmed else 'POWER_REJECTED')

	def usb(self, line):
		now = time.ticks_ms()
		if line == 'KHM2?' or line.startswith('KHM2? '):
			if self.busy() or self.vehicle.state == 'CONTROL':
				return 'KERR BUSY'
			self.far_sample=None
			self.pending = self.auto_ticket = None
			self.next_assisted = False
			self.press_owner = self.phone.secure_links
			again=line.startswith('KHM2? AGAIN ')
			self.settle=line.startswith('KHM2? FAR3 ')
			self.departure_v2=line.startswith('KHM2? FAR5 ')
			self.retries=self.reused=0
			self.retry_cause='NONE'
			self.trigger=0
			self.threshold=-self.tuner.profile.far if self.departure_v2 else 0
			self.direct=self.departure_v2 or line.startswith('KHM2? FAR4 ')
			self.direct_at=now
			self.hold_start=None
			self.recovered=self.returning=False
			self.guarded=again or self.settle or self.direct or line.startswith('KHM2? FAR ')
			self.check_lock=None
			self.early=False
			self.drift=self.fault=None
			if self.guarded:
				f=line.split(' ')
				if not self.read_rssi or len(f) not in (5,6) or f[4] not in ('18',)+ORDERED:
					return 'KERR CHECK'
				if self.direct and len(f)!=5:return 'KERR CHECK'
				if again:
					if len(f)!=6 or f[5] not in ('U','L') or (f[5]=='L' and f[4]=='18'):return 'KERR CHECK'
					self.check_lock=f[5]
				elif len(f)==6:
					if not self.after_unlock(f[5],now):return 'KERR EXIT'
					self.early=True
				line='KHM2? STATE '+' '.join(f[2:5])
			self.next_unlock_any = line.startswith('KHM2? STATEU ')
			if self.next_unlock_any:
				if line != 'KHM2? STATEU BUTTON' and not line.endswith(' 17'):
					return 'KERR STALE'
				line = 'KHM2? STATE' + line[len('KHM2? STATEU'):]
			self.next_state_only = line == 'KHM2? STATE' or line.startswith('KHM2? STATE ')
			if self.next_state_only:
				line = 'KHM2?' + line[len('KHM2? STATE'):]
			self.next_button = line == 'KHM2? BUTTON'
			self.press_at = now
			if not self.next_button and line not in ('KHM2?', 'KHM2? PRESS'):
				f = line.split(' ')
				if (len(f)!=4 or f[1]!=self.tuner.profile.tag or f[2]!=self.range.session
						or f[3] not in AUTO or (f[3] in ORDERED and not self.next_state_only)
						or (not self.range.departing(now) if f[3] in REVIEW or again
							else self.range.state(now)!=('NEAR' if f[3]=='17' else 'FAR'))):
					return 'KERR STALE'
				if again and self.range.raw > -self.tuner.profile.far:return 'KERR STALE'
				if f[3] == '17' and self.range.assisted():
					if not self.next_unlock_any or not self.read_rssi:
						return 'KERR STALE'
					self.next_assisted = True
				if self.read_rssi and self.next_state_only and (f[3]=='18' or f[3] in ORDERED):
					self.far_sample=(self.range.at,self.range.raw)
					self.trigger=self.range.raw
					self.next_read=now
				self.auto_ticket = (f[3],self.phone.secure_links,self.tuner.profile.rev)
			self.range.stop()
			self.pending = self.tuner.profile.tag + ' ' + nonce()
			self.until = time.ticks_add(now, 700)
			return 'KHT2 ' + self.pending
		if line.startswith('KDT5 '):
			if not self.departure_v2 or line[5:]!=self.token:return 'KERR STALE'
			return 'KDT5 '+self.token+' '+self.phase+' %d %d %d %d '%(self.reused,self.retries,self.trigger,self.threshold)+self.retry_cause
		if line.startswith('KHS2 '):
			return self.response() if line[5:] == self.token else 'KERR STALE'
		if line.startswith('KHX2 '):
			if line[5:] != self.token:
				return 'KERR STALE'
			if self.busy():
				self.finish(self.uncertain() if self.sent else 'CANCELLED')
			return self.response()
		fields = line.split(' ')
		if (len(fields) != 5 or fields[3] not in ('1','2','3','6','7','8') + AUTO
				or fields[0] not in ('KHM2','KHF2')):
			return 'KERR CHECK'
		state_only = self.next_state_only if fields[0] == 'KHM2' else self.state_only
		if fields[0]=='KHF2' and self.phase=='PHONE_LOST' and fields[1]+' '+fields[2]==self.token:
			return self.response()
		if fields[0]=='KHF2' and fields[3] in ORDERED:
			if fields[4][5:] != ':'+self.phase:
				return 'KERR STALE'
			fields[4] = fields[4][:5]
		if len(fields[4]) != (5 if state_only else 22):
			return 'KERR CHECK'
		tag = fields[1] + ' ' + fields[2]
		value = fields[4]
		if fields[0] == 'KHM2':
			if self.busy() or self.pending != tag or time.ticks_diff(now, self.until) >= 0:
				return 'KERR STALE'
			if self.next_unlock_any and fields[3] not in ('1','3','7','17'):
				self.pending = None
				return 'KERR STALE'
			if self.next_button and fields[3] not in ('1','2','3','6','7'):
				self.pending = None
				return 'KERR STALE'
			if self.press_owner != self.phone.secure_links:
				self.pending = self.auto_ticket = None
				return 'KERR STALE'
			if self.auto_ticket is not None or fields[3] in AUTO:
				if self.auto_ticket != (fields[3],self.phone.secure_links,self.tuner.profile.rev):
					self.pending = self.auto_ticket = None
					return 'KERR STALE'
			self.auto_ticket = None
			self.token, self.pending = tag, None
			self.bits, self.initial = int(fields[3]), value[0]
			self.assisted = self.next_assisted
			self.button = self.next_button
			self.state_only = self.next_state_only
			self.unlock_any = self.next_unlock_any
			self.unlocking = self.choose_unlock(value) if self.button else self.initial=='L'
			self.owner, self.revision = self.phone.secure_links, self.tuner.profile.rev
			self.sent = self.lock_confirmed = False
			self.retry_key=self.vehicle.material
			self.extra_at = self.side_at = None
			why = self.initial_check(value)
			delay = self.cooldown(now)
			if why:
				self.finish(why)
			elif self.bits == 8 and value[4] == 'D':
				self.finish('ALREADY_OFF')
			elif delay:
				self.finish(delay)
			elif self.prep and self.prep.claim(now):
				pass
			elif self.vehicle.state in ('CONTROL','READY') or self.vehicle.handle is not None:
				if not self.retry(now,'BUSY'):self.finish('BUSY')
			else:
				self.phase = 'CONNECTING'
				self.deadline = time.ticks_add(now, 15000)
				self.owned = True
				self.vehicle.connect(self.button)
		elif fields[0] == 'KHF2':
			if tag != self.token or int(fields[3]) != self.bits or self.phase not in READ:
				return 'KERR STALE'
			if time.ticks_diff(now, self.deadline) >= 0:
				self.finish(self.uncertain() if self.sent else 'EXPIRED')
				return self.response()
			expected = 'L' if self.phase == 'VERIFY_LOCK' or self.lock_confirmed else 'U' if self.phase == 'VERIFY_UNLOCK' else self.initial
			pending = self.phase in ('VERIFY_LOCK','VERIFY_UNLOCK')
			why = self.report(value, expected, pending)
			if why:
				self.finish(self.uncertain() if self.sent else why)
			elif self.phase=='RETRY_CHECK':
				if not self.departure_v2 or self.sent or not self.in_range():self.finish('CHANGED')
				elif self.vehicle.handle is not None or self.vehicle.state in ('READY','CONTROL'):self.finish('BUSY')
				else:
					self.phase='CONNECTING'
					self.deadline=time.ticks_add(now,15000)
					self.owned=True
					self.vehicle.connect(False)
			elif self.phase=='VERIFY_UNLOCK' and value[0]=='R':
				if self.vehicle.state!='READY':
					self.finish('UNCONFIRMED')
				elif self.side_at is not None and 100<=time.ticks_diff(now,self.side_at)<=500:
					self.finish('SIDE_UNLOCKED')
				else:
					self.side_at=now
			elif pending and value[0] != expected:
				self.side_at=None
				if self.extra_at is not None:
					self.finish(self.uncertain())
			elif self.phase == 'CHECK_OFF':
				if value[4] == 'D':
					if self.off_sample is None:
						self.off_sample = now
					elif time.ticks_diff(now, self.off_sample) >= 200:
						self.finish('LOCKED_OFF' if self.lock_confirmed else 'POWERED_OFF')
				else:
					self.off_sample = None
			elif self.vehicle.state != 'READY':
				self.finish(self.uncertain() if self.sent else 'AUTH_FAILED')
			elif not pending and self.far_sample is not None and self.far_status():
				if self.busy():
					if self.settling():self.deadline=time.ticks_add(now,700)
					return 'KHA2 '+self.token+' FAR_WAIT'
			elif self.bits & 64 and self.phase != 'VERIFY_LOCK':
				self.advance(value,now)
			elif self.phase in ('VERIFY_LOCK','AFTER_WINDOWS'):
				self.after_lock(value,now)
			elif self.phase == 'VERIFY_UNLOCK':
				self.finish('UNLOCKED')
			else:
				why = self.initial_check(value)
				if why:
					self.finish(why)
				elif self.bits == 8 and value[4] == 'D':
					self.finish('ALREADY_OFF')
				elif self.bits != 8 and not self.in_range():
					self.finish('NO_RANGE')
				else:
					self.send(9 if self.bits in (8,36) else 5 if self.unlocking else 7, now)
		else:
			return 'KERR CHECK'
		return self.response()
