import json
import re
import time


class LifecycleObservation:
    package = 'moe.kiwi.thinkos'

    def __init__(self, device, output):
        self.device = device
        self.output = output
        self.pid = self.device.shell('pidof', self.package).strip()
        remote = self.device.shell('pm', 'path', self.package).strip().removeprefix('package:')
        receipt = json.loads((output / 'signature.json').read_text())
        installed = self.device.shell('sha256sum', remote).split()[0]
        if device.serial != 'HUA0BWUT' or not receipt['matchingSigners'] or installed != receipt['built']['sha256'] or not self.pid:
            raise RuntimeError('Expected the signed and installed reference build')
        self.baseline = self.crashes()
        self.counts = dict(remove=0, disable=0, network=0)
        checkpoint = output / 'lifecycle.json'
        if checkpoint.is_file():
            previous = json.loads(checkpoint.read_text())
            if previous['pid'] != self.pid or previous['newAppCrashEntries'] or any('Process: ' + self.package + ', PID: ' + self.pid in line for line in self.baseline):
                raise RuntimeError('The previous observations used another process or contain an application crash')
            self.counts = previous['counts']
        self.initial_network = self.network()
        if not self.initial_network: raise RuntimeError('Default Wi-Fi required')

    def crashes(self):
        text = self.device.adb('logcat', '-b', 'crash', '-d', '-v', 'epoch', '-s', 'AndroidRuntime:E').decode(errors='replace')
        return {match[0].strip() for match in re.finditer(r'^\s*[\d.]+\s+\d+\s+\d+ E AndroidRuntime: (?:.*FATAL EXCEPTION.*|Process: moe\.kiwi\.thinkos, PID: \d+)\s*$', text, re.M)}

    def network(self):
        text = self.device.shell('dumpsys', 'connectivity')
        active = re.search(r'Active default network: (\d+)', text)
        return active and any('network{' + active[1] + '}' in line and 'WIFI' in line and 'CONNECTED/CONNECTED' in line for line in text.splitlines())

    def wait(self, predicate, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if predicate(): return
            time.sleep(.2)
        raise TimeoutError('Local device state did not settle')

    def cycle(self):
        try:
            self.device.shell('svc', 'wifi', 'disable')
            self.wait(lambda: not self.network(), 15)
        finally:
            self.device.shell('svc', 'wifi', 'enable')
            self.wait(self.network, 40)
        return self.device.shell('ip', '-4', '-o', 'addr', 'show', 'wlan0').split(' inet ')[1].split('/')[0]

    def complete(self, action, index):
        assert self.counts[action] + 1 == index
        assert self.pid == self.device.shell('pidof', self.package).strip(), 'Application process changed'
        new = self.crashes() - self.baseline
        own = [line for line in new if re.search(r'\s' + self.pid + r'\s+\d+ E AndroidRuntime:', line) or 'Process: ' + self.package + ',' in line]
        assert not own, 'New application crash in Android crash buffer'
        self.counts[action] = index
        result = dict(pid=self.pid, counts=self.counts, newAppCrashEntries=len(own), sameProcess=True)
        (self.output / 'lifecycle.json').write_text(json.dumps(result, indent=2) + '\n')
        if index % 10 == 0: print(f'PASS {action} {index}/50, same PID, no new crash', flush=True)
