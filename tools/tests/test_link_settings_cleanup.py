import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, call, patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import link_device


class LinkSettingsCleanupTest(unittest.TestCase):
    def test_restores_pending_edits_even_when_disk_still_matches_the_baseline(self):
        baseline = {'location.name': '原地点', 'units.system': 'metric'}
        keys = set(baseline) | {'location.elevation'}
        disk = dict(baseline)
        live = {'location.name': '临时地点', 'location.elevation': 10, 'units.system': 'imperial'}
        device = Mock(serial='fixture')

        def apply_setting(command, key, value=None, reset=None):
            self.assertEqual('setting', command)
            if reset == 'true':
                live.pop(key, None)
            else:
                live[key] = value

        def flush_after_delay(_):
            disk.clear()
            disk.update(live)

        device.debug.side_effect = apply_setting
        with (
            TemporaryDirectory() as directory,
            patch.object(link_device, 'read_app_file', side_effect=lambda *_: json.dumps({'system': disk}).encode()),
            patch.object(link_device.time, 'sleep', side_effect=flush_after_delay),
            patch.object(link_device.time, 'monotonic', side_effect=[0, 7]),
        ):
            after = Path(directory) / 'after.json'
            link_device.restore_tested_settings(device, keys, baseline, after)
            self.assertEqual(baseline, json.loads(after.read_text()))
        self.assertEqual(baseline, disk)
        self.assertEqual([
            call('setting', key='location.elevation', reset='true'),
            call('setting', key='location.name', value='原地点'),
            call('setting', key='units.system', value='metric'),
        ], device.debug.call_args_list)

    def test_timeout_records_actual_overrides_and_stops(self):
        actual = {'location.name': '临时地点'}
        with (
            TemporaryDirectory() as directory,
            patch.object(link_device, 'read_app_file', return_value=json.dumps({'system': actual}).encode()),
            patch.object(link_device.time, 'sleep'),
            patch.object(link_device.time, 'monotonic', side_effect=[0, 7]),
        ):
            after = Path(directory) / 'after.json'
            with self.assertRaisesRegex(RuntimeError, 'Settings restoration failed'):
                link_device.restore_tested_settings(Mock(serial='fixture'), {'location.name'}, {'location.name': '原地点'}, after)
            self.assertEqual(actual, json.loads(after.read_text()))
