#!/usr/bin/env python3
"""Validate the owner's offline Sparrow calibration JSON and optionally write a powerd v1 profile."""
import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'shared/gen'))
sys.path.insert(0, str(ROOT / 'tools'))
from release_tools import exclusive_write, regular
from schema_tools import validate

SCHEMA = json.loads((ROOT / 'shared/schema/settings/sparrow-power-calibration.json').read_text())
WIRE_FIELDS = ('interval_ms', 'debounce', 'trip_uv', 'hard_uv', 'recover_uv', 'off_uv', 'margin_uv', 'recover_ms', 'hold_ms')


def unique_fields(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError('Duplicate calibration field: ' + name)
        result[name] = value
    return result


def render(record):
    validate(record, SCHEMA)
    if not record['off_uv'] < record['hard_uv'] < record['trip_uv'] < record['recover_uv']:
        raise ValueError('Expected off_uv < hard_uv < trip_uv < recover_uv')
    encoded = ['sparrowprc-v1', record['firmware'], record['serial']]
    encoded.extend(str(int(record[name])) for name in WIRE_FIELDS)
    return (' '.join(encoded) + '\n').encode('ascii')


def invalid_number(value):
    raise ValueError('Calibration values must be decimal integers')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True, help='Measured values for one device in schema version 1')
    parser.add_argument('--output', type=Path, help='Create a new owner-only profile; omit to validate only')
    args = parser.parse_args()
    try:
        with regular(args.input, limit=4096).open('rb') as stream:
            raw = stream.read(4097)
        if len(raw) > 4096:
            raise ValueError('Calibration JSON exceeds 4096 bytes')
        record = json.loads(raw.decode('utf-8'), object_pairs_hook=unique_fields,
                            parse_float=invalid_number, parse_constant=invalid_number)
        data = render(record)
        if args.output is not None:
            exclusive_write(args.output.parent.resolve(strict=True) / args.output.name, data, private=True)
    except (ValueError, OSError, OverflowError, RecursionError) as error:
        parser.exit(2, f'Invalid calibration or output: {error}\n')
    print(args.output if args.output is not None else 'OK sparrowprc calibration')


if __name__ == '__main__':
    main()
