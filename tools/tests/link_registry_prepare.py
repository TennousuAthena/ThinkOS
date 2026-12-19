"""Build a disposable P4 regFixture pair and exercise its signed origin on the host only."""
import argparse
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'tools/tests'
sys.path.insert(0, str(HERE))
from registry_fixture_origin import Material, Origin, decoded, prepare, write_new

PACKAGE = re.compile(r'moe\.kiwi\.thinkos\.p4reg[a-f0-9]{12}')
RUNNER = 'moe.kiwi.thinkos.LinkRegistryProbe'


def need(condition, message):
    if not condition:
        raise RuntimeError(message)


def isolated(directory):
    return (directory.is_dir() and directory.stat().st_uid == os.getuid() and
            directory.stat().st_mode & 0o077 == 0 and directory.resolve() == directory and
            directory.parent == Path(tempfile.gettempdir()).resolve() and directory.name.startswith('link-registry-p4-'))


def run(command, *, stage, **kwargs):
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kwargs)
    if result.returncode:
        messages = result.stdout.decode(errors='replace').splitlines()
        for line in messages:
            if re.search(r'^e: |^> Task [\w:]+ FAILED$|^CMake Error|^\* What went wrong:', line):
                print(re.sub(r'/(?:[^\s:]+/)*([^/\s:]+\.kt)', r'\1', line)[:220], file=sys.stderr)
        raise RuntimeError(stage + ' failed')
    return result.stdout


def source_files():
    names = run(['git', 'ls-files', '--cached', '--others', '--exclude-standard', '-z', '--', 'android', 'shared',
                 'plugins', 'tools', 'LICENSE*', 'THIRD_PARTY_NOTICES.md'], cwd=ROOT, stage='source inventory')
    return sorted({name for name in names.split(b'\0') if name and (ROOT / os.fsdecode(name)).is_file()})


def source_digest(names, root):
    digest = hashlib.sha256()
    for name in names:
        if name.startswith((b'android/app/src/main/', b'android/app/src/regFixture/', b'plugins/',
                            b'shared/schema/', b'shared/protocol/schema/')) or name == b'android/app/build.gradle.kts':
            digest.update(name + b'\0' + hashlib.sha256((root / os.fsdecode(name)).read_bytes()).digest())
    return digest.hexdigest()


def sdk_directory():
    settings = (ROOT / 'android/local.properties').read_text().splitlines()
    return Path(next(line[8:] for line in settings if line.startswith('sdk.dir=')))


def inspect_pair(app, test, package, material):
    sdk = sdk_directory() / 'build-tools/35.0.0'
    signers = []
    for path, expected in ((app, package), (test, package + '.test')):
        badging = run([sdk / 'aapt', 'dump', 'badging', path], stage='APK package check').decode()
        need(re.search(r"^package: name='([^']+)'", badging)[1] == expected, 'APK package differs')
        need("sdkVersion:'27'" in badging and "targetSdkVersion:'27'" in badging, 'Unexpected APK SDK')
        certs = run([sdk / 'apksigner', 'verify', '--print-certs', path], stage='APK signature check')
        signers.append(re.findall(rb'^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$', certs, re.M))
    need(len(signers[0]) == 1 and signers[0] == signers[1], 'Probe APK signers differ')
    manifest = run([sdk / 'aapt', 'dump', 'xmltree', app, 'AndroidManifest.xml'], stage='fixture manifest').decode()
    need('android.intent.category.HOME' not in manifest and 'android.intent.category.LAUNCHER' in manifest,
         'Fixture must remain an ordinary launcher application')
    test_manifest = run([sdk / 'aapt', 'dump', 'xmltree', test, 'AndroidManifest.xml'], stage='test manifest').decode()
    need(RUNNER in test_manifest and re.search(r'android:targetPackage[^\n]+"' + re.escape(package) + '"', test_manifest),
         'Instrumentation does not target the fresh fixture')
    with zipfile.ZipFile(app) as archive:
        names = archive.namelist()
        need({name.split('/')[1] for name in names if name.startswith('lib/')} == {'armeabi-v7a'}, 'Fixture ABI differs')
        need(names.count('assets/update/keys.json') == 1 and
             archive.read('assets/update/keys.json') == (material.directory / 'public/keys.json').read_bytes(),
             'APK does not pin this REG-2b public root set')
        need('assets/plugins/hub/main.lua' in names and b'link_registry_read' in archive.read('assets/plugins/hub/main.lua'),
             'Missing test-only Hub observer')
    return [hashlib.sha256(path.read_bytes()).hexdigest() for path in (app, test)]


def mirror_check(material):
    with Origin(material) as origin:
        def get(path):
            connection = http.client.HTTPConnection(material.bind, material.port, timeout=4)
            try:
                connection.request('GET', material.prefix + path)
                reply = connection.getresponse()
                need(reply.status == 200, 'LAN mirror did not serve the fixture')
                return reply.read(1024 * 1024 + 1)
            finally:
                connection.close()
        for level, version in ((1, '1.0.0'), (4, '1.0.3')):
            origin.publish(level=level)
            raw = get('registry/index.json')
            need(material.verify(raw, get('registry/index.json.sig'), 'registry'), 'LAN catalog signature failed')
            release = decoded(raw)['plugins'][0]['releases'][0]
            need(release['version'] == version, 'Unexpected fixture release')
            index = decoded(get('registry/files/' + release['digest'] + '.json'))
            for item in index['files']:
                sha = item['sha256']
                raw = get('blobs/' + sha[:2] + '/' + sha)
                need(len(raw) == item['size'] and hashlib.sha256(raw).hexdigest() == sha, 'Fixture blob failed validation')
                if item['path'] == 'main.lua':
                    need(b'tos.media.load' not in raw, 'Selected fixture would load media')
        origin.publish(level=1)


def build(directory, material, package):
    stage = directory / 'source'
    stage.mkdir(exist_ok=True)
    names = source_files()
    run(['rsync', '-at', '--from0', '--files-from=-', str(ROOT) + '/', str(stage) + '/'],
        input=b'\0'.join(names) + b'\0', stage='isolated source copy')
    fingerprint = source_digest(names, stage)
    need(source_digest(names, ROOT) == fingerprint, 'Production sources changed during snapshot')
    local = (ROOT / 'android/local.properties').read_text().splitlines()
    (stage / 'android/local.properties').write_text('\n'.join(line for line in local if line.startswith(('sdk.dir=', 'cmake.dir='))) + '\n')
    need(not (stage / 'android/keystore.properties').exists(), 'Owner signing configuration in snapshot')
    hub = stage / 'plugins/hub/main.lua'
    hub.write_bytes((ROOT / 'plugins/hub/main.lua').read_bytes() + b'\n' + (HERE / 'link_registry_hub.lua').read_bytes())
    java = os.environ.get('JAVA_HOME') or run(['/usr/libexec/java_home', '-v', '17'], stage='Java 17 discovery').decode().strip()
    run(['./gradlew', '--offline', '--console=plain', '--no-build-cache', '--max-workers=2', '-I',
         str(stage / 'tools/tests/link_registry_fixture.gradle'), '-PregistryFixtureProbe=true',
         '-PregistryFixturePublic=' + str(material.directory / 'public/keys.json'),
         '-PlinkRegistrySuffix=' + package.rsplit('.', 1)[1], ':app:assembleRegFixture', ':app:assembleRegFixtureAndroidTest'],
        cwd=stage / 'android', env={**os.environ, 'JAVA_HOME': java}, stage='isolated regFixture Gradle build', timeout=900)
    outputs = stage / 'android/app/build/outputs/apk'
    app = outputs / 'regFixture/app-regFixture.apk'
    test = outputs / 'androidTest/regFixture/app-regFixture-androidTest.apk'
    hashes = inspect_pair(app, test, package, material)
    preparation = {'package': package, 'material': str(material.directory), 'app': str(app), 'test': str(test),
                   'sha256': hashes, 'source': fingerprint}
    (directory / 'prepared.json').write_text(json.dumps(preparation))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    args = parser.add_mutually_exclusive_group(required=True)
    args.add_argument('--lan-host', type=ipaddress.IPv4Address)
    args.add_argument('--rebuild', type=Path)
    options = parser.parse_args()
    os.umask(0o077)
    if options.rebuild:
        directory = options.rebuild.resolve()
        need(isolated(directory), 'Expected a private preparation directory')
        plan = json.loads((directory / 'inputs.json').read_text())
        material = Material.open(plan['material'])
        package = plan['package']
    else:
        host = options.lan_host
        need(any(host in ipaddress.IPv4Network(net) for net in ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')),
             'Select a private LAN IPv4 address on this host')
        directory = Path(tempfile.mkdtemp(prefix='link-registry-p4-')).resolve()
        with socket.socket() as test_socket:
            test_socket.bind((str(host), 0))
            port = test_socket.getsockname()[1]
        run_id = secrets.token_hex(16)
        material = prepare(directory / ('reg2b-' + run_id), run_id, f'http://{host}:{port}/reg2b/{run_id}/')
        package = 'moe.kiwi.thinkos.p4reg' + secrets.token_hex(6)
        write_new(directory / 'inputs.json', json.dumps({'package': package, 'material': str(material.directory)}).encode())
    need(PACKAGE.fullmatch(package) and isolated(directory), 'Invalid private preparation')
    print('Private preparation:', directory, flush=True)
    mirror_check(material)
    print('Host LAN catalog, signatures and package bodies verified. Building regFixture.', flush=True)
    build(directory, material, package)
    print('Host APK pair verified. Device phase is separate.', flush=True)


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print(str(error) if type(error) is RuntimeError else type(error).__name__, file=sys.stderr)
        sys.exit(1)
