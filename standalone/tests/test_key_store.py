import importlib.util
import json
from pathlib import Path
import sys
import types
import unittest
from unittest.mock import patch

class Store:
    data={}
    def __init__(self,name):self.name=name
    def get_blob(self,key,output):
        if (self.name,key) not in self.data:raise OSError(-4354)
        data=self.data[self.name,key];output[:len(data)]=data;return len(data)
    def set_blob(self,key,value):self.data[self.name,key]=bytes(value)
    def commit(self):pass


class KeyStoreTests(unittest.TestCase):
    def setUp(self):
        Store.data={}
        with patch.dict(sys.modules,esp32=types.SimpleNamespace(NVS=Store),
                        presence=types.SimpleNamespace(PresenceProbe=object),vehicle=types.SimpleNamespace(Vehicle=object)):
            path=Path(__file__).resolve().parents[1]/'board/runtime.py'
            spec=importlib.util.spec_from_file_location('key_store_test',path)
            self.module=importlib.util.module_from_spec(spec);spec.loader.exec_module(self.module)
        self.key=dict(schema=1,family='dk',vin='LGXC76C40S0123456',dk='01'*16,mac='01:02:03:04:05:06',key_no=1)

    def test_key_roundtrip_separate_from_phone_binding(self):
        Store.data['c3presence','bond']=b'fictional-phone-binding'
        self.assertIsNone(self.module.read_key())
        self.module.write_key(self.key)
        self.assertEqual(self.module.read_key(),self.key)
        self.assertEqual(Store.data['c3presence','bond'],b'fictional-phone-binding')

    def test_version_read_has_nonce_and_never_reads_or_writes_key(self):
        from unittest.mock import patch
        with patch.object(self.module, 'read_key', side_effect=AssertionError('read')), patch.object(self.module, 'write_key', side_effect=AssertionError('write')):
            self.assertEqual('KVER/1 ABCDEF012345 A5C8E7F6 KC3_DK '+self.module.FIRMWARE_VERSION,
                             self.module.firmware_version('KVER? ABCDEF012345', 'A5C8E7F6'))
            for line in ('KVER?', 'KVER? abcdef012345', 'KVER? ABCDEF012345 extra', 'KVER? ABCDEF012345\n', 'KVER WRITE'):
                self.assertEqual('KERR VERSION_REQUEST', self.module.firmware_version(line, 'A5C8E7F6'))

    def test_version_dispatch_does_not_enter_maintenance_or_provision(self):
        import ast
        source=Path(__file__).resolve().parents[1]/'board/runtime.py'
        tree=ast.parse(source.read_text(encoding='utf8'))
        run=next(n for n in tree.body if isinstance(n,ast.FunctionDef) and n.name=='run_board')
        command=next(n for n in run.body if isinstance(n,ast.FunctionDef) and n.name=='command')
        space=dict(rest=None,firmware_version=self.module.firmware_version,tuner=types.SimpleNamespace(profile=types.SimpleNamespace(tag='A5C8E7F6'),mode=True))
        exec(compile(ast.Module(body=[command],type_ignores=[]),str(source),'exec'),space)
        self.assertEqual('KVER/1 012345ABCDEF A5C8E7F6 KC3_DK '+self.module.FIRMWARE_VERSION, space['command']('KVER? 012345ABCDEF'))
        self.assertEqual('KERR VERSION_REQUEST',space['command']('KVER WRITE'))

    def test_corruption_and_unsupported_material_are_rejected(self):
        self.module.write_key(self.key)
        slot=('c3vehicle','key1')
        Store.data[slot]=b'\x00'+Store.data[slot][1:]
        with self.assertRaisesRegex(ValueError,'KEY_STORAGE'):self.module.read_key()
        for change in ({'family':'legacy'},{'dk':'00'},{'key_no':256},{'vin':'x'}, {'mac':'0123:02:03:04:05:06'}):
            with self.subTest(change=list(change)):
                with self.assertRaises(ValueError):self.module.write_key(dict(self.key,**change))

if __name__=='__main__':unittest.main()
