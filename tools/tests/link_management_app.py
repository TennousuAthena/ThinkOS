"""Run the macOS P4 integration test with HUA0BWUT and two loopback Link servers.

From the repository root: python3 tools/tests/link_management_app.py --run
Use --loopback for the same UI test in flutter_tester with three disposable servers.
Put the Chinese Android debug APK in the foreground with USB and Wi-Fi connected.
The host needs Flutter, adb, zbarimg and openssl. The owner runs the surrounding
device snapshots and mute/restore. LaunchServices attributes local-network
permission to the test App. Only the owner handles a macOS permission dialog.
"""
import argparse
from contextlib import ExitStack, contextmanager
import ctypes
import json
import os
from pathlib import Path
import plistlib
import re
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / 'companion/app'
SERIAL = 'HUA0BWUT'
STAGES = ('overview', 'check', 'download', 'export', 'original-preview', 'original-restore',
          'preview', 'restore', 'consent', 'cleanup')
TEARDOWN = {'unmount', 'devices', 'credentials', 'input', 'surface'} | {
    f'{peer}-{action}' for peer in ('physical', 'sim0', 'sim1') for action in ('revoke', 'close')}
FAULT = re.compile(r'(framework|reported|test|teardown) '
                   r'(AssertionError|TestFailure|FlutterError|TimeoutException|LinkProblem|SocketException|'
                   r'FormatException|StateError|TypeError|Exception) '
                   r'(unavailable:0|[a-z][a-z0-9_]{0,63}\.dart:[1-9]\d{0,5}) (\d{1,6})')


class RunError(Exception):
    pass


@contextmanager
def on_exit(step, action):
    try:
        yield
    finally:
        primary = sys.exc_info()[1]
        print(f'P4 teardown {step} start', flush=True)
        try:
            action()
        except Exception as error:
            trace = error.__traceback__
            line = 0
            while trace:
                if trace.tb_frame.f_code.co_filename == __file__:
                    line = trace.tb_lineno
                trace = trace.tb_next
            kind = next((cls.__name__ for cls in (RunError, TimeoutError, OSError, subprocess.SubprocessError)
                         if isinstance(error, cls)), 'Exception')
            print(f'P4 teardown {step} fail {kind} link_management_app.py:{line}', flush=True)
            if primary is None:
                raise RunError(f'Cleanup failed at {step} (link_management_app.py:{line}).') from None
        else:
            print(f'P4 teardown {step} ok', flush=True)


@contextmanager
def deadline(seconds):
    def expired(*_):
        raise TimeoutError

    old = signal.signal(signal.SIGALRM, expired)
    signal.alarm(seconds)
    try:
        yield
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, old)


@contextmanager
def child(command, **options):
    process = subprocess.Popen(command, start_new_session=True, **options)
    try:
        yield process
    finally:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGTERM)
            try:
                process.wait(timeout=4)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait(timeout=4)
        for stream in (process.stdin, process.stdout):
            if stream:
                stream.close()


def flutter_binary(explicit):
    if explicit:
        return explicit
    if shutil.which('flutter'):
        return 'flutter'
    properties = APP / 'android/local.properties'
    if properties.is_file():
        for line in properties.read_text().splitlines():
            if line.startswith('flutter.sdk='):
                return Path(line.split('=', 1)[1]) / 'bin/flutter'
    raise RunError('Pass --flutter /path/to/flutter.')


def source_names(flutter):
    sdk = Path(shutil.which(str(flutter)) or flutter).resolve().parents[1] / 'packages'
    roots = [sdk / package / 'lib' for package in ('flutter', 'flutter_test', 'integration_test')]
    roots += [APP / 'lib', APP.parent / 'packages/thinkos_link/lib']
    return {'management_devices_test.dart'} | {path.name for root in roots for path in root.rglob('*.dart')}


def product():
    config = (APP / 'macos/Runner/Configs/AppInfo.xcconfig').read_text()
    name = re.search(r'^PRODUCT_NAME\s*=\s*([^\n]+)', config, re.MULTILINE).group(1).strip()
    bundle = APP / 'build/macos/Build/Products/Debug' / (name + '.app')
    info = bundle / 'Contents/Info.plist'
    if info.exists():
        with info.open('rb') as stream:
            name = plistlib.load(stream)['CFBundleExecutable']
    return bundle, (bundle / 'Contents/MacOS' / name).resolve()


def process_path(pid):
    name = ctypes.create_string_buffer(4096)
    library = ctypes.CDLL('/usr/lib/libproc.dylib')
    if library.proc_pidpath(pid, name, len(name)) > 0:
        return os.fsdecode(name.value)
    return None


def app_pids(executable):
    pids = subprocess.check_output(['/bin/ps', '-x', '-o', 'pid='], timeout=6).split()
    return {int(pid) for pid in pids if process_path(int(pid)) == str(executable)}


def check_idle(executable):
    existing = app_pids(executable)
    if existing:
        raise RunError(f'The target App is already open (PID {sorted(existing)}). Close it before running.')
    return existing


def build(flutter):
    check_idle(product()[1])
    print('Building the macOS integration entry point.', flush=True)
    with child([flutter, 'build', 'macos', '--debug', '--no-pub',
                '--dart-define=INTEGRATION_TEST_SHOULD_REPORT_RESULTS_TO_NATIVE=false',
                '--target', 'integration_test/management_devices_test.dart'], cwd=APP,
               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as compiler:
        if compiler.wait(timeout=600) != 0:
            raise RunError('Flutter could not build the integration entry point.')
    return product()


def send_line(stream, data):
    stream.write(data + b'\n')
    stream.flush()


def sim_reply(sim):
    line = sim.stdout.readline(8193)
    if not line.endswith(b'\n') or len(line) > 8192:
        raise RunError('The simulator control channel closed or exceeded its reply limit.')
    return json.loads(line)


def simulator_window(sim, servers, index):
    send_line(sim.stdin, f'{index} open'.encode())
    answer = sim_reply(sim)
    if answer.get('open') is not True:
        raise RunError('The simulator did not open its pairing window.')
    return dict(qr=answer['qr'], id=servers[index]['deviceId'])


class Reference:
    def __init__(self):
        sys.path[:0] = [str(ROOT / 'tools'), str(ROOT / 'tools/tests')]
        from device_app_files import read_app_file
        from media_device import Device

        self.device = Device(SERIAL)
        self.read_file = read_app_file
        self.client = str(uuid.uuid4())
        self.label = 'P4 UI ' + self.client[:12]
        self.tree = '/data/local/tmp/p4-ui-' + self.client + '.xml'
        self.page = None
        self.before = None
        self.opened = False
        self.initial_enabled = None
        self.paired = False
        self.uri = None

    def clients(self):
        raw = self.read_file(SERIAL, 'no_backup/link/clients.json')
        return {row['clientId']: row['name'] for row in json.loads(raw or b'{}').get('clients', [])}

    def control(self, matches, *, scroll=False):
        from device_hierarchy import dump_hierarchy, node_bounds, visible_nodes

        end = time.monotonic() + 12
        while time.monotonic() < end:
            dump_hierarchy(SERIAL, self.tree, compressed=True)
            hierarchy = ET.fromstring(self.device.shell('cat', self.tree))
            nodes = list(visible_nodes(hierarchy))
            for node in nodes:
                if matches(node):
                    return node
            if scroll:
                pane = next((node for node in nodes if node.get('scrollable') == 'true'), None)
                if pane is not None:
                    left, top, right, bottom = node_bounds(pane)
                    middle = (left + right) // 2
                    inset = (bottom - top) // 5
                    self.device.shell('input', 'swipe', middle, bottom - inset, middle, top + inset, 350)
        raise RunError('The requested Android pairing control did not appear.')

    def tap(self, label, *, confirm=False, scroll=False):
        from device_hierarchy import node_bounds

        node = self.control(lambda node: node.get('resource-id') == 'android:id/button1' if confirm else
                            label in (node.get('text'), node.get('content-desc', '').split(', ', 1)[0]),
                            scroll=scroll)
        left, top, right, bottom = node_bounds(node)
        self.device.tap((left + right) // 2, (top + bottom) // 2)

    def enabled(self):
        node = self.control(lambda node: node.get('class') == 'android.widget.Switch' and
                            node.get('content-desc', '').split(', ', 1)[0] == '启用伙伴连接')
        if node.get('checked') not in ('true', 'false'):
            raise RunError('HUA0BWUT did not report its Link switch state.')
        return node.get('checked') == 'true'

    def qr(self):
        end = time.monotonic() + 12
        while time.monotonic() < end:
            scan = subprocess.run(['zbarimg', '--quiet', '--raw', '-'], capture_output=True, timeout=5,
                                  input=self.device.adb('exec-out', 'screencap', '-p', timeout=5))
            uri = scan.stdout.strip()
            if scan.returncode == 0 and len(uri) <= 4096 and uri.startswith(b'thinkos-link://pair?'):
                return uri.decode('ascii')
            time.sleep(.2)
        return None

    def open(self):
        from ui_walkthrough import broadcast_json

        device = self.device
        resumed = device.shell('dumpsys', 'activity', 'activities').splitlines()
        if device.serial != SERIAL or not any('mResumedActivity' in line and 'moe.kiwi.thinkos/' in line for line in resumed):
            raise RunError('Bring the ThinkOS debug APK to the foreground on HUA0BWUT.')
        self.before = self.clients()
        if len(self.before) >= 8 or self.client in self.before or self.label in self.before.values():
            raise RunError('The reference device has no free pairing slot for this run.')
        self.page = broadcast_json(device, 'ui_state')['page']
        device.debug('hold_attention', value='ENGAGED')
        self.enter()
        self.initial_enabled = self.enabled()
        return self.open_window()

    def open_window(self):
        self.tap('配对新伙伴')
        self.opened = True
        self.uri = self.qr()
        if not self.uri:
            raise RunError('HUA0BWUT did not display a readable pairing QR.')
        return self.uri

    def enter(self):
        self.device.debug('page', value='home.main')
        self.device.debug('settings', value='system')
        self.tap('ThinkOS 伙伴')

    def verify_pair(self):
        if self.clients().get(self.client) != self.label:
            raise RunError('HUA0BWUT did not register this run’s client ID and label.')
        self.paired = True
        self.uri = None

    def cleanup(self):
        if self.page is None:
            return
        device = self.device
        def close_window():
            if self.opened and not self.paired and self.client not in self.clients():
                current = self.qr()
                if current and (self.uri is None or self.uri == current):
                    self.tap('取消')

        def revoke_pairing():
            clients = self.clients()
            if self.client in clients:
                if clients[self.client] != self.label or list(clients.values()).count(self.label) != 1:
                    raise RunError('The reference pairing could not be uniquely identified during cleanup.')
                self.enter()
                self.tap(self.label, scroll=True)
                self.tap(None, confirm=True)
            end = time.monotonic() + 10
            while self.client in self.clients() and time.monotonic() < end:
                time.sleep(.2)
            if self.clients() != self.before:
                raise RunError('The reference pairing roster differs from the original roster.')

        def restore_switch():
            if self.initial_enabled is not None:
                self.enter()
                if self.enabled() != self.initial_enabled:
                    self.tap('启用伙伴连接')
                    if self.enabled() != self.initial_enabled:
                        raise RunError('The original Link switch state did not return.')
        try:
            with ExitStack() as steps:
                steps.enter_context(on_exit('reference-attention', lambda: device.debug('hold_attention')))
                steps.enter_context(on_exit('reference-page', lambda: device.debug('page', value=self.page)))
                steps.enter_context(on_exit('reference-tree', lambda: device.shell('rm', '-f', self.tree)))
                steps.enter_context(on_exit('reference-switch', restore_switch))
                steps.enter_context(on_exit('reference-roster', revoke_pairing))
                steps.enter_context(on_exit('reference-window', close_window))
        finally:
            self.uri = None


class AppInstance:
    def __init__(self, executable):
        self.executable = executable
        self.before = check_idle(executable)
        self.marker = '--thinkos-management-run=' + uuid.uuid4().hex
        self.pid = None

    def owns(self, pid):
        if pid in self.before or process_path(pid) != str(self.executable):
            return False
        args = subprocess.run(['/bin/ps', '-ww', '-p', str(pid), '-o', 'command='],
                              capture_output=True, timeout=5)
        return args.returncode == 0 and self.marker.encode() in args.stdout.split()

    def record(self, pid):
        if not self.owns(pid) or self.pid not in (None, pid):
            raise RunError('The App PID does not match the executable and LaunchServices run argument.')
        if self.pid is None:
            self.pid = pid
            print(f'P4 LaunchServices App PID {pid}', flush=True)

    def close(self):
        if self.pid is None:
            for pid in app_pids(self.executable) - self.before:
                if self.owns(pid):
                    self.record(pid)
        pid = self.pid
        if pid is None:
            return
        for sig in (None, signal.SIGTERM, signal.SIGKILL):
            if not self.owns(pid):
                break
            if sig:
                try:
                    os.kill(pid, sig)
                except ProcessLookupError:
                    break
            end = time.monotonic() + (3 if sig else 1)
            while time.monotonic() < end and process_path(pid) == str(self.executable):
                time.sleep(.1)
        if self.owns(pid):
            raise RunError(f'The run-owned App PID {pid} is still active.')
        print(f'P4 App PID {pid} exited', flush=True)


def app_events(launcher, stream):
    tail = b''
    while True:
        if not select.select([stream], [], [], .25)[0]:
            if launcher.poll() is not None:
                return
            continue
        *lines, tail = (tail + os.read(stream.fileno(), 8192)).split(b'\n')
        if len(tail) > 256:
            tail = b'-'
        for line in lines:
            if line.startswith(b'P4 ') and len(line) <= 128:
                yield line[3:].strip().decode('ascii', errors='replace')


def coordinate(launcher, output, replies, instance, sim, servers, reference, sources=None):
    if sources is None:
        sources = source_names(flutter_binary(None))
    requested = set()
    cleaned = set()
    paired = identified = original = synthetic = False
    stage = 'startup'
    failure = None
    try:
        for event in app_events(launcher, output):
            if re.fullmatch(r'pid [1-9][0-9]{0,8}', event):
                if instance is not None:
                    instance.record(int(event.split()[1]))
                identified = True
                continue
            if not identified:
                raise RunError('The integration entry point did not identify its App PID.')
            if event == 'waiting-local-network':
                print('Waiting for access to HUA0BWUT. If macOS asks, approve local network on this Mac (10-minute limit).', flush=True)
            elif event == 'renew-physical' and reference and 'physical' in requested and not paired:
                send_line(replies, json.dumps(dict(qr=reference.open_window())).encode())
            elif event in ('physical', 'sim0', 'sim1') and event not in requested:
                requested.add(event)
                stage = event
                if event == 'physical' and reference:
                    uri = reference.open()
                    reply = dict(qr=uri, client=reference.client, label=reference.label)
                else:
                    reply = simulator_window(sim, servers, 2 if event == 'physical' else int(event[-1]))
                    if event == 'physical':
                        reply.update(client=str(uuid.uuid4()), label='P4 loopback')
                send_line(replies, json.dumps(reply).encode())
                if event == 'sim1':
                    replies.close()
            elif event == 'physical-paired':
                if reference:
                    reference.verify_pair()
                paired = True
                signal.alarm(420)
                send_line(replies, b'{}')
            elif event in STAGES:
                stage = event
                print(f'P4 {stage}', flush=True)
            elif re.fullmatch(r'sim[01] (available|up_to_date)', event):
                print(f'P4 {event}', flush=True)
            elif re.fullmatch(r'backup-bytes [0-9]{1,7}', event):
                print(f'P4 {event}', flush=True)
            elif counts := re.fullmatch(r'original scopes (\d{1,4})/(\d{1,4}) keys (\d{1,4})/(\d{1,4}) layout ([01])/([01])', event):
                original = stage == 'original-restore'
                if reference is None:
                    original = original and tuple(map(int, counts.groups())) == (1, 1, 1, 2, 1, 0)
                print(f'P4 {event}', flush=True)
                if not original:
                    failure = failure or 'original-restore counts'
            elif event == 'synthetic-missing 1' and stage == 'consent':
                synthetic = True
                print(f'P4 {event}', flush=True)
            elif event.startswith('fault ') and (fault := FAULT.fullmatch(event[6:])):
                origin, kind, location, caller = fault.groups()
                if location.split(':')[0] not in sources:
                    location = 'unavailable:0'
                when = 'end-of-test' if origin == 'reported' and failure else stage
                detail = f'{when} ({origin} {kind} at {location}'
                if caller != '0' and location != f'management_devices_test.dart:{caller}':
                    detail += f', management_devices_test.dart:{caller}'
                detail += ')'
                failure = failure or detail
                print(f'P4 fault {detail}', flush=True)
            elif failure and (frame := re.fullmatch(r'frame ([1-5]) ([a-z][a-z0-9_]{0,63}\.dart):([1-9]\d{0,5})', event)):
                if frame[2] in sources:
                    print(f'P4 frame {frame[1]} {frame[2]}:{frame[3]}', flush=True)
            elif teardown := re.fullmatch(r'teardown ([a-z01-]+) (start|ok|skip|fail)', event):
                step, outcome = teardown.groups()
                if step in TEARDOWN:
                    if step == 'input' and outcome == 'start':
                        replies.close()
                    if outcome == 'ok':
                        cleaned.add(step)
                    if outcome == 'fail':
                        failure = failure or f'cleanup ({step})'
                    print(f'P4 {event}', flush=True)
            elif (event == 'PASS' and not failure and paired and len(requested) == 3 and
                  original and synthetic and cleaned == TEARDOWN and stage == 'cleanup'):
                return
            elif event == 'FAIL' or event == 'PASS':
                raise RunError(f'The Flutter integration failed during {failure or stage}.')
    except TimeoutError:
        limit = 7 if paired else 10
        raise RunError(f'The {limit}-minute deadline expired during {failure or stage}.') from None
    raise RunError(f'The App exited during {failure or stage} without a passing result.')


def exercise(product_paths, directory, sim, servers, reference, flutter=None):
    flutter = flutter_binary(flutter)
    sources = source_names(flutter)
    to_app, from_app = (Path(directory) / name for name in ('to-app', 'from-app'))
    for path in (to_app, from_app):
        os.mkfifo(path, 0o600)
    env = dict(os.environ, THINKOS_LINK_DIAGNOSTICS='0')
    if product_paths:
        bundle, executable = product_paths
        instance = AppInstance(executable)
        command = ['/usr/bin/open', '-n', '-W', '--env', 'LINK_MANAGEMENT_RUN=1',
                   '--env', 'THINKOS_LINK_DIAGNOSTICS=0', '--stdin', to_app, '--stdout', from_app,
                   '--stderr', '/dev/null', bundle, '--args', instance.marker]
    else:
        instance = None
        env.update(LINK_MANAGEMENT_LOOPBACK='1', LINK_MANAGEMENT_PIPES=directory)
        command = [flutter, 'test', '--no-pub', '--reporter', 'expanded',
                   '--dart-define=INTEGRATION_TEST_SHOULD_REPORT_RESULTS_TO_NATIVE=false',
                   'test/management_loopback_test.dart']
    with to_app.open('r+b', buffering=0) as replies, from_app.open('r+b', buffering=0) as output:
        with child(command, cwd=APP, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as launcher:
            if instance:
                with on_exit('app-exit', instance.close), deadline(600):
                    coordinate(launcher, output, replies, instance, sim, servers, reference, sources)
            else:
                with deadline(600):
                    coordinate(launcher, output, replies, instance, sim, servers, reference, sources)
                if launcher.wait(timeout=20) != 0:
                    raise RunError('The headless Flutter test runner failed.')


def run(flutter, loopback=False):
    os.umask(0o077)
    flutter = flutter_binary(flutter)
    reference = product_paths = None
    count = 3 if loopback else 2
    if not loopback:
        os.environ['ADB_MDNS'] = '0'
        product_paths = build(flutter)
        reference = Reference()
    with tempfile.TemporaryDirectory(prefix='thinkos-p4-') as directory, child(
        [sys.executable, '-u', '-m', 'simulator', 'link', '--instances', str(count), '--bind', '127.0.0.1'],
        cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        env=dict(os.environ, TMPDIR=directory),
    ) as sim:
        def stop_simulators():
            if sim.poll() is None:
                send_line(sim.stdin, b'quit')
            if sim.wait(timeout=6) != 0:
                raise RunError('The simulator servers exited with an error.')

        with on_exit('simulators', stop_simulators):
            with deadline(30):
                servers = sim_reply(sim)['devices']
            if (len(servers) != count or [row['index'] for row in servers] != list(range(count)) or
                    len({row['deviceId'] for row in servers}) != count or len({row['port'] for row in servers}) != count):
                raise RunError('Expected distinct loopback simulator servers.')
            if reference is None:
                exercise(None, directory, sim, servers, None, flutter)
                return

            def restore_reference():
                with deadline(90):
                    reference.cleanup()

            with on_exit('reference', restore_reference):
                exercise(product_paths, directory, sim, servers, reference, flutter)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--run', action='store_true', help='build and run against HUA0BWUT on this Mac')
    mode.add_argument('--loopback', action='store_true', help='run headless with three loopback simulators')
    parser.add_argument('--flutter', help='path to the Flutter executable')
    args = parser.parse_args()
    if not args.run and not args.loopback:
        print('SKIP management integration (opt in with --run or --loopback)')
        return 0

    def interrupted(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, interrupted)
    try:
        run(args.flutter, args.loopback)
    except RunError as error:
        print(f'FAIL {error}', file=sys.stderr)
    except KeyboardInterrupt:
        print('Interrupted, cleanup attempted.', file=sys.stderr)
    except Exception as error:
        print(f'FAIL management coordinator ({type(error).__name__})', file=sys.stderr)
    else:
        print('PASS three-device Flutter management and pairing cleanup')
        return 0
    return 1


if __name__ == '__main__':
    sys.exit(main())
