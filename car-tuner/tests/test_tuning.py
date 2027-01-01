import importlib.util
from pathlib import Path
import sys
from types import SimpleNamespace
from unittest.mock import Mock, patch
import unittest
import uuid

spec=importlib.util.spec_from_file_location("tuner",Path(__file__).resolve().parents[1]/"board"/"tuning.py")
t=importlib.util.module_from_spec(spec)
with patch.dict(sys.modules,{name:Mock() for name in ("machine","esp32","bluetooth")}):
    spec.loader.exec_module(t)

class Vault:
    data=None
    def set_i32(self,k,v):
        assert k=="range"
        self.data=v
    def get_i32(self,k):
        assert k=="range"
        if self.data is None:raise OSError(-4354)
        return self.data
    def commit(self): pass

class TuneTest(unittest.TestCase):
    def setUp(self):
        self.now=0
        t.time=SimpleNamespace(ticks_ms=lambda:self.now,ticks_diff=lambda a,b:a-b,ticks_add=lambda a,b:a+b)
        t.machine.Pin.return_value.value.return_value=1
        t.bluetooth.UUID.side_effect=lambda value:uuid.UUID(value).bytes_le
        t.esp32.NVS.return_value=Vault()
        t.machine.unique_id.return_value=bytes.fromhex("0203A5C8E7F6")
        self.dev=t.Tuner(Mock())
        self.dev.mode=True
        self.dev.until=90000
        self.dev.value=1
        self.dev.peer=3
        self.dev.request=b'KSETA5C8E7F60000454F'
        self.dev.tick()
    def tick(self,now,down):
        self.now=now
        self.dev.pin.value.return_value=int(not down)
        self.dev.tick()
    def test_confirmation(self):
        self.assertEqual(self.dev.profile.rev,0)
        self.tick(100,True);self.tick(1500,True)
        self.assertEqual(self.dev.profile.rev,0)
        self.tick(1600,False)
        self.assertEqual(self.dev.profile.show(),"K1A5C8E7F60001454FS")
    def test_short_press_and_expiry(self):
        self.tick(20,True);self.tick(120,False)
        self.tick(24900,True);self.tick(26500,False)
        self.assertEqual(self.dev.profile.rev,0)
    def test_cannot_replace_staged(self):
        self.dev.irq(3,(3,1))
        self.assertEqual(self.dev.pending,(69,79))
        self.assertIsNone(self.dev.request)
    def test_disconnect_cancels(self):
        self.tick(200,True);self.dev.irq(2,(3,));self.tick(2600,False)
        self.assertEqual(self.dev.profile.rev,0)
    def test_failed_initial_connection_resumes_only_maintenance(self):
        self.dev.peer=self.dev.pending=None
        self.dev.irq(2,(0,255,bytes(6)))
        self.tick(300,False)
        self.dev.probe.ble.gap_advertise.assert_called_once()
        self.assertIsNone(self.dev.peer)
        self.assertIsNone(self.dev.pending)
        self.assertEqual(self.dev.profile.rev,0)
    def test_failed_advertise_retries_without_replaying_staged_value(self):
        self.dev.irq(2,(3,))
        beacon=self.dev.probe.ble.gap_advertise
        beacon.side_effect=[OSError(16),None]
        self.tick(100,False)
        self.tick(150,False)
        self.assertEqual(1,beacon.call_count)
        self.tick(1200,False)
        self.assertEqual(2,beacon.call_count)
        self.assertIsNone(self.dev.pending)
        self.assertEqual(0,self.dev.profile.rev)
    def test_reject_invalid_values(self):
        for line in ("KGET?","KSETA5C8E7F600004646","KSET0000000000004650","KSETA5C8E7F600014650","KSETA5C8E7F60000-150"):
            self.assertIsNone(self.dev.profile.parse(line))
    def test_no_usb_race(self):
        self.assertEqual(self.dev.usb("KSETA5C8E7F600004650"),"KERR BUSY")
        self.assertEqual(self.dev.profile.rev,0)
if __name__=="__main__":unittest.main()
