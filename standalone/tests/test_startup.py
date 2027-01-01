"""Drive the actual boot path with in-memory peripherals, including the packaged C3 modules."""
import ast
import builtins
from io import BytesIO
import json
from pathlib import Path
import re
import struct
from types import SimpleNamespace as NS
import unittest

from test_presence import Radio

ROOT = Path(__file__).resolve().parents[1]
NONCE = '123456ABCDEF'
CHECK = 'KBOOT? ' + NONCE + '\n'


class Finished(BaseException):
    pass


class Boot:
    def __init__(self, failing=None, error=None, paired=True, package=None):
        self.fail = failing
        self.error = error or OSError(110)
        self.events = []
        self.out = []
        self.modules = {}
        self.package = package
        self.actions = []
        self.writes = []
        self.paired = paired
        host = self

        class Storage:
            def __init__(self, name):
                self.name = name
            def get_i32(self, key):
                if key == 'range':
                    return 2 << 16 | 70 << 8 | 75
                raise OSError(-4354)
            def get_blob(self, key, target):
                if key == 'bond':
                    host.mark('binding')
                    if paired:
                        blob = b'HP1' + struct.pack('<BHH', 1, 3, 5) + b'simphone'
                        target[:len(blob)] = blob
                        return len(blob)
                raise OSError(-4354)
            def set_i32(self, key, number):
                host.writes.append((self.name, key))
                host.mark('counter')
            def commit(self):
                host.mark('commit')

        class TestRadio(Radio):
            def irq(self, callback):
                host.mark('irq')
                super().irq(callback)
            def active(self, value):
                if value:
                    host.mark('activate')
            def config(self, *args, **kwargs):
                host.mark('configure')
                return super().config(*args, **kwargs)
            def gatts_register_services(self, services):
                host.mark('services')
                return super().gatts_register_services(services)
            def gap_advertise(self, *args, **kwargs):
                host.mark('advertise')
                super().gap_advertise(*args, **kwargs)
            def gap_connect(self, *args):
                host.actions.append('connect')
            def gattc_write(self, *args):
                host.actions.append('write')

        class Poll:
            def register(self, *_):
                pass
            def poll(self, _):
                if host.buffer.tell() >= len(host.buffer.getvalue()):
                    raise Finished()
                return [(None, 1)]

        self.ble = TestRadio()
        self.fakes = {
            'esp32': NS(NVS=Storage),
            'bluetooth': NS(BLE=lambda: self.ble, UUID=lambda n:n, FLAG_READ=2,
                            FLAG_WRITE_NO_RESPONSE=4, FLAG_NOTIFY=16),
            'os': NS(listdir=lambda folder: []),
            'gc': NS(collect=lambda: self.mark('gc'), mem_free=lambda: 31*1024),
            'keyra_rssi': NS(read=lambda h: None),
            'cryptolib': NS(),
            'machine': NS(unique_id=lambda: bytes.fromhex('0102ABCDEF01'), Pin=type('Pin', (), {
                'IN': 0, 'PULL_UP': 1, '__init__': lambda *a:None, 'value': lambda p:1})),
            'select': NS(poll=Poll, POLLIN=1),
            'time': NS(ticks_ms=lambda: 5, ticks_add=lambda a,b:a+b, ticks_diff=lambda a,b:a-b,
                       sleep_ms=lambda ms: self.mark('sleep')),
            'sys': NS(stdin=self)
        }

    def readline(self, n):
        if self.buffer.tell() >= len(self.buffer.getvalue()):
            raise Finished()
        return self.buffer.readline(n).decode('ascii')

    def mark(self, name):
        self.events.append(name)
        if name == self.fail:
            raise self.error
        if len(self.events) > 300:
            raise AssertionError('loop not making progress')

    def path(self, name):
        if self.package:
            return self.package / ('main.py' if name=='runtime' else name+'.py')
        if name == 'presence':
            return ROOT/'probe/presence.py'
        if name == 'tuning':
            return ROOT.parent/'car-tuner/board/tuning.py'
        return ROOT/'board'/(name+'.py')

    def load(self, name, *args):
        if name in self.fakes:
            return self.fakes[name]
        part = re.sub('^kr_[a-f0-9]{12}_','',name)
        if part not in ('presence','provision','runtime','handle','tuning','rest','vehicle','power','dk_codec'):
            return builtins.__import__(name,*args)
        if name not in self.modules:
            self.mark(part)
            path = self.path(name)
            module = self.modules[name] = NS()
            env = vars(module)
            env['__name__'] = '__main__' if part=='runtime' else name
            env['__builtins__'] = dict(vars(builtins), __import__=self.load,
                                       print=lambda *a: self.out.append(' '.join(map(str,a))))
            exec(compile(path.read_bytes(), str(path), 'exec'), env)
        return self.modules[name]

    def run(self, payload):
        self.buffer = BytesIO(payload.encode('ascii'))
        try:
            self.load('runtime')
        except Finished:
            return self.out
        raise AssertionError('firmware exited')


class StartupTests(unittest.TestCase):
    package = None
    def start(self, *args, **kwargs):
        return Boot(*args, package=self.package, **kwargs)

    def test_boot_warmup_precedes_expensive_modules_but_not_advertising(self):
        board = self.start()
        info = board.run(CHECK+'KGET?\nKVER? '+NONCE+'\nKCAR?\n')
        self.assertEqual(3,len(info))
        self.assertEqual('K1ABCDEF010002464BS',info[0])
        self.assertEqual('KVER/1 '+NONCE+' ABCDEF01 KC3_DK 0.6.38-test',info[1])
        car=json.loads(info[2].split(' ',1)[1])
        self.assertTrue(car['solo'] and car['rest'] and car['paired'])
        self.assertEqual(car.get('q'),1)
        self.assertEqual(car.get('t'),0)
        self.assertLessEqual(len(info[2]),512)
        self.assertFalse(car['automatic'])
        self.assertEqual([],board.actions)
        self.assertEqual([('c3presence','boot')],board.writes)
        events = board.events
        self.assertIn('gc',events[events.index('binding'):events.index('activate')])
        for module in ('tuning','vehicle','dk_codec','handle','power','rest'):
            self.assertLess(events.index('activate'),events.index(module))
            self.assertLess(events.index(module),events.index('advertise'))
        self.assertEqual(2,events[:events.index('advertise')].count('irq'))
        self.assertEqual(1,len(board.ble.adverts))

    def test_no_phone_never_opens_pairing_while_booting(self):
        board = self.start(paired=False)
        self.assertEqual(['K1ABCDEF010002464BS'],board.run('KGET?\n'))
        self.assertFalse(board.ble.adverts)
        self.assertFalse(board.actions)

    def test_explicit_failure_for_every_stage_only_after_a_probe(self):
        for phase,where in enumerate(('binding','counter','commit','irq','activate','configure','services','vehicle','rest'),1):
            with self.subTest(phase=phase):
                board = self.start(where)
                responses=board.run('KGET?\nKCAR?\nKSET\nKCAR UNLOCK\nKCAR LOCK\nKBOOT? 00000000000G\n'
                    'KBOOT? 00000000000\nKBOOT? 123456ABCDEF0\nKBOOT? 123456abcdef\n'+CHECK+CHECK.replace('ABCDEF','000000'))
                self.assertEqual(['KBOOT/1 '+n+' ABCDEF01 0.6.38-test '+str(phase)+' 110 31'
                                  for n in (NONCE,'123456000000')],responses)
                self.assertFalse(board.actions)
                self.assertFalse(board.ble.adverts)
                self.assertTrue(all(item==('c3presence','boot') for item in board.writes))

    def test_numeric_error_only_never_echoes_details(self):
        for err,expected in [(OSError(-4354),'-4354'),(OSError('simulated private text'),'X'),
                             (OSError(70000),'X'),(MemoryError('private'),'M'),(ImportError('private'),'X'),
                             (ValueError('private'),'X'),(OSError(),'X')]:
            with self.subTest(error=type(err)):
                board=self.start('activate',err)
                out=board.run('KCAR UNLOCK\n'+CHECK)
                self.assertEqual(['KBOOT/1 '+NONCE+' ABCDEF01 0.6.38-test 5 '+expected+' 31'],out)
                self.assertFalse(board.actions)

    def test_rest_import_or_memory_failure_cannot_masquerade_as_ready(self):
        for err,code in ((MemoryError(),'M'),(ImportError(),'X')):
            board=self.start('rest',err)
            self.assertEqual(['KBOOT/1 '+NONCE+' ABCDEF01 0.6.38-test 9 '+code+' 31'],board.run('KGET?\n'+CHECK))
            self.assertFalse(board.ble.adverts)

    def test_boot_operations_remain_identifiable_in_tracebacks(self):
        path=next(self.package.glob('*_presence.py')) if self.package else ROOT/'probe/presence.py'
        nodes=ast.parse(path.read_bytes())
        ctor=next(i for i in ast.walk(nodes) if isinstance(i,ast.FunctionDef) and i.name=='__init__')
        methods=('set_i32','commit','irq','active','config','gatts_register_services')
        lines=[min(i.lineno for i in ast.walk(ctor) if isinstance(i,ast.Call)
                   and getattr(i.func,'attr','')==method) for method in methods]
        self.assertEqual(sorted(set(lines)),lines)
