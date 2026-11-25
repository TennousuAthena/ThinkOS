"""Observe the real idle carousel while Link synchronizes two known photos."""
import hashlib
import json
from pathlib import Path
import re
import time

from device_app_files import read_app_file


class GalleryObservation:
    def __init__(self, device, output, photos):
        self.device = device
        self.output = output
        self.output.mkdir(parents=True, exist_ok=True)
        self.hashes = [hashlib.sha256(photo.read_bytes()).hexdigest() for photo in photos]
        if len(set(self.hashes)) != 2:
            raise ValueError('Choose two different JPEG fixtures')
        self.preview = False
        self.started = None
        self.captures = []
        self.pid = device.shell('pidof', 'moe.kiwi.thinkos').strip()
        self.log_start = device.shell('date', '+%m-%d %H:%M:%S.000').strip()

    def view(self):
        result = self.device.debug('benchmark_state')
        fields = re.search(r'data="([^"]+)"', result)[1].split('|')
        return dict(zip(('page', 'attention', 'theme', 'orientation', 'pid', 'touches', 'reason', 'luaBytes', 'navigation'), fields))

    def overrides(self):
        return {layer: json.loads(read_app_file(self.device.serial, f'files/settings/{layer}.json') or '{}').get('gallery', {})
                for layer in ('local', 'server')}

    def messages(self):
        log = self.device.adb('logcat', '-d', '-v', 'epoch', '--pid=' + self.pid, '-T', self.log_start, '-s', 'ThinkOS:V').decode()
        return [line for line in log.splitlines() if re.search(r'\[image:gallery\] displayed |Local gallery scanned \d+ photos', line)]

    def capture(self, name, identifier):
        view = self.view()
        if view['page'] != 'gallery.slideshow' or view['attention'] != 'AMBIENT' or view['pid'] != self.pid:
            raise RuntimeError('Gallery left the original idle slideshow: ' + str(view))
        if self.captures and any(view[key] != self.captures[0]['view'][key] for key in ('navigation', 'touches', 'orientation', 'theme')):
            raise RuntimeError('Navigation, touch count, orientation or theme changed during the observation')
        shot = self.output / (name + '.png')
        self.device.screenshot(shot)
        self.captures.append(dict(image=shot.name, displayed=identifier, sha256=hashlib.sha256(shot.read_bytes()).hexdigest(), view=view))
        print('PASS idle gallery displayed', identifier, '->', shot.name, flush=True)

    def before(self, navigate):
        if any(self.overrides().values()):
            raise RuntimeError('Gallery has a persisted override on this reference device')
        root = '/sdcard/Android/data/moe.kiwi.thinkos/files/Pictures'
        if self.device.shell('find', root, '-type', 'f').strip():
            raise RuntimeError('The reference picture directory must start empty')
        history = self.device.adb('logcat', '-d', '-v', 'epoch', '--pid=' + self.pid, '-s', 'ThinkOS:I').decode()
        earlier = [line for line in history.splitlines() if 'Local gallery scanned' in line]
        self.initial_scan = earlier[-1] if earlier else ''
        if self.view()['theme'] == 'NIGHT':
            self.preview = True
            self.device.debug('theme', value='DARK')
        navigate('gallery.slideshow')
        self.device.debug('hold_attention', value='AMBIENT')
        deadline = time.monotonic() + 42
        while time.monotonic() < deadline:
            messages = self.messages()
            daily = [line.split(' displayed ')[1] for line in messages if ' displayed OHR.' in line]
            scans = [line for line in messages if 'Local gallery scanned' in line] or [self.initial_scan]
            if daily and 'Local gallery scanned 0 photos' in scans[-1]:
                time.sleep(1.3)
                self.capture('before-bing', daily[-1])
                self.started = time.monotonic()
                return
            time.sleep(.5)
        raise RuntimeError('No daily picture and empty local scan observed: ' + str(self.messages()[-5:]))

    def after(self, album_id):
        expected = {digest[:16] + '.jpg': index for index, digest in enumerate(self.hashes, 1)}
        deadline = self.started + 1500
        detected = None
        while expected and time.monotonic() < deadline:
            messages = self.messages()
            if detected is None:
                if any('Local gallery scanned 2 photos' in line for line in messages):
                    detected = round(time.monotonic() - self.started, 2)
                elif time.monotonic() - self.started > 15:
                    raise RuntimeError('The library event did not rescan both photos before the periodic scan')
            shown = [line.split(' displayed ')[1] for line in messages if ' displayed ' in line]
            current = shown[-1] if shown else ''
            filename = Path(current).name
            if detected is not None and filename in expected and Path(current).parent.name == album_id:
                time.sleep(1.3)
                self.capture('after-photo-' + str(expected.pop(filename)), current)
            else:
                time.sleep(.8)
        if expected:
            raise RuntimeError('Automatic slideshow did not display ' + ', '.join(expected))
        overrides = self.overrides()
        if any(overrides.values()):
            raise RuntimeError('Gallery settings changed during the sync')
        report = dict(serial=self.device.serial, albumId=album_id, sourceSha256=self.hashes,
                      emptyToTwoPhotosObservedSeconds=detected, nightPreview=self.preview,
                      galleryOverrides=overrides, captures=self.captures)
        (self.output / 'verification.json').write_text(json.dumps(report, indent=2) + '\n')
        messages = self.messages()
        if self.initial_scan and self.initial_scan not in messages: messages.insert(0, self.initial_scan)
        (self.output / 'gallery.log').write_text('\n'.join(messages) + '\n')
