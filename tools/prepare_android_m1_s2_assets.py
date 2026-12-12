"""Prepare the pinned complete S2 input for the Android Profile test APK."""
import argparse
from pathlib import Path
import shutil

from mobile_sqlite_s2_fixture import pinned_bodies
from verify_sqlite_s2_checkpoint import assets


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True, help='Directory from generateS2CheckpointFixtures')
    parser.add_argument('--output', type=Path, required=True, help='Fresh Android test assets directory')
    args = parser.parse_args()
    pinned_bodies(args.input)
    originals = assets()
    assert len(originals) == 16
    fixture = args.output / 'm1-s2'
    args.output.mkdir(parents=True, exist_ok=False)
    fixture.mkdir()
    shutil.copyfile(args.input / 's2-before.bin', fixture / 'body')
    for digest, (payload, _) in originals.items():
        (fixture / digest).write_bytes(payload)


if __name__ == '__main__':
    main()
