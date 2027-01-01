"""Offline checks. This test never opens a port or reads a real device."""
import pathlib
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "flasher"))
import flash


class FlashTest(unittest.TestCase):
    image = b"C" * 0x12000
    blank = b"\xff" * flash.SIZE

    def test_module_integrity(self):
        names = ("presence", "dk_codec", "vehicle", "tuning", "handle", "runtime")
        program = "".join("# KEYRA_MODULE "+part+"\nvalue = 1\n" for part in names).encode()
        program += b"from presence import value\n"
        members = flash.application_files(program)
        self.assertEqual(6, len(members))
        self.assertIn(b"from kr_", members["/main.py"])
        self.assertEqual(list(members)[-1], "/main.py")
        device=Mock()
        device.fs_readfile.side_effect=members.__getitem__
        self.assertTrue(flash.verify_application(device, program))
        members[next(iter(members))]=b"changed"
        self.assertFalse(flash.verify_application(device, program))
        self.assertEqual(flash.application_files(b"legacy"), {"/main.py":b"legacy"})

    def test_module_boundary_validation(self):
        for bundle in (b"# KEYRA_MODULE runtime\npass", b"# KEYRA_MODULE ../main.py\nx=2"):
            with self.assertRaisesRegex(flash.Blocked, "FORMAT"):
                flash.application_files(bundle)

    def test_current_qr_firmware_stages_every_dependency(self):
        root=pathlib.Path(__file__).resolve().parents[1]
        parts=('standalone/probe/presence.py','standalone/board/dk_codec.py','standalone/board/vehicle.py',
            'car-tuner/board/tuning.py','standalone/board/handle.py','standalone/board/power.py',
            'standalone/board/provision.py','standalone/board/runtime.py')
        sys.path.insert(0,str(root/'standalone'))
        try:
            import pack_board
            # Exercise the same 96 KiB packer and fixed module order as the flasher.
            source=pack_board.bundle([root/p for p in (*parts[:-1],'standalone/board/rest.py',parts[-1])])
            self.assertLess(len(source),flash.MAX_PROGRAM)
            members=flash.application_files(source)
            self.assertEqual(9,len(members))
            self.assertEqual('/main.py',list(members)[-1])
            for name in ('provision','rest','vehicle','power','handle','tuning','presence','dk_codec'):
                self.assertNotIn(('from '+name+' import').encode(),members['/main.py'])
                self.assertTrue(any(p.endswith('_'+name+'.py') for p in members))
            for path,body in members.items():
                self.assertLess(len(body),16384)
                compile(body,path,'exec')
            # Keep the legacy eight-module migration path covered separately.
            legacy=pack_board.bundle([root/p for p in parts])
            members=flash.application_files(legacy)
            self.assertEqual(8,len(members))
            self.assertNotIn(b'from provision import',members['/main.py'])
            self.assertTrue(any(p.endswith('_provision.py') for p in members))
            for path,body in members.items():compile(body,path,'exec')
        finally:sys.path.pop(0)

    def test_oversize_module_is_rejected_even_with_valid_order(self):
        names=('presence','dk_codec','vehicle','tuning','handle','power','provision','rest','runtime')
        source=b''.join(b'# KEYRA_MODULE '+name.encode()+b'\n'+(b' '*16384 if name=='vehicle' else b'pass\n') for name in names)
        with self.assertRaisesRegex(flash.Blocked,'FORMAT'):flash.application_files(source)

    def test_version_two_power_module_is_staged_with_same_entry(self):
        names=("presence","dk_codec","vehicle","tuning","handle","power","runtime")
        program="".join("# KEYRA_MODULE "+part+"\nvalue=1\n" for part in names).encode()
        program+=b"from power import PowerLink\n"
        members=flash.application_files(program)
        self.assertEqual(len(members),7)
        self.assertNotIn(b"from power ",members["/main.py"])
        self.assertEqual(list(members)[-1],"/main.py")

    def test_interrupted_stage_never_switches_entry(self):
        dev=Mock()
        dev.exec.return_value=b"False"
        dev.fs_readfile.return_value=b"incomplete"
        with self.assertRaisesRegex(flash.Blocked, "VERIFY"):
            flash.stage_modules(dev,{"/kr_example.py": b"complete","/main.py": b"entry"})
        self.assertNotIn("/main.py",str(dev.method_calls))

    def test_fresh_board_writes_and_verifies(self):
        stub = object()
        with patch.object(flash.esptool, 'write_flash') as write, patch.object(flash.esptool, 'verify_flash') as verify:
            flash.provision(stub, self.blank, self.image)
            write.assert_called_once_with(stub, [(0, self.image)])
            verify.assert_called_once_with(stub, [(0, self.image)])

    def test_settings_and_storage_untouched_on_refresh(self):
        old = bytearray(self.blank)
        old[:len(self.image)] = self.image
        old[0x9001] = 37
        old[0x210000] = 36
        with patch.object(flash.esptool, 'write_flash') as write:
            flash.provision(object(), old, self.image)
            write.assert_not_called()

    def test_migration_preserves_settings_and_fs_and_rejects_damaged_images(self):
        old = bytearray(self.blank)
        old[:len(self.image)] = self.image
        old[flash.APP_START:len(self.image)] = b"S" * (len(self.image)-flash.APP_START)
        old[0x9001], old[flash.FS_START+12] = 12, 34
        digest = flash.hashlib.sha256(old[:flash.BOOT_BYTES]+old[flash.APP_START:len(self.image)]).hexdigest()
        after = old.copy()
        after[flash.APP_START:len(self.image)] = self.image[flash.APP_START:]
        chip = object()
        with patch.object(flash,"STOCK_CODE_HASH",digest), patch.object(flash,"STOCK_END",len(self.image)), \
                patch.object(flash.esptool,"write_flash") as write, patch.object(flash.esptool,"verify_flash") as verify, \
                patch.object(flash.esptool,"read_flash",return_value=after) as read:
            self.assertEqual(flash.plan(old,self.image),"upgrade")
            flash.provision(chip,old,self.image)
            app = [(flash.APP_START,self.image[flash.APP_START:])]
            write.assert_called_once_with(chip,app,flash_size="keep",flash_mode="keep",flash_freq="keep")
            verify.assert_called_once_with(chip,app)
            read.assert_called_once_with(chip,0,flash.SIZE,no_progress=True)
            self.assertEqual(flash.plan(after,self.image),"refresh")
            for i in (0,0x8000,flash.APP_START):
                bad=old.copy()
                bad[i]^=1
                with self.assertRaisesRegex(flash.Blocked,"OCCUPIED"):
                    flash.provision(chip,bad,self.image)
            write.assert_called_once()
            for i in (0,0x9010,flash.APP_START,flash.FS_START,flash.SIZE-1):
                bad=after.copy()
                bad[i]^=1
                read.return_value=bad
                with self.assertRaisesRegex(flash.Blocked,"VERIFY"):
                    flash.provision(chip,old,self.image)

    def test_migration_checks_erase_sector_padding(self):
        old = bytearray(self.blank)
        old[:len(self.image)-30] = self.image[:-30]
        old[len(self.image)-1] = 3
        digest = flash.hashlib.sha256(old[:flash.BOOT_BYTES]+old[flash.APP_START:len(self.image)-30]).hexdigest()
        with patch.object(flash,"STOCK_CODE_HASH",digest), patch.object(flash,"STOCK_END",len(self.image)-30):
            with self.assertRaisesRegex(flash.Blocked,"OCCUPIED"):
                flash.plan(old,self.image)

    def test_missing_native_module_stops_before_file_writes(self):
        with patch.object(flash,"board_id",return_value="mock"), patch.object(flash,"SerialTransport") as transport:
            dev=transport.return_value
            dev.exec.side_effect=[b"ESP32_GENERIC_C3",b"False"]
            with self.assertRaisesRegex(flash.Blocked,"NATIVE"):
                flash.write_program("COM3", b"test", "mock")
            dev.fs_writefile.assert_not_called()
            dev.close.assert_called_once()

    def test_protect_unrelated_project(self):
        with self.assertRaisesRegex(flash.Blocked, 'OCCUPIED'):
            flash.plan(self.blank[:-1] + b"A", self.image)

    def test_no_partial_backup(self):
        with self.assertRaisesRegex(flash.Blocked, 'BACKUP'):
            flash.backup(b"partial", "COM1", None)

    def test_origin_is_bound_and_first_image_is_retained(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = pathlib.Path(tmp)
            first = flash.fingerprint("01:22:33:ab:cd:ef")
            self.assertEqual(first, flash.fingerprint("01:22:33:AB:CD:EF"))
            second = flash.fingerprint("02:22:33:AB:CD:EF")
            with self.assertRaisesRegex(flash.Blocked, "MISSING"):
                flash.read_origin(folder, first)
            flash.preserve_origin(folder, first, self.blank)
            flash.preserve_origin(folder, first, b"C" * flash.SIZE)
            self.assertEqual(flash.read_origin(folder, first), self.blank)
            a, b = (flash.origin_path(folder, k) for k in (first, second))
            b.write_bytes(a.read_bytes())
            with self.assertRaisesRegex(flash.Blocked, "ORIGIN"):
                flash.read_origin(folder, second)
            a.write_bytes(a.read_bytes()[:-20])
            with self.assertRaisesRegex(flash.Blocked, "ORIGIN"):
                flash.read_origin(folder, first)

    def test_restore_must_verify_entire_image(self):
        chip = object()
        with patch.object(flash.esptool,"write_flash") as write, patch.object(flash.esptool,"verify_flash") as verify, \
                patch.object(flash.esptool,"read_flash",return_value=self.blank) as read:
            with self.assertRaisesRegex(flash.Blocked,"ORIGIN"):
                flash.restore_image(chip, b"short")
            write.assert_not_called()
            flash.restore_image(chip,self.blank)
            self.assertEqual(write.call_args.args[1],[(0,self.blank)])
            verify.assert_called_once_with(chip, [(0,self.blank)])
            read.return_value=self.blank[:-1]+b"X"
            with self.assertRaisesRegex(flash.Blocked,"VERIFY"):
                flash.restore_image(chip,self.blank)

    def test_reject_swap_before_any_hardware_access(self):
        with patch.object(flash,"board_id",return_value=("01:22:33:ab:cd:ef","1")), \
                patch.object(flash.esptool,"detect_chip") as detect,patch.object(flash,"SerialTransport") as connect:
            for action in ("--init","--restore","--flash","--forget"):
                with self.assertRaisesRegex(flash.Blocked,"IDENTITY"):
                    flash.run("COM3","f"*64,action)
            detect.assert_not_called()
            connect.assert_not_called()

    def test_unbind_only_after_button_and_firmware_check(self):
        identity=("01:22:33:AB:CD:EF","1")
        for reply,firmware,success in [(b"0",b"correct",False),(b"1",b"other",False),(b"1",b"correct",True)]:
            with patch.object(flash,"board_id",return_value=identity),patch.object(flash,"confirm") as confirm, \
                    patch.object(flash,"SerialTransport") as connect:
                device=connect.return_value
                device.fs_readfile.return_value=firmware
                device.exec.return_value=b"012233abcdef"
                device.exec_raw.return_value=(reply,b"")
                if success:
                    flash.forget("COM3",identity,b"correct")
                    confirm.assert_called_once_with("COM3",identity,idle_only=True)
                else:
                    with self.assertRaises(flash.Blocked):
                        flash.forget("COM3",identity,b"correct")
                    confirm.assert_not_called()
                mutations=[c for c in device.exec.call_args_list if "erase_key" in c.args[0]]
                self.assertEqual(len(mutations), int(success))
                if mutations:
                    self.assertIn("erase_key('bond1')",mutations[0].args[0])
                device.close.assert_called_once()

    def test_button_requires_release_press_and_release(self):
        import types
        for values,expected in [([0]*401,0),([1]*401,0),([1]+[0]*400,0),
                                ([1]+[0]*29+[1]*371,0),([1]+[0]*30+[1],1)]:
            pin=Mock()
            pin.return_value.value.side_effect=values
            with patch.dict(sys.modules,{"machine":types.SimpleNamespace(Pin=pin),
                    "time":types.SimpleNamespace(sleep_ms=lambda t:None)}),patch("builtins.print") as log:
                exec(flash.BUTTON,{})
                log.assert_called_once_with(expected)

    def test_vehicle_firmware_forget_preserves_vehicle_key_namespace(self):
        identity=("01:22:33:AB:CD:EF","1")
        program=b"def run_board(): # c3vehicle"
        with patch.object(flash,"board_id",return_value=identity),patch.object(flash,"confirm"), \
                patch.object(flash,"SerialTransport") as connect:
            device=connect.return_value
            device.fs_readfile.return_value=program
            device.exec.return_value=b"012233abcdef"
            device.exec_raw.return_value=(b"1",b"")
            flash.forget("COM3",identity,program)
            mutations=[x.args[0] for x in device.exec.call_args_list if "erase_key" in x.args[0]]
            self.assertEqual(len(mutations),1)
            self.assertIn("('c3presence','bond')",mutations[0])
            self.assertIn("('c3sysbt','bond1')",mutations[0])
            self.assertNotIn("c3vehicle",mutations[0])

    def test_encrypted_copy_roundtrip(self):
        with tempfile.TemporaryDirectory() as folder:
            p=flash.backup(self.blank, "COM1", pathlib.Path(folder))
            self.assertNotEqual(p.read_bytes(),self.blank)
            self.assertEqual(flash.protect(p.read_bytes(),True),self.blank)
            with self.assertRaises(flash.Blocked):
                flash.protect(p.read_bytes()[:-5],True)

    def test_device_guards(self):
        for name,secure,rev,boot,enc in [('ESP32-S3',0,4,0,0),('ESP32-C3',1,4,0,0),
               ('ESP32-C3',0,2,0,0),('ESP32-C3',0,4,1,0),('ESP32-C3',0,4,0,1)]:
            chip=Mock(CHIP_NAME=name, secure_download_mode=secure)
            chip.get_chip_revision.return_value=rev
            chip.get_secure_boot_enabled.return_value=boot
            chip.get_flash_encryption_enabled.return_value=enc
            with self.subTest(chip=name,secure=secure,rev=rev,boot=boot,enc=enc):
                with self.assertRaises(flash.Blocked):
                    flash.check_board(chip)

    def test_no_wrong_port_or_multiple_boards(self):
        device=Mock(vid=0x303a,pid=0x1001,device="COM5")
        for result in ([],[device],[device,device]):
            with patch.object(flash.list_ports,"comports",return_value=result):
                with self.assertRaises(flash.Blocked):
                    flash.board_id("COM3" if len(result)<2 else "COM5")


if __name__=="__main__":
    unittest.main()
