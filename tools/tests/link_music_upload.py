"""Run the built macOS music_upload_test Debug entry against an isolated Link simulator."""
import json
import os
from pathlib import Path
import plistlib
import select
import subprocess
import sys
import tempfile

from link_management_app import AppInstance, ROOT, child, deadline, product, send_line, sim_reply, simulator_window


def run():
    bundle, executable = product()
    kernel = bundle / 'Contents/Frameworks/App.framework/Resources/flutter_assets/kernel_blob.bin'
    if b'LINK_UP_EXTERNAL_SOURCE' not in kernel.read_bytes():
        raise ValueError('Build integration_test/music_upload_test.dart in Debug first.')
    entitlements = subprocess.run(['codesign', '-d', '--entitlements', '-', '--xml', bundle],
                                  capture_output=True, check=True).stdout
    if plistlib.loads(entitlements).get('com.apple.security.app-sandbox') is not True:
        raise ValueError('Expected a sandboxed Debug app.')
    instance = AppInstance(executable)
    simulator = ('from simulator.link_media import ROOTS; from simulator.link import serve_link; '
                 'ROOTS["music"] = ("audio", 54 << 20); serve_link(1,"127.0.0.1",0,False)')
    with tempfile.TemporaryDirectory(prefix='thinkos-test-link-up-', dir='/private/tmp') as scratch, child(
        [sys.executable, '-u', '-c', simulator], cwd=ROOT, stdin=subprocess.PIPE,
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env={**os.environ, 'TMPDIR': scratch},
    ) as sim:
        servers = sim_reply(sim)['devices']
        source = Path(scratch) / 'thinkos-test-external.flac'
        source.write_bytes(b'fLaC generated external fixture')
        replies, output = (Path(scratch) / name for name in ('to-app', 'from-app'))
        for path in (replies, output):
            os.mkfifo(path, 0o600)
        with replies.open('r+b', buffering=0) as writer, output.open('r+b', buffering=0) as reader:
            command = ['/usr/bin/open', '-n', '-g', '-W', '--env', f'LINK_UP_EXTERNAL_SOURCE={source}',
                       '--stdin', replies, '--stdout', output, '--stderr', output, bundle, '--args', instance.marker]
            passed = False
            try:
                with child(command) as launcher, deadline(600):
                    pending = b''
                    while True:
                        if not select.select([reader], [], [], .25)[0]:
                            if launcher.poll() is not None:
                                break
                            continue
                        *lines, pending = (pending + os.read(reader.fileno(), 8192)).split(b'\n')
                        for line in lines:
                            if not line.startswith(b'LINK-UP '):
                                if b'Exception' in line or b'Timeout:' in line or b'music_upload_test.dart:' in line:
                                    print(line.decode(errors='replace')[:320], file=sys.stderr, flush=True)
                                continue
                            event = json.loads(line[8:])
                            if 'pid' in event:
                                instance.record(event['pid'])
                                window = simulator_window(sim, servers, 0)
                                send_line(writer, window['qr'].encode())
                            if 'passed' in event:
                                passed = event['passed']
                            print(json.dumps(event, ensure_ascii=False), flush=True)
                if not passed:
                    raise RuntimeError('The music upload integration test did not pass.')
            finally:
                instance.close()
                send_line(sim.stdin, b'quit')
                sim.wait(timeout=5)


if __name__ == '__main__':
    run()
