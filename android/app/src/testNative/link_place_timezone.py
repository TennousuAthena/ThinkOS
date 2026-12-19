import json
import os
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[4]
ANDROID = ROOT / 'android'
BUILD = ANDROID / 'app/build'
SUITE = 'moe.kiwi.thinkos.link.LinkSettingsTest'
TEST = 'linkPlaceSelectionsAndResetsPublishCompleteLocations'


def check_native_callers(jar):
    prefix = 'moe/kiwi/thinkos/'
    updater = prefix + 'update/UpdaterClient'
    system_zone = prefix + 'device/SystemTimeZone'
    device_calls = prefix + 'plugin/PluginRuntime$DeviceCalls'
    expected = {(updater, 'setTimeZone'): system_zone, (system_zone, 'set'): device_calls}
    callers = {target: set() for target in expected}
    method_ref = re.compile(r'= (?:Interface)?Methodref\s+[#.\d]+\s+// ([\w/$]+)\."?([\w$-]+)"?:')
    javap = Path(os.environ['JAVA_HOME']) / 'bin/javap' if 'JAVA_HOME' in os.environ else 'javap'
    with ZipFile(jar) as classes:
        for path in classes.namelist():
            if not path.endswith('.class'):
                continue
            data = classes.read(path)
            if system_zone.encode() not in data and not (updater.encode() in data and b'setTimeZone' in data):
                continue
            owner = path.removesuffix('.class')
            output = subprocess.check_output([javap, '-v', '-p', '-classpath', jar, owner.replace('/', '.')], text=True)
            for target_owner, name in method_ref.findall(output):
                target = target_owner, name.partition('-')[0]
                if target not in expected or owner.startswith(f'{target_owner}${target[1]}$'):
                    continue
                caller = expected[target] if owner.startswith(expected[target] + '$') else owner
                callers[target].add(caller)
    for target, allowed in expected.items():
        if callers[target] != {allowed}:
            raise AssertionError(f'{target} has callers {sorted(callers[target])}, expected {allowed}')
        print(f'{allowed} -> {target[0]}.{target[1]}', flush=True)


def main():
    lua = Path(sys.argv[1]).resolve(strict=True)
    subprocess.run([ANDROID / 'gradlew', ':app:testDebugUnitTest', '--tests', SUITE + '.' + TEST, '--rerun',
                    *sys.argv[2:]], cwd=ANDROID, check=True)
    suite = ET.parse(BUILD / 'test-results/testDebugUnitTest' / f'TEST-{SUITE}.xml').getroot()
    prefix = 'Link place notifications '
    record, = [line for line in suite.findtext('system-out', '').splitlines() if line.startswith(prefix)]
    places = json.loads(record[len(prefix):])
    subprocess.run([lua, 'tools/tests/settings_navigation_test.lua', 'plugins/settings/main.lua',
                    *(value for place in places for value in place)], cwd=ROOT, timeout=15, check=True)
    jar, = (BUILD / 'intermediates/runtime_app_classes_jar/debug').glob('*/classes.jar')
    check_native_callers(jar)


if __name__ == '__main__':
    main()
