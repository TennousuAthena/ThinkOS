"""Run P4 registry acceptance on the exclusively assigned HUA0BWUT using a prepared fresh APK pair."""
import argparse
from contextlib import contextmanager, ExitStack
import json
import os
from pathlib import Path
import re
import secrets
import select
import shlex
import shutil
import signal
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from link_registry_acceptance import Acceptance
from link_registry_prepare import ROOT, PACKAGE, RUNNER, isolated, inspect_pair, need, source_digest, source_files
from registry_device import TouchWatch, focused_component, home_candidates, home_component
from registry_fixture_device import Device, ORIGINAL, STATE, component_package, owner_identity, pid_logs
from registry_fixture_origin import Material, Origin

SERIAL = 'HUA0BWUT'
MAIL = 'cache/link-registry-witness/'
PROTECTED = (ORIGINAL, ORIGINAL + '.regfixture', ORIGINAL + '.regfixture.test', ORIGINAL + '.test')


def until(predicate, timeout, message, interval=.2):
    end = time.monotonic() + timeout
    while True:
        result = predicate()
        if result:
            return result
        if time.monotonic() >= end:
            raise RuntimeError(message)
        time.sleep(interval)


def package_names(device):
    return {line[8:] for line in device.shell('pm', 'list', 'packages', '-u').splitlines() if line.startswith('package:')}


def package_info(device, package):
    rows = device.shell('pm', 'path', package, check=False).strip().splitlines()
    if not rows:
        return None
    need(len(rows) == 1 and rows[0].startswith('package:/'), 'Unknown installed APK layout')
    sha = device.shell('sha256sum', rows[0][8:]).split()[0]
    uid = re.search(r'\buserId=(\d+)', device.shell('dumpsys', 'package', package))
    need(uid and re.fullmatch('[0-9a-f]{64}', sha), 'Cannot identify installed APK')
    return int(uid[1]), sha


def owner_state(device):
    return (home_component(device), home_candidates(device), owner_identity(device.shell('dumpsys', 'device_policy')),
            {name: package_info(device, name) for name in PROTECTED})


def playing(device):
    rows = device.shell('dumpsys', 'media_session')
    need('MEDIA SESSION SERVICE' in rows and 'Sessions Stack' in rows, 'Media-session report unavailable')
    return bool(re.search(r'\bstate\s*=\s*3\b', rows))


def private_player_folders(device, package):
    need(PACKAGE.fullmatch(package), 'Player setup requires a fresh registry clone')
    target = 'files/settings/local.json'
    config = json.dumps({'player': {'music_dir': '', 'video_dir': ''}})
    script = 'set -C; umask 077; mkdir -p files && mkdir files/settings && echo "$1" > "$2" && cat "$2"'
    observed = device.shell('run-as', package, 'sh', '-c', script, 'fixture', config, target)
    need(json.loads(observed) == json.loads(config), 'Fresh private media folder settings did not persist')


def wait_setup(witness, ready, timeout, message, report):
    deadline = time.monotonic() + timeout
    waiting_since = None
    while True:
        component = component_package(focused_component(witness.device))
        now = time.monotonic()
        if component not in (None, ORIGINAL, witness.package):
            if waiting_since is None:
                waiting_since = now
                report('setup_blocked_on_external_window_waiting_for_owner', True)
            remaining = witness.prompt_budget - (now - waiting_since)
            if remaining <= 0:
                raise RuntimeError('Pending: Android setup window still blocks the fixture after ten minutes')
            time.sleep(min(1, remaining))
            continue
        if waiting_since is not None:
            delay = now - waiting_since
            witness.prompt_budget -= delay
            deadline += delay
            waiting_since = None
        witness.watch.check()
        need(witness.process.poll() is None, 'Fixture instrumentation ended during setup')
        if component == witness.package:
            result = ready()
            if result:
                return result
        need(now < deadline, message)
        time.sleep(.2)


def volumes(device):
    script = 'for stream in 0 1 2 3 4 5 6 7 8 9 10; do media volume --stream "$stream" --get || exit 1; done'
    values = re.findall(r'\bvolume is (\d+) in range', device.shell('sh', '-c', script))
    need(len(values) == 11, 'Could not read every API-27 volume stream')
    return list(map(int, values))


@contextmanager
def muted(device, report):
    original = volumes(device)
    need(not playing(device), 'Android reports active playback before the test')
    try:
        for index in (1, 2, 3, 4, 5):
            if original[index]:
                device.shell('media', 'volume', '--stream', index, '--set', 0)
        need(volumes(device)[1:6] == [0] * 5, 'Could not establish five muted streams')
        yield
    finally:
        until(lambda: not playing(device), 10, 'A session is playing. Volumes remain muted')
        current = volumes(device)
        for index in (1, 2, 4, 5, 3):
            if original[index] != current[index]:
                need(not playing(device), 'Playback began during stream restoration')
                device.shell('media', 'volume', '--stream', index, '--set', original[index])
        for index, value in enumerate(volumes(device)):
            if value != original[index]:
                need(not playing(device), 'Playback began during stream restoration')
                device.shell('media', 'volume', '--stream', index, '--set', original[index])
        need(volumes(device) == original and not playing(device), 'All volume streams and playback must match baseline')
        report('all_11_streams_restored_and_zero_playing_sessions', True)


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(4)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(4)


class Witness:
    def __init__(self, device, package, material, port, watch):
        self.device, self.package, self.ident, self.watch = device, package, material.ident, watch
        self.sequence, self.pid = 0, None
        self.prompt_budget = 600
        command = ['am', 'instrument', '-w', '-e', 'mirror', material.base_url, '-e', 'port', str(port), package + '.test/' + RUNNER]
        self.process = subprocess.Popen(device.base + ['shell', '-T', shlex.join(command)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)

    def wait(self, predicate, timeout, message, interval=.2):
        def observe():
            self.watch.check()
            need(self.process.poll() is None, 'Fixture instrumentation exited before ' + message)
            return predicate()
        return until(observe, timeout, message, interval)

    def read(self, path):
        return self.device.shell('run-as', self.package, 'sh', '-c',
                                 'if [ -f "$1" ]; then cat "$1"; fi', 'fixture', path)

    def reply(self, sequence):
        raw = self.read(MAIL + 'reply')
        if raw:
            doc = json.loads(raw)
            if doc['sequence'] == sequence:
                return doc
        return None

    def command(self, action):
        self.watch.check()
        self.sequence += 1
        payload = json.dumps({'sequence': self.sequence, 'action': action}).encode()
        command = ['run-as', self.package, 'sh', '-c', 'cd "' + MAIL + '" && test ! -e command && cat > command.new && mv command.new command']
        result = subprocess.run(self.device.base + ['shell', '-T', shlex.join(command)], input=payload, capture_output=True, timeout=8)
        need(result.returncode == 0, 'Could not submit fixture observer command')
        if action == 'finish':
            raw, _ = self.process.communicate(timeout=12)
            need(b'probe=complete' in raw and b'INSTRUMENTATION_CODE: -1' in raw, 'Instrumentation did not finish cleanly')
            return None
        return self.wait(lambda: self.reply(self.sequence), 12, 'fixture observer ' + action)

    def hub(self):
        sequence = self.command('hub')['sequence']
        def completed():
            hub = self.command('snapshot')['hub']
            return hub if hub.get('sequence') == sequence else None
        return self.wait(completed, 15, 'Hub did not return fresh public Lua results')

    def record(self):
        rows = json.loads(self.read(STATE) or '{}').get('installed', [])
        need(len(rows) <= 1 and all(item['id'] == self.ident for item in rows), 'Unexpected registry install in fresh UID')
        return rows[0] if rows else None

    def ledger(self):
        return json.loads(self.read('files/registry/ledger.json') or '{}')

    def marker(self, marker, version):
        raw = self.device.adb('logcat', '-d', '-t', '1600', '-v', 'epoch', '--pid=' + str(self.pid), '-s', 'ThinkOS:V')
        suffix = r'\[plugin:' + re.escape(self.ident) + r'\]\s+' + marker + r'\s+' + re.escape(version) + r'\s*$'
        return any(re.search(suffix, line) for line in pid_logs(raw.decode(errors='replace'), self.pid))


class Peer:
    def __init__(self, dart):
        self.process = subprocess.Popen([dart, '--packages=' + str(ROOT / 'companion/packages/thinkos_link/.dart_tool/package_config.json'),
                                         str(HERE / 'link_registry_client.dart')], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.DEVNULL)

    def call(self, action, **args):
        self.process.stdin.write(json.dumps({'action': action, **args}).encode() + b'\n')
        self.process.stdin.flush()
        need(select.select([self.process.stdout], [], [], 45)[0], 'Timed out waiting for paired Link client')
        line = self.process.stdout.readline(1024 * 1024 + 1)
        need(line.endswith(b'\n'), 'Paired Link peer ended without a bounded reply')
        reply = json.loads(line)
        need('failure' not in reply, 'Paired Link ' + action + ' failed (' + str(reply.get('failure', ''))[:60] + ')')
        return reply


@contextmanager
def isolated_network(device, package, uid):
    need(PACKAGE.fullmatch(package) and 10000 <= uid < 200000 and
         int(device.shell('run-as', package, 'id', '-u').strip()) == uid, 'Network cut requires the verified fresh UID')
    rule = ['OUTPUT', '!', '-o', 'lo', '-m', 'owner', '--uid-owner', str(uid), '-m', 'comment', '--comment',
            'link-registry-' + package.rsplit('.', 1)[1], '-j', 'REJECT']
    def change(program, operation):
        command = [program, operation, 'OUTPUT', '1', *rule[1:]] if operation == '-I' else [program, operation, *rule]
        return subprocess.run(device.base + ['shell', '-T', shlex.join(['su', '-c', shlex.join(command)])],
                              capture_output=True, timeout=12).returncode
    def remove(program):
        if change(program, '-C') == 0:
            need(change(program, '-D') == 0, 'Could not remove owned UID rule')
        need(change(program, '-C') == 1, 'Owned UID rule did not disappear')
    with ExitStack() as cleanup:
        for program in ('iptables', 'ip6tables'):
            need(change(program, '-C') == 1, 'Cannot establish fresh scoped network rule')
            cleanup.callback(remove, program)
            need(change(program, '-I') == 0 and change(program, '-C') == 0, 'Scoped UID network cut failed')
        yield


def inspect_original():
    result = subprocess.run([sys.executable, '-BI', str(HERE / 'link_management_state.py'), 'before', '--output',
                             str(ROOT / 'artifacts/link/LINK-4')], capture_output=True, timeout=50)
    need(result.returncode == 0, 'Original P4 private baseline differs; original snapshot retained')


def execute(directory, dart, report):
    need(isolated(directory), 'Expected owner-private host preparation')
    plan = json.loads((directory / 'prepared.json').read_text())
    material = Material.open(plan['material'])
    package = plan['package']
    need(PACKAGE.fullmatch(package) and source_digest(source_files(), ROOT) == plan['source'], 'Rebuild the fixture from current production sources')
    app, test = Path(plan['app']), Path(plan['test'])
    need(inspect_pair(app, test, package, material) == plan['sha256'], 'Prepared APK pair changed')
    device = Device(SERIAL)
    need(device.shell('getprop', 'ro.serialno').strip() == SERIAL and device.shell('getprop', 'ro.build.version.sdk').strip() == '27',
         'Physical reference device mismatch')
    inspect_original()
    original = owner_state(device)
    original_ui = device.state(package=ORIGINAL)
    need(component_package(original[0]) == ORIGINAL and component_package(focused_component(device)) == ORIGINAL and original[2],
         'Official HOME, foreground and Device Owner required')
    need({package, package + '.test'}.isdisjoint(package_names(device)), 'Probe package or retained data already exists')
    network = device.shell('ip', '-4', 'route', 'get', material.bind)
    host = re.search(r'\bsrc ([\d.]+)', network)
    need(host and not host[1].startswith('127.'), 'No physical LAN route to fixture mirror')
    port = 23000 + secrets.randbelow(22000)
    need(not re.search(':' + str(port) + r'\s', device.shell('netstat', '-tln')), 'Fixture Link port is busy')

    def uninstall(name, expected):
        info = package_info(device, name)
        if info:
            need(info[1] == expected, 'Refusing to remove APK with unexpected bytes')
            need(b'Success' in device.adb('uninstall', name), 'Could not remove fresh probe package')
        need(name not in package_names(device), 'Fresh APK or retained data still present')

    def restored_foreground():
        def foreground():
            return component_package(focused_component(device))
        if foreground() in (package, None):
            device.shell('am', 'start', '-n', ORIGINAL + '/.MainActivity')
        until(lambda: foreground() == ORIGINAL, 25, 'Official app did not regain foreground')
        ui = device.state(package=ORIGINAL)
        need((ui['page'], ui['variant']) == (original_ui['page'], original_ui['variant']), 'Official page/variant differs after fixture run')

    def restore_original():
        restored_foreground()
        need(owner_state(device) == original, 'HOME, Device Owner or protected APK identity differs')
        need({package, package + '.test'}.isdisjoint(package_names(device)), 'Fresh clone or test APK still installed')
        report('fresh_clone_and_instrumentation_removed', True)
        inspect_original()
        report('official_baseline_foreground_and_protected_packages_match', True)

    with ExitStack() as cleanup:
        cleanup.callback(restore_original)
        watch = TouchWatch(device)
        cleanup.callback(watch.close)
        cleanup.enter_context(muted(device, report))
        origin = cleanup.enter_context(Origin(material))
        for name, path, expected in zip((package, package + '.test'), (app, test), plan['sha256']):
            watch.check()
            cleanup.callback(uninstall, name, expected)
            need(b'Success' in device.adb('install', '-t', str(path), timeout=120), 'Fresh-only installation failed')
            need(package_info(device, name)[1] == expected, 'Installed APK digest differs')
        uid = package_info(device, package)[0]
        need(uid != package_info(device, package + '.test')[0] and all(info is None or uid != info[0] for info in original[3].values()),
             'Fixture does not have an independent UID')
        private_player_folders(device, package)
        report('fresh_fixture_player_uses_app_private_folders', True)
        witness = Witness(device, package, material, port, watch)
        cleanup.callback(stop_process, witness.process)
        witness.wait(lambda: witness.read(MAIL + 'waiting') == 'ready', 40, 'fixture ready for launcher')
        need(component_package(focused_component(device)) == ORIGINAL, 'Original foreground changed before launch')
        device.shell('am', 'broadcast', '-n', ORIGINAL + '/moe.kiwi.thinkos.DebugReceiver', '--es', 'command', 'foreign_launch', '--es', 'value', package)
        wait_setup(witness, lambda: witness.reply(0), 40, 'Fresh MainActivity never received foreground', report)
        wait_setup(witness, lambda: witness.command('snapshot')['pairReady'], 30, 'Fixture Settings page did not become ready', report)
        witness.command('pair')
        def pairing_shown():
            result = witness.command('snapshot')['pairingResult']
            need(result != 'refused', 'Link refused to open pairing from the fixture Settings page')
            return result == 'shown'
        wait_setup(witness, pairing_shown, 20, 'No callback from the fixture pairing dialog', report)
        report('fresh_clone_settings_opened_native_link_pairing', True)
        def qr():
            raw = device.adb('exec-out', 'screencap', '-p')
            scan = subprocess.run(['zbarimg', '--quiet', '--raw', '-'], input=raw, capture_output=True, timeout=6)
            return scan.stdout.decode().strip() if scan.returncode == 0 and scan.stdout.startswith(b'thinkos-link://pair?') else None
        pairing = wait_setup(witness, qr, 35, 'Fresh device pairing QR did not appear', report)
        forward = device.adb('forward', 'tcp:0', 'tcp:' + str(port)).decode().strip()
        need(forward.isdigit(), 'ADB did not allocate a fresh loopback observation port')
        cleanup.callback(device.adb, 'forward', '--remove', 'tcp:' + forward)
        peer = Peer(dart)
        cleanup.callback(stop_process, peer.process)
        need(peer.call('pair', qr=pairing, host=host[1], port=port, forward=int(forward), id=material.ident)['paired'], 'Pairing failed')
        del pairing
        wait_setup(witness, lambda: witness.command('snapshot')['focused'], 15, 'Pairing dialog stayed open after QR exchange', report)
        witness.command('returnFromPairing')
        report('fresh_uid_paired_over_lan_and_authenticated_event_stream_open', True)
        Acceptance(peer, witness, origin, lambda: isolated_network(device, package, uid), report).run()
        peer.call('finish')
        witness.command('finish')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--prepared', type=Path, required=True)
    parser.add_argument('--dart', default=shutil.which('dart'))
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    need(args.dart and shutil.which('zbarimg') and shutil.which('adb'), 'Dart, zbarimg and adb are required')
    os.environ['ADB_MDNS'] = '0'
    os.umask(0o077)
    args.output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with args.output.open('x') as stream:
        data = {'device': SERIAL, 'complete': False, 'checks': []}
        def save():
            stream.seek(0)
            json.dump(data, stream, indent=2)
            stream.truncate()
            stream.flush()
            os.fsync(stream.fileno())
        def report(check, value):
            data['checks'].append({'check': check, 'observed': value})
            save()
            print(check, value, flush=True)
        def interrupt(*_):
            raise KeyboardInterrupt()
        signal.signal(signal.SIGTERM, interrupt)
        save()
        try:
            execute(args.prepared.resolve(), args.dart, report)
            data['complete'] = True
        except BaseException as error:
            data['failure'] = str(error) if type(error) is RuntimeError else type(error).__name__
            print(data['failure'], file=sys.stderr, flush=True)
            return 1
        finally:
            save()
    return 0


if __name__ == '__main__':
    sys.exit(main())
