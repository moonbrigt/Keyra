"""DK wire format, checked against the existing app's native parser and Kotlin codec."""
import hashlib
import cryptolib


def crc8(data):
    crc = 0
    for value in data:
        crc ^= value
        for _ in range(8):
            crc = ((crc << 1) ^ (7 if crc & 128 else 0)) & 255
    return crc


def app_random_frame(random8, key_number):
    if len(random8) != 8 or not 0 <= key_number <= 255:
        raise ValueError('RANDOM_FORMAT')
    body = b'\x5a\xa5\xd6' + random8 + bytes((key_number,)) + b'\xff' * 5
    return body + bytes((crc8(body),)) + b'\xf5\xfa'


def xor16(a, b):
    return bytes(x ^ y for x, y in zip(a, b))


def double_block(block):
    out = bytearray(16)
    carry = 0
    for i in range(15, -1, -1):
        out[i] = ((block[i] << 1) | carry) & 255
        carry = block[i] >> 7
    if carry:
        out[15] ^= 0x87
    return bytes(out)


def cmac4(key, message):
    if len(key) != 16 or len(message) > 16:
        raise ValueError('CMAC_FORMAT')
    first = double_block(cryptolib.aes(key, 1).encrypt(bytes(16)))
    if len(message) == 16:
        block = xor16(message, first)
    else:
        block = xor16(message + b'\x80' + bytes(15 - len(message)), double_block(first))
    return cryptolib.aes(key, 1).encrypt(block)[:4]


def encrypted_frame(dk, car_random, app_random, data):
    if len(dk) != 16 or len(car_random) != 8 or len(app_random) != 8 or len(data) != 12:
        raise ValueError('DK_FORMAT')
    keys = hashlib.sha256(dk + car_random + app_random).digest()
    plain = data + cmac4(keys[16:], data)
    cipher = cryptolib.aes(keys[:16], 2, car_random + app_random).encrypt(plain)
    return b'\x5b\xb5' + cipher + b'\xf5\xfa'


def auth_frame(dk, car_random, app_random):
    return encrypted_frame(dk, car_random, app_random, b'\xd8' + b'\xff' * 11)


def control_frame(dk, car_random, app_random, command, counter):
    if command not in (5, 7, 9, 12) or not 1 <= counter <= 65535:
        raise ValueError('CONTROL_FORMAT')
    data = bytes((0xe5, command, counter >> 8, counter & 255)) + b'\xff' * 8
    return encrypted_frame(dk, car_random, app_random, data)


class FrameReader:
    def __init__(self):
        self.pending = b''

    def feed(self, chunk):
        if len(chunk) > 512:
            self.pending = b''
            return []
        self.pending = (self.pending + bytes(chunk))[-1024:]
        out = []
        while len(self.pending) >= 20:
            frame = self.pending[:20]
            if (frame[:2] in (b'\xa5\x5a', b'\xb5\x5b') and frame[18:] == b'\xf5\xfa'
                    and crc8(frame[:17]) == frame[17]):
                out.append(frame[2:18])
                self.pending = self.pending[20:]
            else:
                self.pending = self.pending[1:]
        return out


def vehicle_random(payload):
    if len(payload) != 16 or payload[:2] != b'\x2a\xd6':
        raise ValueError('RANDOM_RESPONSE')
    if payload[2] != 1:
        raise ValueError('KEY_NOT_ACTIVE')
    if payload[11] != 1:
        raise ValueError('RANDOM_REJECTED')
    return payload[3:11]


def auth_result(payload):
    return len(payload) == 16 and payload[:2] == b'\x2b\xd8' and payload[2] == 1


def control_result(payload, command):
    return (len(payload) == 16 and payload[:2] == b'\x24\xe5'
            and payload[2] == command and payload[3] == 1)
