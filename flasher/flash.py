"""Private helper for the Windows desktop client. stdout is a fixed status protocol."""
import contextlib
import ctypes as c
from ctypes import wintypes as w
import datetime
import hashlib
import os
from pathlib import Path
import re
import secrets
import sys
import time

import esptool
import serial
from serial.tools import list_ports
from mpremote.transport_serial import SerialTransport

BASE_HASH = "a9cb9bee041f77e7932be1d75594e1a0378bc545ee41e96e552c296289874b5c"
# Fingerprint immutable bytes only. Settings and keys in 0x9000..0xffff vary per board.
STOCK_END = 1754736
STOCK_CODE_HASH = "8ee3a5253421deeff209fe50e8014f1b5f986d0221b7e5f6f381b12e506f4088"
BOOT_BYTES = 0x9000
APP_START = 0x10000
FS_START = 0x200000
SIZE = 0x400000
MAX_PROGRAM = 96 * 1024
OUTPUT = sys.stdout


class Blocked(Exception):
    pass


def require(ok, reason):
    if not ok:
        raise Blocked(reason)


def status(stage):
    print("KFLASH " + stage, file=OUTPUT, flush=True)


def board_id(port):
    boards = [p for p in list_ports.comports() if (p.vid, p.pid) == (0x303a, 0x1001)]
    require(len(boards) == 1 and boards[0].device.upper() == port, "PORT")
    return boards[0].serial_number, boards[0].location


def fingerprint(serial_number):
    require(re.fullmatch(r"(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}", serial_number or ""), "IDENTITY")
    return hashlib.sha256(serial_number.upper().encode("ascii")).hexdigest()


def origin_path(folder, key):
    require(re.fullmatch("[0-9a-f]{64}", key), "IDENTITY")
    return folder / ("original-" + key + ".kc3")


def read_origin(folder, key):
    path = origin_path(folder, key)
    require(path.is_file(), "MISSING")
    require(SIZE < path.stat().st_size < SIZE + 65536, "ORIGIN")
    try:
        payload = protect(path.read_bytes(), True)
    except Blocked:
        raise Blocked("ORIGIN")
    data = payload[68:]
    require(len(data) == SIZE and payload[:36] == b"KC31" + bytes.fromhex(key)
            and payload[36:68] == hashlib.sha256(data).digest(), "ORIGIN")
    return data


def preserve_origin(folder, key, data):
    require(len(data) == SIZE, "BACKUP")
    folder.mkdir(parents=True, exist_ok=True)
    target = origin_path(folder, key)
    if target.exists():
        read_origin(folder, key)  # Never overwrite the first known image.
        return
    payload = b"KC31" + bytes.fromhex(key) + hashlib.sha256(data).digest() + data
    tmp = folder / (secrets.token_hex(16) + ".partial")
    with tmp.open("xb") as stream:
        stream.write(protect(payload))
        stream.flush()
        os.fsync(stream.fileno())
    require(protect(tmp.read_bytes(), True) == payload, "BACKUP")
    tmp.rename(target)  # Windows rename fails if another process created target.
    require(read_origin(folder, key) == data, "BACKUP")


class Blob(c.Structure):
    _fields_ = [("count", w.DWORD), ("data", c.c_void_p)]


def protect(data, decrypt=False):
    api = c.WinDLL("crypt32", use_last_error=True)
    func = api.CryptUnprotectData if decrypt else api.CryptProtectData
    func.argtypes = [c.POINTER(Blob), c.c_void_p, c.c_void_p, c.c_void_p,
                     c.c_void_p, w.DWORD, c.POINTER(Blob)]
    func.restype = w.BOOL
    buf = c.create_string_buffer(data)
    src, dst = Blob(len(data), c.addressof(buf)), Blob()
    require(func(c.byref(src), None, None, None, None, 1, c.byref(dst)), "BACKUP")
    try:
        return c.string_at(dst.data, dst.count)
    finally:
        free = c.windll.kernel32.LocalFree
        free.argtypes = [c.c_void_p]
        free.restype = c.c_void_p
        c.memset(dst.data, 0, dst.count)
        free(dst.data)
        c.memset(src.data, 0, src.count)


def backup(data, port, folder):
    require(len(data) == SIZE, "BACKUP")
    folder.mkdir(parents=True, exist_ok=True)
    label = datetime.datetime.now().strftime("%Y%m%d-%H%M%S-") + port + "-" + secrets.token_hex(4)
    path = folder / (label + ".bin.dpapi")
    with path.open("xb") as f:
        f.write(protect(data))
        f.flush()
        os.fsync(f.fileno())
    require(protect(path.read_bytes(), True) == data, "BACKUP")
    return path


def check_board(chip):
    require(chip.CHIP_NAME == "ESP32-C3" and not chip.secure_download_mode, "CHIP")
    require(3 <= chip.get_chip_revision() <= 199, "CHIP")
    require(not chip.get_secure_boot_enabled() and not chip.get_flash_encryption_enabled(), "SECURITY")


def plan(data, base):
    require(len(data) == SIZE and APP_START < len(base) < FS_START, "FORMAT")
    # Never overwrite an existing file system or settings when refreshing our base.
    if data[:BOOT_BYTES] == base[:BOOT_BYTES]:
        if data[APP_START:len(base)] == base[APP_START:]:
            return "refresh"
        digest = hashlib.sha256(data[:BOOT_BYTES] + data[APP_START:STOCK_END]).hexdigest()
        require(digest == STOCK_CODE_HASH, "OCCUPIED")
        # Even sector rounding must not destroy anything outside the known app.
        end = (len(base) + 4095) & ~4095
        require(data[STOCK_END:end] == b"\xff" * max(0, end - STOCK_END), "OCCUPIED")
        return "upgrade"
    require(data[0x8000:BOOT_BYTES] != base[0x8000:BOOT_BYTES], "OCCUPIED")
    # A new board or an ordinary small factory sample can be provisioned directly.
    # A populated data area may contain a different user project.
    require(data[len(base):] == b"\xff" * (SIZE - len(base)), "OCCUPIED")
    return "install"


def provision(chip, raw, base):
    operation = plan(raw, base)
    if operation == "upgrade":
        status("UPGRADE")
        app = [(APP_START, base[APP_START:])]
        esptool.write_flash(chip, app, flash_size="keep", flash_mode="keep", flash_freq="keep")
        esptool.verify_flash(chip, app)
        readback = esptool.read_flash(chip, 0, SIZE, no_progress=True)
        require(len(readback) == SIZE and readback[:APP_START] == raw[:APP_START]
                and readback[APP_START:len(base)] == base[APP_START:]
                and readback[len(base):] == raw[len(base):], "VERIFY")
    elif operation == "install":
        status("BASE")
        esptool.write_flash(chip, [(0, base)])
        esptool.verify_flash(chip, [(0, base)])
    else:
        status("KEEP")


def application_files(program):
    """Split the local build at fixed module boundaries. Never use filenames from the input."""
    if not program.startswith(b"# KEYRA_MODULE "):
        return {"/main.py": program}
    names = ("presence", "dk_codec", "vehicle", "tuning", "handle", "runtime")
    chunks = program.split(b"# KEYRA_MODULE ")[1:]
    if len(chunks) == 7:
        names = names[:-1] + ("power", "runtime")
    elif len(chunks) == 8:
        names = names[:-1] + ("power", "provision", "runtime")
    elif len(chunks) == 9:
        names = names[:-1] + ("power", "provision", "rest", "runtime")
    require(len(chunks) == len(names), "FORMAT")
    prefix = "kr_" + hashlib.sha256(program).hexdigest()[:12] + "_"
    files = {}
    for name, chunk in zip(names, chunks):
        label, _, body = chunk.partition(b"\n")
        require(label == name.encode() and 0 < len(body) < 16384, "FORMAT")
        body = re.sub(rb"(?m)^([ \t]*)from (presence|dk_codec|vehicle|tuning|handle|power|provision|rest) import ",
                      lambda m: m[1]+b"from "+prefix.encode()+m[2]+b" import ", body)
        filename = "/main.py" if name == "runtime" else "/" + prefix + name + ".py"
        compile(body, filename, "exec")
        files[filename] = body
    return files


def verify_application(device, program):
    return all(device.fs_readfile(path) == contents for path, contents in application_files(program).items())


def stage_modules(device, files):
    for path, contents in files.items():
        if path == "/main.py":
            continue
        exists = device.exec("import os;print(" + repr(path[1:]) + " in os.listdir('/'))").strip()
        require(exists in (b"True", b"False"), "VERIFY")
        if exists == b"False":
            temp = "/part-" + secrets.token_hex(6) + ".tmp"
            device.fs_writefile(temp, contents)
            require(device.fs_readfile(temp) == contents, "VERIFY")
            device.exec("import os;os.rename("+repr(temp)+","+repr(path)+");os.sync()")
        require(device.fs_readfile(path) == contents, "VERIFY")


def write_program(port, program, identity):
    status("PROGRAM")
    require(board_id(port) == identity, "PORT")
    device = SerialTransport(port, wait=0, timeout=5)
    try:
        device.enter_raw_repl()
        require(device.exec("import sys;print(sys.implementation._build)").strip() == b"ESP32_GENERIC_C3", "CHIP")
        require(device.exec("import keyra_rssi;print(callable(keyra_rssi.read))").strip() == b"True", "NATIVE")
        files = application_files(program)
        stage_modules(device, files)
        tmp = "/pair-" + secrets.token_hex(6) + ".tmp"
        device.fs_writefile(tmp, files["/main.py"])
        require(device.fs_readfile(tmp) == files["/main.py"], "VERIFY")
        # ESP32_GENERIC_C3 uses LittleFS. Its rename replaces the destination atomically.
        device.exec("import os;os.rename(" + repr(tmp) + ",'/main.py');os.sync()")
        status("VERIFY")
        require(verify_application(device, program), "VERIFY")
    finally:
        try:
            device.exec_raw_no_follow("import machine;machine.reset()")
        finally:
            device.close()


def confirm(port, identity, idle_only=False):
    status("BOOT")
    end = time.monotonic() + 12
    while time.monotonic() < end:
        time.sleep(.55)
        try:
            if board_id(port) != identity:
                continue
            with serial.Serial(port=None, baudrate=115200, timeout=.55, write_timeout=1) as device:
                device.dtr = device.rts = False
                device.port = port
                device.open()
                device.reset_input_buffer()
                device.write(b"KC3?\n")
                reply = device.readline().strip()
                if re.fullmatch(rb"KC3/1 Keyra-C3-[A-F0-9]{6} (IDLE|PAIRED) -", reply) and (
                        not idle_only or reply.endswith(b" IDLE -")):
                    return
        except (serial.SerialException, Blocked):
            continue
    raise Blocked("REBOOT")


def restore_image(chip, image):
    require(len(image) == SIZE, "ORIGIN")
    status("RESTORE")
    esptool.write_flash(chip, [(0, image)], flash_size="keep", flash_mode="keep", flash_freq="keep")
    status("VERIFY")
    esptool.verify_flash(chip, [(0, image)])
    require(esptool.read_flash(chip, 0, SIZE, no_progress=True) == image, "VERIFY")


# Executed locally by the board. Require a released button, a sustained press
# and a release. Holding BOOT through reset must never count as consent.
BUTTON = """
from machine import Pin
import time
key = Pin(9, Pin.IN, Pin.PULL_UP)
def confirm_button():
    if key.value() != 1:
        return False
    count = 0
    for i in range(400):
        if key.value() == 0:
            count += 1
        elif count >= 30:
            return True
        else:
            count = 0
        time.sleep_ms(50)
    return False
print(int(confirm_button()))
"""


def forget(port, identity, program):
    status("CHECK")
    require(board_id(port) == identity, "PORT")
    device = SerialTransport(port, wait=0, timeout=25)
    try:
        device.enter_raw_repl()
        require(verify_application(device, program), "PROGRAM")
        require(device.exec("import machine;print(machine.unique_id().hex())").strip().lower()
                == identity[0].replace(":", "").lower().encode("ascii"), "IDENTITY")
        require(board_id(port) == identity, "PORT")
        status("BUTTON")
        reply, error = device.exec_raw(BUTTON, timeout=25)
        require(not error and reply.strip() == b"1", "BUTTON")
        require(board_id(port) == identity, "PORT")
        status("FORGET")
        if b'def run_board():' in program and b'c3vehicle' in program:
            device.exec("""import esp32
for namespace,key in (('c3sysbt','bond1'),('c3presence','bond')):
    v=esp32.NVS(namespace)
    try:
        v.erase_key(key)
        v.commit()
    except OSError as error:
        if error.args[0] != -4354:
            raise
""")
        else:
            device.exec("import esp32;v=esp32.NVS('c3sysbt');v.erase_key('bond1');v.commit()")
    finally:
        try:
            device.exec_raw_no_follow("import machine;machine.reset()")
        finally:
            device.close()
    confirm(port, identity, idle_only=True)


def run(port, key, operation):
    require(re.fullmatch(r"COM[1-9]\d{0,3}",port), "PORT")
    identity = board_id(port)
    require(fingerprint(identity[0]) == key, "IDENTITY")
    folder = Path(os.environ["LOCALAPPDATA"]) / "KeyraPair" / "Backups"
    resources = Path(__file__).parent
    base = (resources / "base.bin").read_bytes()
    program = (resources / "main.py").read_bytes()
    require(hashlib.sha256(base).hexdigest() == BASE_HASH and 500 < len(program) < MAX_PROGRAM, "FORMAT")
    application_files(program)  # Validate every module before writing the base.
    if operation == "--forget":
        return forget(port, identity, program)
    require(operation in ("--restore", "--flash", "--init"), "FORMAT")
    original = read_origin(folder, key) if operation == "--restore" else None
    status("CHECK")
    with esptool.detect_chip(port, connect_attempts=4) as rom:
        try:
            check_board(rom)
            require(fingerprint(bytes(rom.read_mac()).hex(":")) == key, "IDENTITY")
            chip = esptool.run_stub(rom)
            esptool.attach_flash(chip)
            require(esptool.detect_flash_size(chip) == "4MB", "CHIP")
            chip.change_baud(460800)
            status("READ")
            raw = esptool.read_flash(chip,0,SIZE,no_progress=True)
            status("BACKUP")
            esptool.verify_flash(chip,[(0,raw)])
            backup(raw, port, folder)
            require(board_id(port) == identity, "PORT")
            if original is not None:
                restore_image(chip, original)
                return
            if plan(raw, base) == "install":
                preserve_origin(folder, key, raw)
            provision(chip, raw, base)
        finally:
            esptool.reset_chip(rom)
    time.sleep(2.4)
    write_program(port,program,identity)
    confirm(port,identity)


def main():
    with open(os.devnull,"w") as sink, contextlib.redirect_stdout(sink), contextlib.redirect_stderr(sink):
        try:
            require(len(sys.argv)==4, "PORT")
            run(sys.argv[2], sys.argv[3], sys.argv[1])
        except Blocked as ex:
            status("ERROR_"+str(ex))
            return 2
        except (serial.SerialException,PermissionError):
            status("ERROR_ACCESS")
            return 3
        except Exception as ex:
            status("ERROR_"+type(ex).__name__)
            return 4
    status("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
