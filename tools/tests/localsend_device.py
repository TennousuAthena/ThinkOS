"""Exercise LocalSend receiving on the reference device with a sender written from the protocol text (docs/51-localsend.md).

The screen is part of the test: the question is answered by tapping the real buttons of the dialog.

It runs against an independent copy built as `moe.kiwi.thinkos.lstest` (the regFixture variant of REGISTRY-FIXTURE.md with
`-PfixtureIdSuffix=.lstest`, so it never meets the REG-2b fixture): same source, its own UID and data, not
HOME and not Device Owner, so the installed ThinkOS is never touched. The script grants it the storage permissions, completes its
first-run state through its debug receiver, starts it, and at the end sends HOME (back to the installed ThinkOS) and uninstalls
only the fixture. Every file it sends is named `lstest-*` and is removed at the end. Nobody else may be using the device.

    python3 -I tools/tests/localsend_device.py [--serial HUA0BWUT] [--address 192.168.2.168] [--discovery] [--keep]
"""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import uuid
import xml.etree.ElementTree as ET
import zlib

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools'))
sys.path.insert(0, str(ROOT / 'tools/tests'))
from device_hierarchy import dump_hierarchy, node_bounds, visible_nodes
from media_device import Device

PREFIX = '/api/localsend/v2/'
FIXTURE = 'moe.kiwi.thinkos.lstest'  # built with -PfixtureIdSuffix=.lstest; the REG-2b fixture is someone else's evidence
ORIGINAL = 'moe.kiwi.thinkos'
PICTURES = ''  # set in main() from the package under test
MUSIC = '/sdcard/Music'
# What a fresh fixture needs so that it opens on a ThinkOS page and does nothing else on its own (as registry_fixture_device.py).
INITIAL = {'onboarding.done': '1', 'onboarding.initialized': 'true', 'plugins.auto_update': 'off', 'update.auto_install': 'false',
           'cast.enabled': 'false', 'cast.miracast': 'false', 'cast.airplay': 'false', 'cast.airplay_mirror': 'false'}
DOWNLOAD = '/sdcard/Download'
PERMISSIONS = ('android.permission.READ_EXTERNAL_STORAGE', 'android.permission.WRITE_EXTERNAL_STORAGE', 'android.permission.ACCESS_COARSE_LOCATION')
ACCEPT = {'Accept', '接收'}
DECLINE = {'Decline', '拒绝'}
CANCEL = {'Cancel', '取消'}


def png(seed=0, size=64):
    rows = b''.join(b'\x00' + bytes(((x * 4 + y + seed) & 255) for x in range(size) for _ in range(3)) for y in range(size))

    def chunk(kind, data):
        body = kind + data
        return struct.pack('>I', len(data)) + body + struct.pack('>I', zlib.crc32(body) & 0xffffffff)
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(rows)) + chunk(b'IEND', b'')


def flac(size):
    return b'fLaC' + os.urandom(size - 4)


def digest(data):
    return hashlib.sha256(data).hexdigest()


class Sender:
    """What a LocalSend app does, written from the protocol text: HTTPS to the device, no certificate check, one request per connection."""

    def __init__(self, address, port):
        self.address, self.port = address, port
        self.context = ssl.create_default_context()
        self.context.check_hostname = False
        self.context.verify_mode = ssl.CERT_NONE
        self.info = {'alias': 'Test Sender', 'version': '2.0', 'deviceModel': 'Mac', 'deviceType': 'desktop',
                     'fingerprint': uuid.uuid4().hex + uuid.uuid4().hex, 'port': 53317, 'protocol': 'https', 'download': False}

    def call(self, method, target, body=None, length='auto', timeout=40, headers=None):
        connection = http.client.HTTPSConnection(self.address, self.port, context=self.context, timeout=timeout)
        try:
            connection.putrequest(method, target)
            connection.putheader('Connection', 'close')
            for name, value in (headers or {}).items():
                connection.putheader(name, value)
            if length == 'auto':
                length = len(body) if body is not None else (0 if method == 'POST' else None)
            if length is not None:
                connection.putheader('Content-Length', str(length))
            connection.endheaders()
            if body:
                connection.send(body)
            response = connection.getresponse()
            return response.status, response.read()
        finally:
            connection.close()

    def fingerprint(self):
        with socket.create_connection((self.address, self.port), timeout=10) as raw, self.context.wrap_socket(raw) as tls:
            return hashlib.sha256(tls.getpeercert(binary_form=True)).hexdigest()

    def prepare(self, offers, timeout=60):
        files = {entry['id']: entry for entry in offers}
        return self.call('POST', PREFIX + 'prepare-upload', json.dumps({'info': self.info, 'files': files}).encode(), timeout=timeout)

    def upload(self, session, offer_id, token, data, **kw):
        query = 'sessionId=%s&fileId=%s&token=%s' % (session, offer_id, token)
        return self.call('POST', PREFIX + 'upload?' + query, data, **kw)

    def upload_staged(self, session, offer_id, token, data, first, gate, result):
        """Send [first] bytes, wait for [gate], then send the rest. The pause is what makes "cancel during the transfer" deterministic
        (a 30 MB file on this Wi-Fi is over in about two seconds, faster than a tap on the screen can follow)."""
        query = 'sessionId=%s&fileId=%s&token=%s' % (session, offer_id, token)
        connection = http.client.HTTPSConnection(self.address, self.port, context=self.context, timeout=120)
        try:
            connection.putrequest('POST', PREFIX + 'upload?' + query)
            connection.putheader('Connection', 'close')
            connection.putheader('Content-Length', str(len(data)))
            connection.endheaders()
            connection.send(data[:first])
            result['first'] = True
            gate.wait(60)
            try:
                for start in range(first, len(data), 65536):
                    connection.send(data[start:start + 65536])
                result['status'] = connection.getresponse().status
            except OSError as error:  # the device hung up on us: that is the expected end of a cancelled transfer
                result['hangup'] = type(error).__name__
        except OSError as error:
            result['error'] = repr(error)
        finally:
            connection.close()
            result['done'] = True


def offer(name, data, sha=True, size=None):
    return {'id': uuid.uuid4().hex[:12], 'fileName': name, 'size': len(data) if size is None else size,
            'fileType': 'application/octet-stream', 'sha256': digest(data) if sha is True else sha}


class FixtureDevice(Device):
    """The shared Device helper, with debug broadcasts aimed at the package under test (its receiver class lives in the app namespace)."""

    def __init__(self, serial, package):
        super().__init__(serial)
        self.package = package

    def debug(self, command, **extras):
        arguments = ['am', 'broadcast', '-n', self.package + '/moe.kiwi.thinkos.DebugReceiver', '--es', 'command', command]
        for key, value in extras.items():
            arguments += ['--es', key, str(value)]
        return self.shell(*arguments)


def main():
    global PICTURES
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--serial', default=os.environ.get('ANDROID_SERIAL', 'HUA0BWUT'))
    parser.add_argument('--address', help='The device address on the Wi-Fi (default: read from wlan0)')
    parser.add_argument('--port', type=int, default=53317)
    parser.add_argument('--big-mb', type=int, default=20, help='Size of the streamed upload')
    parser.add_argument('--package', default=FIXTURE, help='The independent test package (never the installed ThinkOS)')
    parser.add_argument('--label', default='LocalSend 测试', help='The name of the test app in the Android apps grid (-PfixtureLabel)')
    parser.add_argument('--shots', type=Path, help='Save screenshots of the question and of the progress view into this directory')
    parser.add_argument('--installed', action='store_true', help='Test the installed ThinkOS itself (a build that contains LocalSend, owner-approved test device): no fixture steps, no settings but localsend.enabled, no uninstall')
    parser.add_argument('--leave-on', action='store_true', help='Leave localsend.enabled on when the run ends (for a manual test)')
    parser.add_argument('--keep', action='store_true', help='Leave the fixture installed afterwards')
    parser.add_argument('--discovery', action='store_true', help='Also check multicast discovery: tcpdump on the device (root) watches what it sends while this computer announces itself')
    args = parser.parse_args()
    os.environ['ADB_MDNS'] = '0'
    if args.package in (ORIGINAL + '.regfixture', ORIGINAL + '.regfixture.test', ORIGINAL + '.test'):
        raise SystemExit('Never the REG-2b fixture: %s' % args.package)
    if args.package == ORIGINAL and not args.installed:
        raise SystemExit('The installed ThinkOS is only tested with --installed')
    installed_mode = args.package == ORIGINAL
    device = FixtureDevice(args.serial, args.package)
    PICTURES = '/sdcard/Android/data/%s/files/Pictures' % args.package
    results = []

    def check(name, ok, detail=''):
        results.append((name, bool(ok)))
        print(('PASS ' if ok else 'FAIL ') + name + ((' :: ' + str(detail)) if detail and not ok else ''), flush=True)

    installed = device.shell('pm', 'path', args.package, check=False).strip()
    if not installed.startswith('package:'):
        raise SystemExit('Install the fixture first: %s is not on the device' % args.package)
    resumed = device.shell('dumpsys', 'activity', 'activities', check=False)
    if 'mResumedActivity' not in resumed or ORIGINAL + '/' not in resumed.split('mResumedActivity', 1)[1].split('\n', 1)[0]:
        raise SystemExit('The installed ThinkOS must be in front (someone else may be using the device); found: ' +
                         resumed.split('mResumedActivity', 1)[-1].split('\n', 1)[0].strip())
    address = args.address or re.search(r'inet (\d+\.\d+\.\d+\.\d+)', device.shell('ip', '-4', 'addr', 'show', 'wlan0')).group(1)
    sender = Sender(address, args.port)
    was_on = False  # a fresh fixture starts with LocalSend off
    path = '/data/local/tmp/thinkos-localsend-' + uuid.uuid4().hex + '.xml'
    sent = []

    def tree():
        dump_hierarchy(args.serial, path, compressed=True)
        return ET.fromstring(device.shell('cat', path))

    def screen_text():
        return {n.get('text') or n.get('content-desc') for n in visible_nodes(tree())} - {None, ''}

    def find(labels, seconds=20):
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            for node in visible_nodes(tree()):
                if (node.get('text') or '') in labels or (node.get('content-desc') or '') in labels:
                    return node
        raise RuntimeError('Expected control did not appear: ' + '/'.join(sorted(labels)))

    def tap(labels):
        left, top, right, bottom = node_bounds(find(labels))
        device.tap((left + right) // 2, (top + bottom) // 2)

    def shot(name):
        if args.shots:
            args.shots.mkdir(parents=True, exist_ok=True)
            (args.shots / (name + '.png')).write_bytes(device.adb('exec-out', 'screencap', '-p'))

    def asked(offers, answer, seconds=60, shot_name=None):
        """Send a prepare-upload, let the question appear on the screen, answer it with a real tap; returns (status, body, texts on screen)."""
        result = {}
        thread = threading.Thread(target=lambda: result.update(zip(('status', 'body'), sender.prepare(offers, seconds))), daemon=True)
        thread.start()
        find(ACCEPT | DECLINE)
        texts = screen_text()
        if shot_name:
            shot(shot_name)
        tap(ACCEPT if answer else DECLINE)
        thread.join(seconds)
        return result.get('status'), result.get('body'), texts

    def device_hash(location):
        out = device.shell('sha256sum', location, check=False).strip()
        return out.split()[0] if out and not out.startswith('sha256sum') and 'No such' not in out else None

    def front():
        out = device.shell('dumpsys', 'activity', 'activities', check=False)
        return args.package + '/' in out.split('mResumedActivity', 1)[-1].split('\n', 1)[0]

    def prepare_fixture():
        if installed_mode:
            # The installed app is already in front and manages its own permissions (Device Owner); its settings are not touched.
            if not front():
                raise SystemExit('The installed ThinkOS is not in front')
            return
        for permission in PERMISSIONS:
            device.shell('pm', 'grant', args.package, permission)
        # The device is locked to ThinkOS (lock task mode): `am start` of another package is refused. Open it the way a person
        # does, from the Android apps grid (start this script with that grid on the screen).
        tap({args.label})
        until = time.monotonic() + 40
        while time.monotonic() < until and not front():
            time.sleep(1)
        if not front():
            raise SystemExit('The fixture did not come to the front')
        time.sleep(4)  # the runtime finishes starting before its settings are written
        for key, value in INITIAL.items():
            device.debug('setting', scope='system', key=key, value=value)
        time.sleep(2)

    capture = {}

    def start_capture():
        # What the device itself puts on the Wi-Fi (root tcpdump; read-only). Runs for 30 s from now.
        command = "su -c 'timeout 30 tcpdump -i wlan0 -n -l -A -s 0 port 53317'"
        capture['process'] = subprocess.Popen(['adb', '-s', args.serial, 'shell', command], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors='replace')

    def discovery_check(about):
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        probe.connect((address, 9))
        mine = probe.getsockname()[0]
        probe.close()
        # Send only: no socket is bound here, so the firewall of this computer has nothing to ask about.
        out_socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        out_socket.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(mine))
        out_socket.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, struct.pack('b', 1))
        packet = json.dumps(dict(sender.info, announce=True)).encode()
        for _ in range(3):
            out_socket.sendto(packet, ('224.0.0.167', 53317))
            time.sleep(1)
        out_socket.close()
        try:
            text, _ = capture['process'].communicate(timeout=45)
        except subprocess.TimeoutExpired:
            capture['process'].kill()
            text = ''
        announcements, replies, registers = [], [], []
        for block in re.split(r'(?m)^(?=\d\d:\d\d:\d\d\.\d+ )', text):
            head = re.search(r'IP (\S+)\.(\d+) > (\S+)\.(\d+): (.*)', block)
            if not head:
                continue
            src, _, dst, dport, rest = head.groups()
            if src != address:
                continue
            body = re.search(r'\{[^{}]*\}', block)
            data = None
            if body:
                try:
                    data = json.loads(body.group(0))
                except ValueError:
                    data = None
            if dst == '224.0.0.167' and data and data.get('fingerprint') == about.get('fingerprint'):
                (announcements if data.get('announce') is True else replies).append(data)
            if dst == mine and dport == '53317' and 'Flags [S]' in rest:
                registers.append(rest[:40])
        first = announcements[0] if announcements else {}
        check('the device announces itself on the multicast group when it starts', bool(announcements) and first.get('port') == 53317 and first.get('protocol') == 'https' and first.get('version') == '2.0' and first.get('download') is False, first)
        check('it tries to register at the announcer first', bool(registers), registers)
        check('and answers by multicast when that fails', bool(replies) and replies[0].get('announce') is False, replies[:1])

    def wait_closed(seconds=40):
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            try:
                socket.create_connection((address, args.port), timeout=2).close()
                time.sleep(1)
            except OSError:
                return True
        return False

    def start_server():
        prepare_fixture()
        if args.discovery:
            # The announcements at start are what is being watched, so the server must start cold (it may have been left on).
            device.debug('setting', scope='system', key='localsend.enabled', value='false')
            if not wait_closed():
                raise SystemExit('LocalSend did not switch off')
            start_capture()
        if not installed_mode:
            device.debug('hold_attention', value='AWAKE')
        device.debug('setting', scope='system', key='localsend.enabled', value='true')
        until = time.monotonic() + 60
        while time.monotonic() < until:
            try:
                if sender.call('GET', PREFIX + 'info', timeout=5)[0] == 200:
                    return
            except OSError:
                time.sleep(1)
        raise SystemExit('The LocalSend server did not come up on %s:%d' % (address, args.port))

    try:
        start_server()

        # -- identity ------------------------------------------------------------------------------------------------
        status, body = sender.call('GET', PREFIX + 'info')
        about = json.loads(body)
        check('info answers with the protocol fields', status == 200 and about.get('version') == '2.0' and about.get('alias') and about.get('deviceModel') and about.get('download') is False, about)
        check('the announced fingerprint is the SHA-256 of the certificate', about.get('fingerprint') == sender.fingerprint(), (about.get('fingerprint'), sender.fingerprint()))

        if args.discovery:
            discovery_check(about)

        # -- routes and malformed input ------------------------------------------------------------------------------
        check('register returns the device info', sender.call('POST', PREFIX + 'register', json.dumps(sender.info).encode())[0] == 200)
        check('register refuses a body that is not a peer', sender.call('POST', PREFIX + 'register', b'{}')[0] == 400)
        check('GET on a POST route is 405', sender.call('GET', PREFIX + 'register')[0] == 405)
        check('POST on info is 405', sender.call('POST', PREFIX + 'info', b'')[0] == 405)
        check('an unknown route is 404', sender.call('GET', PREFIX + 'nope')[0] == 404)
        check('the v1 paths do not exist', sender.call('GET', '/api/localsend/v1/info')[0] == 404)
        check('the download API is not offered', sender.call('POST', PREFIX + 'prepare-download', b'')[0] == 404)
        check('prepare-upload with garbage is 400', sender.call('POST', PREFIX + 'prepare-upload', b'garbage')[0] == 400)
        check('prepare-upload without files is 400', sender.call('POST', PREFIX + 'prepare-upload', json.dumps({'info': sender.info, 'files': {}}).encode())[0] == 400)

        # -- nothing the device can take (an empty file): turned away at once, and the screen says why -----------------
        started = time.monotonic()
        status, _ = sender.prepare([offer('lstest-empty.txt', b'')])
        check('a request with nothing to take is turned away at once', status == 403 and time.monotonic() - started < 5, status)
        seen = set()
        for _ in range(2):
            seen |= screen_text()
        check('and the screen says why', any(re.search(r'文件为空或超过 4 GB|Empty or larger than 4 GB', t) for t in seen), sorted(seen))
        check('and the sender is not held back for it', sender.prepare([offer('lstest-empty.txt', b'')])[0] == 403)
        log = device.shell('sh', '-c', 'logcat -d -s ThinkOS:V | grep "LocalSend refused: nothing" | tail -n 1', check=False)
        check('and the reason is in the log', 'refused: nothing' in log, log)
        time.sleep(5)

        # -- files the libraries have no place for are taken too: documents, programs, photos in HEIC ------------------
        any_status, any_body, _ = asked([offer('lstest-report.pdf', b'%PDF-1.4 ' + bytes(200)), offer('lstest-IMG_1.HEIC', bytes(range(256)) * 4)], answer=False, shot_name='4-plain-files')
        check('plain files are put to the question like any other (and the person can still say no)', any_status == 403, any_status)
        time.sleep(11)

        # -- the answer is no ------------------------------------------------------------------------------------------
        status, _, texts = asked([offer('lstest-no.png', png())], answer=False, shot_name='1-question')
        check('the question shows who asks', 'Test Sender' in texts, sorted(texts))
        check('the question lists the file by name', 'lstest-no.png' in texts, sorted(texts))
        check('and its size in KB or MB, never spelled out in the language', any(re.fullmatch(r'\d+(\.\d+)? (B|KB|MB|GB)', t) for t in texts)
              and not any('字节' in t or 'byte' in t.lower() for t in texts), sorted(texts))
        check('Decline answers 403', status == 403, status)
        check('the same address is not asked again at once', sender.prepare([offer('lstest-no.png', png())])[0] == 429)
        time.sleep(11)

        # -- many files: the first five by name, the rest counted, what the library cannot play counted apart -----------
        many = [offer('lstest-m%d-%s.png' % (i, 'x' * (60 if i == 1 else 4)), png(i)) for i in range(1, 8)] + [offer('lstest-m-empty.txt', b'')]
        status, _, texts = asked(many, answer=False, shot_name='3-many')
        check('seven files: the first five are listed', all(any(('lstest-m%d-' % i) in t for t in texts) for i in range(1, 6)), sorted(texts))
        check('the other two are counted, not listed', any(re.search(r'另有 2 个|^2 more$', t) for t in texts) and not any('lstest-m6-' in t for t in texts), sorted(texts))
        check('the empty file is counted as not supported', any(re.search(r'1 个文件不支持|Unsupported: 1', t) for t in texts), sorted(texts))
        check('and the number of files counts the ones that can be taken', any(re.fullmatch(r'7 个文件|Files: 7', t) for t in texts), sorted(texts))
        time.sleep(11)

        # -- the answer is yes -----------------------------------------------------------------------------------------
        a_data, c_data, d_data = png(1), png(3), png(4)
        b_data, f_data = flac(40_000), flac(args.big_mb << 20)
        e_data, k_data = b'MZ' + os.urandom(4000), os.urandom(3000)
        offers = {'a': offer('lstest-a.png', a_data), 'b': offer('lstest-b.flac', b_data), 'c': offer('../../lstest-c.png', c_data),
                  'd': offer('lstest-d.png', d_data, sha='0' * 64), 'e': offer('lstest-e.exe', e_data), 'f': offer('lstest-f.flac', f_data),
                  'k': offer('lstest-k.HEIC', k_data)}
        status, body, _ = asked(list(offers.values()), answer=True)
        check('Accept answers 200 with a session', status == 200, (status, body))
        session = json.loads(body)
        tokens = session['files']
        ids = {key: value['id'] for key, value in offers.items()}
        check('every file gets a token, whatever it is', set(tokens) == {ids[k] for k in 'abcdefk'}, tokens)
        sent.extend(['%s/lstest-a.png' % PICTURES, '%s/lstest-c.png' % PICTURES, '%s/lstest-b.flac' % MUSIC, '%s/lstest-f.flac' % MUSIC, '%s/lstest-d.png' % PICTURES, DOWNLOAD + '/lstest-e.exe', DOWNLOAD + '/lstest-k.HEIC'])
        check('a second sender is told the device is busy', sender.prepare([offer('lstest-x.png', png(9))])[0] == 409)
        check('a wrong token is 403', sender.upload(session['sessionId'], ids['a'], 'wrong', a_data)[0] == 403)
        check('a wrong session is 409', sender.upload('0' * 32, ids['a'], tokens[ids['a']], a_data)[0] == 409)
        check('an unknown file is 403', sender.upload(session['sessionId'], 'nope', 'x', a_data)[0] == 403)
        check('a body without a length is 411', sender.call('POST', PREFIX + 'upload?sessionId=%s&fileId=%s&token=%s' % (session['sessionId'], ids['a'], tokens[ids['a']]), None, length=None)[0] == 411)
        check('a missing parameter is 400', sender.call('POST', PREFIX + 'upload?sessionId=' + session['sessionId'], a_data)[0] == 400)

        status, _ = sender.upload(session['sessionId'], ids['a'], tokens[ids['a']], a_data)
        check('a file is received', status == 200, status)
        check('it arrived whole in Pictures', device_hash(PICTURES + '/lstest-a.png') == digest(a_data))
        check('the same file cannot be sent twice', sender.upload(session['sessionId'], ids['a'], tokens[ids['a']], a_data)[0] == 409)

        status, _ = sender.upload(session['sessionId'], ids['c'], tokens[ids['c']], c_data)
        check('a name with a path is received', status == 200, status)
        check('it landed by its own name inside Pictures', device_hash(PICTURES + '/lstest-c.png') == digest(c_data))
        found = device.shell('find', '/sdcard/', '-name', 'lstest-c*', check=False).split()
        check('and nothing was written outside', found == [PICTURES + '/lstest-c.png'], found)

        status, _ = sender.upload(session['sessionId'], ids['b'], tokens[ids['b']], b_data + b'x', length=len(b_data) + 1)
        check('a length that is not the announced size is 400', status == 400, status)
        status, _ = sender.upload(session['sessionId'], ids['d'], tokens[ids['d']], d_data)
        check('a wrong SHA-256 is 422', status == 422, status)
        check('and the file is not kept', device_hash(PICTURES + '/lstest-d.png') is None)

        started = time.monotonic()
        status, _ = sender.upload(session['sessionId'], ids['f'], tokens[ids['f']], f_data, timeout=300)
        seconds = time.monotonic() - started
        check('a large file streams in', status == 200, status)
        check('and arrived whole in Music', device_hash(MUSIC + '/lstest-f.flac') == digest(f_data))
        for key, name, data in (('e', 'lstest-e.exe', e_data), ('k', 'lstest-k.HEIC', k_data)):
            status, _ = sender.upload(session['sessionId'], ids[key], tokens[ids[key]], data)
            check('a plain file is received: ' + name, status == 200, status)
            check('and it is in the Download folder as it was sent', device_hash(DOWNLOAD + '/' + name) == digest(data))
        check('and not in the picture library', device.shell('ls', PICTURES + '/lstest-k.HEIC', check=False).strip() == '')
        print('INFO %d MB in %.1f s (%.1f MB/s), a functional check and not a measurement' % (args.big_mb, seconds, args.big_mb / seconds), flush=True)
        check('no part files are left behind', device.shell('sh', '-c', 'ls -a %s %s %s | grep thinkos-ls || true' % (PICTURES, MUSIC, DOWNLOAD), check=False).strip() == '')
        check('the finished session accepts nothing more', sender.upload(session['sessionId'], ids['a'], tokens[ids['a']], a_data)[0] in (403, 409))

        # -- the sender cancels ------------------------------------------------------------------------------------------
        g_data = png(7)
        g = offer('lstest-g.png', g_data)
        status, body, _ = asked([g], answer=True)
        second = json.loads(body)
        check('another transfer can start after the first', status == 200, status)
        sent.append('%s/lstest-g.png' % PICTURES)
        check('cancel is 200', sender.call('POST', PREFIX + 'cancel?sessionId=' + second['sessionId'], b'')[0] == 200)
        check('a cancelled session takes no file', sender.upload(second['sessionId'], g['id'], second['files'][g['id']], g_data)[0] == 403)

        # -- the person cancels while a large file is on its way -----------------------------------------------------
        h_data = flac(30 << 20)
        h = offer('lstest-h.flac', h_data)
        status, body, _ = asked([h], answer=True)
        third = json.loads(body)
        sent.append('%s/lstest-h.flac' % MUSIC)
        outcome, gate = {}, threading.Event()
        thread = threading.Thread(target=sender.upload_staged, args=(third['sessionId'], h['id'], third['files'][h['id']], h_data, 2 << 20, gate, outcome), daemon=True)
        thread.start()
        until = time.monotonic() + 20
        while not outcome.get('first') and time.monotonic() < until:
            time.sleep(.1)
        check('the transfer is under way (the first 2 MB are sent)', outcome.get('first'), outcome)
        on_screen = screen_text()
        shot('2-progress')
        check('the question has become a progress view with Cancel', bool(CANCEL & on_screen), sorted(on_screen))
        check('with a percentage and the sizes in KB or MB', any(re.fullmatch(r'\d+%', t) for t in on_screen) and any(re.search(r'\d(\.\d)? / \d+(\.\d)? (KB|MB|GB)$', t) for t in on_screen), sorted(on_screen))
        try:
            tap(CANCEL)
            cancelled = True
        except RuntimeError as error:
            cancelled = False
            print('INFO', error)
        gate.set()
        thread.join(120)
        check('Cancel on the screen was tapped', cancelled)
        check('the device refuses the rest of the file after Cancel', outcome.get('done') and outcome.get('status') != 200 and not outcome.get('error'), outcome)
        time.sleep(1)
        check('and no partial file is kept', device_hash(MUSIC + '/lstest-h.flac') is None)
        check('nor a part file', device.shell('sh', '-c', 'ls -a %s %s %s | grep thinkos-ls || true' % (PICTURES, MUSIC, DOWNLOAD), check=False).strip() == '')

    finally:
        if capture.get('process') and capture['process'].poll() is None:
            capture['process'].kill()
            device.shell('su', '-c', 'pkill tcpdump', check=False)
        device.debug('setting', scope='system', key='localsend.enabled', value='true' if args.leave_on else 'false')
        for target in sent:
            device.shell('rm', '-f', target, check=False)
        device.shell('rm', '-f', path, check=False)
        if not args.leave_on:
            until = time.monotonic() + 40
            closed = False
            while time.monotonic() < until and not closed:
                try:
                    socket.create_connection((address, args.port), timeout=2).close()
                    time.sleep(2)
                except OSError:
                    closed = True
            check('switching it off closes the port', closed)

    if not installed_mode:
        # Back to the installed ThinkOS, then remove only the fixture (its own data goes with it).
        device.shell('input', 'keyevent', 'KEYCODE_HOME', check=False)
        time.sleep(2)
        device.shell('am', 'force-stop', args.package, check=False)
        if not args.keep:
            print('uninstall fixture:', device.shell('pm', 'uninstall', args.package, check=False).strip())
    print('front after the run:', device.shell('dumpsys', 'activity', 'activities', check=False).split('mResumedActivity', 1)[-1].split('\n', 1)[0].strip())
    failed = [name for name, ok in results if not ok]
    print('%d checks, %d failed' % (len(results), len(failed)))
    for name in failed:
        print('  FAILED: ' + name)
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()
