import json
import subprocess
import sys
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


class LinkGenerationTest(unittest.TestCase):
    def test_factory_layout_matches_reference_day_and_night_cycles(self):
        defaults = json.loads((ROOT / 'shared/deck/defaults.json').read_text())
        self.assertEqual(['home.main', 'clock.face', 'aero.main', 'gallery.slideshow', 'tiles.apps',
                          'tiles.main', 'weather.detail'], defaults['order'])
        self.assertEqual({'home': 'home.main', 'ambient': 'home.main', 'sleep': 'clock.face'}, defaults['roles'])
        declared = {}
        for manifest in (ROOT / 'plugins').glob('*/manifest.json'):
            plugin = json.loads(manifest.read_text())
            for page in plugin.get('pages', []):
                declared[plugin['id'] + '.' + page['id']] = page.get('roles', [])
        for role, key in defaults['roles'].items():
            self.assertIn(role, declared[key])
        night = [key for key in defaults['order'] if key == defaults['roles']['sleep'] or 'ambient' not in declared[key]]
        self.assertEqual(['clock.face', 'aero.main', 'tiles.apps', 'tiles.main', 'weather.detail'], night)

    def test_wire_models_match_the_shared_contract(self):
        for generator in ('gen_link_kotlin.py', 'gen_dart.py'):
            with self.subTest(generator=generator):
                subprocess.run([sys.executable, str(ROOT / 'shared/gen' / generator), '--check'], check=True, capture_output=True)
