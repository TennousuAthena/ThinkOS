"""Capture and compare the reference device's P4 acceptance baseline."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / 'tools'), str(ROOT / 'tools/tests')]
from device_app_files import read_app_file
from media_device import Device


def snapshot(device):
    def document(path):
        raw = read_app_file(device.serial, path)
        return None if raw is None else json.loads(raw)

    settings = document('files/settings/local.json') or {}
    clients = document('no_backup/link/clients.json') or {}
    return dict(settings=settings, server=document('files/settings/server.json'),
                deck=document('files/deck.json'), installed=document('files/plugins/installed.json'),
                registry=document('files/plugins/registry-state.json'),
                plugins={key: value for key, value in settings.get('system', {}).items() if key.startswith('plugins.')},
                clients=sorted(hashlib.sha256(json.dumps(item, sort_keys=True).encode()).hexdigest() for item in clients.get('clients', [])),
                volume=device.media_volume(), playing=device.media_session_playing(),
                wifi=device.shell('settings', 'get', 'global', 'wifi_on').strip(),
                timezone=device.shell('getprop', 'persist.sys.timezone').strip(),
                home=device.shell('cmd', 'package', 'resolve-activity', '--brief', '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.HOME').strip().splitlines()[-1])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('phase', choices=('before', 'after'))
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--serial', default='HUA0BWUT')
    args = parser.parse_args()
    os.environ['ADB_MDNS'] = '0'
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=True)
    value = snapshot(Device(args.serial))
    baseline = args.output / 'device-before.json'
    if args.phase == 'before' and baseline.exists():
        if json.loads(baseline.read_text()) != value:
            raise RuntimeError('Existing reference baseline differs; original snapshot preserved')
        return
    (args.output / ('device-' + args.phase + '.json')).write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')
    if args.phase == 'after':
        original = json.loads(baseline.read_text())
        differences = [key for key in original if original[key] != value[key]]
        if differences: raise RuntimeError('Device baseline differs in ' + ', '.join(differences))
    print(args.phase, 'paired', len(value['clients']), 'volume', value['volume'], 'playing', value['playing'], 'wifi', value['wifi'])


if __name__ == '__main__':
    main()
