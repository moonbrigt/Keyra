"""Combined pairing and DK vehicle firmware. USB configures optional on-board approach."""
import gc
import esp32
import hashlib
import json
import select
import sys
import time
from presence import PresenceProbe
gc.collect()


FIRMWARE_VERSION = '0.6.38-test'


def firmware_version(line, board):
    token = line[6:] if line.startswith('KVER? ') else ''
    if len(token) != 12 or any(c not in '0123456789ABCDEF' for c in token):
        return 'KERR VERSION_REQUEST'
    return 'KVER/1 %s %s KC3_DK %s' % (token, board, FIRMWARE_VERSION)


def validate_key(value):
    if (not isinstance(value, dict) or value.get('schema') != 1 or value.get('family') != 'dk'
            or set(value) != {'schema', 'family', 'vin', 'dk', 'mac', 'key_no'}):
        raise ValueError('KEY_FORMAT')
    if (not isinstance(value['vin'], str) or len(value['vin']) != 17
            or any(x not in 'ABCDEFGHJKLMNPRSTUVWXYZ0123456789' for x in value['vin'])):
        raise ValueError('VIN_FORMAT')
    if not isinstance(value['dk'], str) or len(value['dk']) != 32 or len(bytes.fromhex(value['dk'])) != 16:
        raise ValueError('DK_FORMAT')
    if (not isinstance(value['mac'], str) or len(value['mac']) != 17
            or len(value['mac'].split(':')) != 6 or any(len(x) != 2 for x in value['mac'].split(':'))
            or len(bytes.fromhex(value['mac'].replace(':', ''))) != 6):
        raise ValueError('MAC_FORMAT')
    if type(value['key_no']) is not int or not 0 <= value['key_no'] <= 255:
        raise ValueError('KEY_NUMBER')
    return value


def read_key():
    store = esp32.NVS('c3vehicle')
    try:
        data = bytearray(1024)
        length = store.get_blob('key1', data)
    except OSError as error:
        if error.args[0] == -4354:
            return None
        raise
    if not 32 < length <= len(data):
        raise ValueError('KEY_STORAGE')
    body = bytes(data[32:length])
    if data[:32] != hashlib.sha256(body).digest():
        raise ValueError('KEY_STORAGE')
    return validate_key(json.loads(body))


def write_key(value):
    value = validate_key(value)
    body = json.dumps(value).encode()
    data = hashlib.sha256(body).digest() + body
    store = esp32.NVS('c3vehicle')
    store.set_blob('key1', data)
    store.commit()
    if read_key() != value:
        raise ValueError('KEY_VERIFY')


class NoticeLog:
    """Passive metadata only. No vehicle commands."""
    def __init__(self,r):
        self.r=r
        self.h=None
        self.start=None
        self.pages=[]

    def begin(self,now):
        self.start=now
        r=self.r
        self.wall=r.wall+time.ticks_diff(now,r.clock) if r.wall else 0
        self.h=r.vehicle.handle
        self.pages=['']
        self.n=self.count=0
        self.diffs=[]
        self.prev=None
        self.reader=r.vehicle.reader

    def note(self,code,now,fields=None):
        r=self.r
        if r.review.reading or not (r.mic or r.bits&128) or r.driving or not r.link.trusted():return
        if self.start is None:self.begin(now)
        if self.h!=r.vehicle.handle or self.reader is not r.vehicle.reader:return
        dt=time.ticks_diff(now,self.start)
        if dt<0:return
        # 60 entries/page. Keep counting if the bounded buffer fills.
        if self.n<960:
            if len(self.pages[-1])==360:self.pages.append('')
            self.pages[-1]+=code+'%04X'%min(65535,dt)
        self.n=min(65535,self.n+1)
        if code=='3D' and fields is not None:
            if self.count<80:
                if self.count%10==0:self.diffs.append('')
                mask=''.join('%02X'%(a^b) for a,b in zip(self.prev or fields,fields))
                self.diffs[-1]+='%04X'%min(65535,dt)+mask
                self.prev=fields
            self.count=min(65535,self.count+1)

    def tick(self,now):
        r=self.r
        v=r.vehicle
        try:r.audit(now)
        except (ValueError,MemoryError,OSError):r.gap=None
        live=((r.mic or r.bits&128) and not r.driving and r.link.trusted()
              and v.state in ('READY','CONTROL') and v.handle is not None)
        if self.start is None:
            if live and (r.span is not None or r.started is not None or r.tail is not None):self.begin(now)
            return
        if r.pending or r.link.busy():return
        age=time.ticks_diff(now,self.start)
        if live and self.h==v.handle and self.reader is v.reader and 0<=age<20000:return
        self.start=None
        self.prev=self.reader=None
        for kind,count,pages in (('ALL',self.n,self.pages),('D3',self.count,self.diffs)):
            for i,page in enumerate(pages):
                row='%04X%04X%02X'%(max(0,min(65535,age)),count,i)+page
                r.events.add([self.wall,'SCAN',0,kind,row])
        self.pages=[]
        self.diffs=[]


def run_board():
    # Reserve BLE resources before the large application modules are compiled.
    # The radio stays silent until all handlers and the controller are ready.
    from provision import Provision, PhoneBook
    gc.collect()
    presence = PresenceProbe(migrate_legacy=True, book=PhoneBook(), defer_advertise=True)
    PresenceProbe.stage = 8
    gc.collect()
    from vehicle import Vehicle, PressPrep, Broadcast
    gc.collect()
    from tuning import Tuner, WifiTrial
    gc.collect()
    from handle import HandleLink
    gc.collect()
    from power import PowerLink
    gc.collect()
    # Keep the board name used by the original desktop pairing workflow.
    presence.label = presence.label.replace('Keyra-P-', 'Keyra-C3-')
    presence.ble.config(gap_name=presence.label)
    name = presence.label.encode()
    presence.packet = (b'\x02\x01\x06\x03\x03\x12\x18\x03\x19\xc0\x03'
                       + bytes((len(name) + 1, 9)) + name)
    try:
        material = read_key()
        storage_ok = True
    except (ValueError, OSError):
        material = None
        storage_ok = False
    vehicle = Vehicle(presence.ble, material)
    if not storage_ok:
        vehicle.state = 'KEY_STORAGE_ERROR'
    tuner = Tuner(presence)
    link = HandleLink(tuner, vehicle)
    power = PowerLink(tuner, vehicle)
    prep = PressPrep(power)
    import keyra_rssi
    link.read_rssi = power.read_rssi = keyra_rssi.read
    PresenceProbe.stage = 9
    gc.collect()
    # A missing module or allocation failure is an incomplete boot, not a functioning offline key.
    from rest import RestWatch, Events
    gc.collect()
    try:
        rest=RestWatch(power,esp32.NVS('krest1'),Events('/krest1'))
        # On migration let the new client confirm configuration before arming.
        if rest.solo and not rest.bits&128:
            rest.solo=False
            rest.bits=0
        rest.wifi=WifiTrial(rest)
        rest.trace=NoticeLog(rest)
        rest.air=Broadcast(rest)
        vehicle.notice=rest.trace.note
    except (OSError,ValueError):
        # Keep basic USB and mobile pairing if the existing event store is unavailable.
        rest=None

    def provision_available():
        return (not tuner.mode and not presence.book.active() and not link.busy() and not power.busy()
                and vehicle.handle is None and vehicle.deadline is None
                and presence.state not in ('OPEN', 'LINK', 'WAIT', 'COMPARE', 'SAVING'))

    def provision_applied(value):
        nonlocal material
        material = value
        vehicle.material = value
        vehicle.state, vehicle.result = 'IDLE', 'NONE'

    provision = Provision(tuner.profile.tag, read_key, write_key, provision_available, provision_applied)
    tuner.can_open = lambda: not provision.active() and provision_available()

    def irq(event, data):
        result = presence.irq(event, data)
        link.irq(event, data)
        power.irq(event, data)
        if rest and rest.air.on:rest.air.irq(event,data)
        vehicle.irq(event, data)
        return result
    presence.ble.irq(irq)
    # Register both listeners before a paired phone can reconnect.
    if presence.saved and presence.handle is None:
        presence.advertise()

    def status():
        frame = dict(version=1, monitor=True, rest=rest is not None, state_only=True, unlock_any=True, trend=True, timing=True, side_ack=True, prep=True, seq=True, far2=True, far3=True, warm=True, board=presence.label,
            has_key=material is not None, vin_tail=material['vin'][-6:] if material else '',
            protocol='dk' if material else '', phone=presence.state, paired=presence.saved,
            vehicle=(('PREPARED' if vehicle.state=='READY' else 'PREPARING') if prep.active else vehicle.state),
            result=vehicle.result, solo=rest is not None, hold=bool(rest and rest.driving), n22=(2 if rest and rest.bits&128 else 1), all24=bool(rest and rest.trace and vehicle.notice), m23=((5 if rest.adv else 4 if rest.mic else 3) if rest and rest.trace and rest.air else 1), automatic=bool(rest and rest.solo is True))
        if rest:
            frame['g']=1 if rest.bits==4096 else 0
            # Independent opt-in, advertised even when the legacy trend hint is omitted.
            frame['t']=rest.bits>>2&1
        if presence.book:
            frame['phones'] = presence.book.info()
            # -1 is a pending advertising retry. Other values are KD29 diagnostic
            # flags only, never the comparison digits, phone address or identity.
            frame['p'] = -1 if presence.next_adv is not None else presence.diag
        wire=json.dumps(frame).replace(': ',':').replace(', ',',')
        # Preserve the 512 byte legacy reader. Control receipts travel separately.
        if len(wire)>499:
            del frame['result']
            if rest:del frame['trend']
            wire=json.dumps(frame).replace(': ',':').replace(', ',',')
        # Capability only if it fits the legacy 512-byte envelope.
        if len(wire)<=499:wire=wire[:-1]+',"q":1}'
        return 'KCAR/1 ' + wire

    def command(line):
        if rest and rest.bits==4096 and line.startswith(('KHM','KHF','KHS','KRV ','KPRE ','KCAR LOCK','KCAR UNLOCK')):
            return 'KERR BUSY'
        if line.startswith('KREST ') and line.split(' ')[3:4] in (['4096'],['8192']):
            if link.busy() or power.busy() or presence.book.active() or provision.active() or tuner.mode:
                return 'KERR BUSY'
            prep.cancel()
            power.range.stop()
            link.pending=power.pending=power.auto_ticket=None
        if rest and rest.wifi and rest.wifi.w is not None and line.startswith(('KHM2?','KHM?','KCAR ','KPH ','KSET','KMODE','KKEY ','KC3 ')):
            try:rest.wifi.end('BUSY')
            except Exception:rest.wifi.ap=None
        if rest and rest.wifi and line.startswith('KNET '):
            try:return rest.wifi.usb(line)
            except (OSError,MemoryError,ValueError):return 'KERR CHECK'
        if rest:
            if line.startswith('KRV '):return rest.review.arm(line)
            if rest.review.kind and line.startswith(('KHM2?','KHM?','KHB?','KCAR ','KPH ','KKEY ','KC3 ','KSET','KMODE')):
                rest.review.end('CHANGE')
            elif rest.review.reading and line.startswith(('KCAR?', 'KPRE ', 'KTRD?', 'KOBS?', 'KRNG?')):
                rest.review.end('HOST')
        if line.startswith('KD29? ') and len(line)==18 and all(c in '0123456789ABCDEF' for c in line[6:]):
            return 'KD29 %s %s %02X' % (line[6:],tuner.profile.tag,presence.diag)
        if line.startswith('KREST '):
            if not rest:return 'KERR CHECK'
            try:
                out=rest.usb(line)
                if rest.wifi and rest.wifi.ap and out.startswith('KREST ') and line.endswith(' 0 0 0 0'):
                    rest.wifi.stop('IDLE')
                return out
            except (OSError,ValueError,MemoryError):return 'KERR CHECK'
        if rest and line.startswith(('KCAR','KPH ','KKEY ','KC3','KSET','KMODE','KHM','KPRE ','KTRD? ','KRNG? ','KOBS? ','KGET?')):
            rest.online()
        solo=rest and rest.solo is True
        if solo and rest.interrupt(line):return 'KERR BUSY'
        if line.startswith('KVER'):
            return firmware_version(line, tuner.profile.tag)
        if line.startswith('KFD? '):
            f=line.split(' ')
            if (len(f) not in (3,4) or (len(f)==4 and f[3]!='2') or f[1]!=tuner.profile.tag or len(f[2])!=12
                    or any(c not in '0123456789ABCDEF' for c in f[2])):return 'KERR CHECK'
            return 'KFD '+f[1]+' '+f[2]+(' 2' if len(f)==4 else ' 1')
        book = presence.book
        if line.startswith('KPRE '):
            allowed=(not tuner.mode and not (book and (book.locked or book.active()))
                     and not provision.active() and not link.busy() and not power.busy()
                     and (prep.active or provision_available()))
            trace=line.endswith(' ON P23')
            reply=prep.update(line[:-4] if trace else line,allowed)
            if trace and reply.startswith('KPRE '):
                try:return reply+vehicle.trace23()
                except (ValueError,TypeError,MemoryError):pass
            return reply
        if prep.active and line.startswith(('KCAR LOCK','KCAR UNLOCK','KCAR CONNECT')):
            return 'KERR BUSY'
        if line.startswith(('KPH ','KKEY ','KC3 ','KSET','KMODE','KHM?','KCAR DISCONNECT')):
            prep.cancel()
        if book and line.startswith('KPH '):
            if provision.active() or tuner.mode or link.busy() or power.busy():
                return 'KERR BUSY'
            power.range.stop()
            link.pending = power.pending = power.auto_ticket = None
            return book.usb(line, tuner, provision_available()) or status()
        if book and (book.active() or book.locked):
            if (line not in ('KGET?', 'KC3?', 'KCAR?', 'KC3P?') and
                    not (book.phase == 'PAIR' and line.startswith(('KC3 YES ', 'KC3 COMPARE ', 'KC3 CANCEL ')))):
                return 'KERR BUSY'
        if book and line.startswith('KC3 OPEN '):
            return 'KERR CHECK'
        if line.startswith(('KTRD? ','KOBS? ','KRNG? ')):
            ranging=not provision.active() and (prep.active or (solo and (rest.owned or rest.tail is not None)) or provision_available())
        if line.startswith('KTRD? '):
            return tuner.trend.observe(power.range, line, ranging)
        if line.startswith('KOBS? '):
            return power.range.observe(line, ranging)
        if line.startswith('KRNG? '):
            return power.range.sample(line, ranging)
        if line.startswith(('KCAR ','KKEY ','KC3 ','KSET','KMODE','KHM?')):
            power.range.stop()
        if line.startswith('KKEY'):
            return provision.usb(line)
        if provision.active() and line not in ('KCAR?', 'KC3?', 'KC3P?', 'KGET?'):
            return 'KERR BUSY'
        if tuner.mode:
            return tuner.usb(line)
        if line.startswith('KTS2 '):
            if link.busy() or not power.button or line[5:] != power.token:
                return 'KERR STALE'
            return 'KTS2 ' + power.response()[5:] + ' ' + vehicle.timings()
        version2 = line == 'KHM2?' or line.startswith(('KHM2? ', 'KHM2 ', 'KHF2 ', 'KHS2 ', 'KHX2 ', 'KDT5 '))
        if version2:
            if link.busy():return 'KERR BUSY'
            if line.startswith('KHM2?'):
                line=prep.challenge(line)
            reply=power.usb(line)
            if line.startswith('KHM2 '):prep.ticket=None
            return reply
        if power.busy() and line not in ('KCAR?', 'KC3?', 'KC3P?', 'KGET?'):
            return 'KERR BUSY'
        if line in ('KHM?', 'KHB?') or line.startswith(('KHM ', 'KHF ', 'KHS ', 'KHX ')):
            return link.usb(line)
        if line == 'KGET?' or line == 'KHT?' or line.startswith('KHP '):
            return tuner.usb(line)
        if link.busy() and line not in ('KCAR?', 'KC3?', 'KC3P?'):
            return 'KERR BUSY'
        if line.startswith('KSET') or line in ('KMODE', 'KEXIT'):
            return tuner.usb(line)
        if line == 'KC3P?':
            return presence.status()
        if line == 'KCAR?':
            return status()
        if line in ('KCAR CONNECT', 'KCAR DISCONNECT', 'KCAR UNLOCK', 'KCAR LOCK'):
            if line == 'KCAR CONNECT':
                vehicle.connect(manual=True)
            elif line == 'KCAR DISCONNECT':
                vehicle.disconnect()
            else:
                vehicle.act(5 if line == 'KCAR UNLOCK' else 7)
            return status()
        if line == 'KC3?' or line.startswith('KC3 '):
            answer = presence.command(line.replace('KC3', 'KC3P', 1))
            if answer is None:
                return None
            if answer.startswith('KC3P/C '):
                return answer.replace('KC3P/C ', 'KC3/C ', 1)
            state = 'PAIRED' if presence.saved else presence.state
            return 'KC3/1 %s %s %s' % (presence.label, state, presence.token or '-')
        return None

    PresenceProbe.stage = 0
    poll = None
    retry = None
    buffer = bytearray()
    overflow = False
    while True:
        try:
            presence.book.tick(tuner.pin)
            tuner.tick()
            prep.tick(time.ticks_ms())
            if not tuner.mode:
                vehicle.tick()
                link.tick()
                power.tick()
            now=time.ticks_ms()
            if rest:
                try:
                    rest.tick(now,not (provision.active() or presence.book.active() or presence.book.locked
                                      or link.busy() or power.busy()))
                except (OSError,ValueError,TypeError,MemoryError):
                    if rest.air.on:rest.air.stop(now,16)
                    rest.fault=True
                    rest.finish('ERROR')
                if rest.wifi and (rest.wifi.ap or rest.wifi.w is not None):
                    try:
                        rest.wifi.tick(time.ticks_ms(),link.busy() or power.busy() or provision.active()
                            or presence.book.active() or presence.book.locked or rest.review.reading or vehicle.state=='CONTROL')
                    except Exception:rest.wifi.ap=None
                if rest.trace:
                    try:rest.trace.tick(time.ticks_ms())
                    except (OSError,ValueError,MemoryError):
                        vehicle.notice=rest.trace=None
                if rest.air.rows and not (power.busy() or link.busy() or rest.pending or rest.owned or provision.active() or presence.book.active()):
                    try:rest.air.save()
                    except (OSError,ValueError,MemoryError):rest.air.rows=[]
            # A sleeping or disconnected host cannot take down phone monitoring.
            if retry is not None and time.ticks_diff(retry,now)>0:
                time.sleep_ms(20)
                continue
            try:
                if poll is None:
                    poll=select.poll()
                    poll.register(sys.stdin,select.POLLIN)
                ready=poll.poll(20)
                if not ready:continue
                if ready[0][1]!=select.POLLIN:raise OSError('USB')
                char=sys.stdin.buffer.read(1)
                if not char:raise OSError('EOF')
            except (OSError,ValueError,AttributeError):
                poll=None
                retry=time.ticks_add(now,1000)
                buffer=bytearray()
                overflow=False
                continue
            retry=None
            if char:
                if char in (b'\n', b'\r'):
                    if overflow:
                        overflow = False
                        buffer = bytearray()
                    elif buffer:
                        result = command(buffer.decode())
                        buffer = bytearray()
                        if result is not None:
                            try:print(result)
                            except OSError:pass
                elif not overflow and char and 32 <= char[0] <= 126 and len(buffer) < 896:
                    buffer.extend(char)
                else:
                    buffer = bytearray()
                    overflow = True
        except (OSError, ValueError, TypeError, MemoryError):
            if link.busy():
                link.finish('UNCONFIRMED' if link.phase == 'SENT' else 'ERROR')
            if power.busy():
                power.finish(power.uncertain() if power.sent else 'ERROR')
            prep.cancel()
            vehicle.fail('ERROR')
            presence.fail('ERROR')
            time.sleep_ms(100)


def boot_failure(code):
    # The failing image can only answer a bounded diagnostic request. No command dispatch.
    gc.collect()
    import machine
    board = ''.join('%02X' % x for x in machine.unique_id()[-4:])
    while True:
        try:
            line = sys.stdin.readline(22)
            if (len(line)==20 and line.startswith('KBOOT? ') and line[-1]=='\n'
                    and all(c in '0123456789ABCDEF' for c in line[7:19])):
                print('KBOOT/1',line[7:19],board,FIRMWARE_VERSION,PresenceProbe.stage,code,gc.mem_free()//1024)
            if not line:time.sleep_ms(100)
        except (OSError,ValueError,MemoryError):
            time.sleep_ms(100)


if __name__ == '__main__':
    try:
        run_board()
    except Exception as error:
        if not PresenceProbe.stage:raise
        code = error.args[0] if isinstance(error,OSError) and error.args else None
        if type(code)!=int or not -65535<=code<=65535:
            code = 'M' if isinstance(error,MemoryError) else 'X'
    else:
        raise RuntimeError()
    boot_failure(code)
