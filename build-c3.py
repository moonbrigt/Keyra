"""Build and verify the local application modules. Never opens a serial port."""
import argparse
import hashlib
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / 'car-tuner'))
from pack_update import generate, payload, split


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--output', type=Path, default=ROOT / 'build' / 'vehicle-main.py')
    args = parser.parse_args()
    generate()
    data, version = payload()
    pins = (ROOT / 'src' / 'FirstFiles.java').read_text(encoding='utf-8')
    digest = hashlib.sha256(data).hexdigest()
    if ('VERSION="' + version + '"') not in pins or ('PROGRAM="' + digest + '"') not in pins:
        raise ValueError('C3 program does not match the first-install metadata')
    for name, source in split(data).items():
        compile(source, name, 'exec')
    if args.output.exists() and args.output.read_bytes() != data:
        raise FileExistsError('Choose a fresh output path')
    args.output.parent.mkdir(exist_ok=True, parents=True)
    args.output.write_bytes(data)
    print('Verified C3 application bundle:', args.output)


if __name__ == '__main__':
    main()
