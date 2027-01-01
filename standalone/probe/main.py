"""Entry point for the presence-only candidate; no vehicle functionality."""
import select
import sys
import time
from presence import PresenceProbe

probe = PresenceProbe()
poll = select.poll()
poll.register(sys.stdin, select.POLLIN)
buffer = bytearray()
while True:
    try:
        probe.tick()
        if poll.poll(25):
            char = sys.stdin.buffer.read(1)
            if char in (b'\n', b'\r'):
                if buffer:
                    result = probe.command(buffer.decode())
                    buffer = bytearray()
                    if result is not None:
                        print(result)
            elif char and 32 <= char[0] <= 126 and len(buffer) < 60:
                buffer.extend(char)
            else:
                buffer = bytearray()
    except (OSError, ValueError, TypeError):
        probe.fail('ERROR')
        time.sleep_ms(100)
