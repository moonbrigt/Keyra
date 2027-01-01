import importlib.util
import json
from pathlib import Path
import unittest
from types import SimpleNamespace
import test_key_store as key_store
Store = key_store.Store


class ProvisionTests(unittest.TestCase):
    def setUp(self):
        old=key_store.KeyStoreTests();old.setUp();self.store=old.module;self.key=old.key
        path=Path(__file__).resolve().parents[1]/'board/provision.py'
        spec=importlib.util.spec_from_file_location('provision_test',path)
        self.module=importlib.util.module_from_spec(spec);spec.loader.exec_module(self.module)
        self.clock=0;self.busy=False;self.applied=[];self.writes=0
        self.module.time=SimpleNamespace(ticks_ms=lambda:self.clock,ticks_add=lambda a,b:a+b,ticks_diff=lambda a,b:a-b)
        self.p=self.module.Provision('A5C8E7F6',self.store.read_key,self.write,lambda:not self.busy,self.applied.append)
    def write(self,key):self.writes+=1;self.store.write_key(key)
    def open(self):return json.loads(self.p.usb('KKEY OPEN A5C8E7F6')[7:])['session']
    def command(self,token,key=None):return 'KKEY WRITE '+token+' '+json.dumps(key or self.key).encode().hex()
    def test_roundtrip_and_reboot_preserves_phone_and_ranges(self):
        Store.data['c3presence','bond']=b'phone';Store.data['ktrange','range']=b'range'
        reply=self.p.usb(self.command(self.open()))
        self.assertEqual(json.loads(reply[7:])['state'],'SAVED');self.assertNotIn(self.key['dk'],reply)
        reboot=self.module.Provision('A5C8E7F6',self.store.read_key,self.write,lambda:True,lambda _:None)
        self.assertTrue(json.loads(reboot.usb('KKEY?')[7:])['has_key']);self.assertEqual(self.store.read_key(),self.key)
        self.assertEqual(Store.data['c3presence','bond'],b'phone');self.assertEqual(Store.data['ktrange','range'],b'range')
    def test_same_request_never_writes_twice(self):
        request=self.command(self.open());self.p.usb(request);self.assertEqual(self.p.usb(request),'KERR CHECK');self.assertEqual(self.writes,1)
    def test_wrong_board_token_expiry_cancel(self):
        self.assertEqual(self.p.usb('KKEY OPEN 00000000'),'KERR CHECK')
        token=self.open();self.assertEqual(self.p.usb(self.command('0'*24)),'KERR CHECK')
        self.clock=240001;self.assertEqual(self.p.usb(self.command(token)),'KERR CHECK');self.assertEqual(self.writes,0)
        token=self.open();self.p.usb('KKEY CANCEL '+token);self.assertEqual(self.p.usb(self.command(token)),'KERR CHECK')
    def test_busy_or_changed_existing_key_refused(self):
        self.busy=True;self.assertEqual(self.p.usb('KKEY OPEN A5C8E7F6'),'KERR BUSY');self.busy=False
        token=self.open();self.store.write_key(self.key);self.assertEqual(self.p.usb(self.command(token)),'KERR BUSY');self.assertEqual(self.writes,0)
        token=self.open();self.busy=True;self.assertEqual(self.p.usb(self.command(token)),'KERR BUSY')
    def test_invalid_material_keeps_previous_key(self):
        self.store.write_key(self.key);token=self.open();bad=dict(self.key,family='legacy')
        self.assertEqual(self.p.usb(self.command(token,bad)),'KERR STORE');self.assertEqual(self.store.read_key(),self.key)
    def test_oversize_and_corrupt_store_are_not_leaked(self):
        token=self.open();self.assertEqual(self.p.usb('KKEY WRITE '+token+' '+'A'*800),'KERR CHECK')
        self.p.clear();Store.data['c3vehicle','key1']=b'broken';self.assertEqual(self.p.usb('KKEY OPEN A5C8E7F6'),'KERR STORE')

if __name__=='__main__':unittest.main()
