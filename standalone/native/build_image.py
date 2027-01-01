"""Build a C3 image from the pinned stock header and the linked RSSI application."""
import hashlib
from pathlib import Path
import sys

STOCK_SHA = "bf72ed9eb88ad3a8f49d02c3d371f9ea34c90a8a303aeb9e324d8efd4a2a655a"
APP = 0x10000
END = 0x200000


def assemble(stock, table, app):
    if hashlib.sha256(stock).hexdigest() != STOCK_SHA:
        raise ValueError("unknown stock image")
    if not 128 <= len(table) <= 4096 or stock[0x8000:0x8000+len(table)] != table:
        raise ValueError("partition layout mismatch")
    if (not 1024 < len(app) <= END - APP or app[0] != 0xe9 or app[12:14] != b"\x05\x00"
            or app[23] != 1 or hashlib.sha256(app[:-32]).digest() != app[-32:]
            or b"keyra_rssi" not in app or b"ESP32_GENERIC_C3" not in app):
        raise ValueError("invalid ESP32-C3 RSSI image")
    return stock[:APP] + app


if __name__ == "__main__":
    old, build, output = map(Path, sys.argv[1:])
    merged = assemble(old.read_bytes(), (build/"partition_table/partition-table.bin").read_bytes(),
                      (build/"micropython.bin").read_bytes())
    with output.open("xb") as f:
        f.write(merged)
    print(hashlib.sha256(merged).hexdigest(), len(merged))
