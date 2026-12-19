"""Fixtures and observations for an explicitly announced Link album measurement."""
import json
import random
import re
import time

from PIL import Image, ImageChops, ImageDraw, ImageOps


def make_photos(directory):
    size = (1600, 900)
    texture = Image.frombytes('L', size, random.Random(300).randbytes(size[0] * size[1]))
    background = ImageOps.colorize(texture, '#304756', '#b9ad9b')
    for index in range(300):
        image = ImageChops.offset(background, index * 11, index * 7)
        draw = ImageDraw.Draw(image)
        draw.rectangle((40, 40, 500, 190), fill=(20, 40 + index % 160, 70))
        draw.text((65, 75), f'Link album {index + 1:03}', fill='white', font_size=56)
        image.save(directory / f'{index:03}.jpg', quality=85)


def begin_album(device, measurements):
    device.start_log(clear=False)
    measurements.start()
    time.sleep((45 - time.time() % 60) % 60)
    measurements.begin_phase()
    assert 'clock.face|AMBIENT|' in device.debug('benchmark_state')
    return device.log_mark()


def finish_album(device, measurements, start):
    original = measurements.phase['pid']
    deadline = time.monotonic() + 30
    while True:
        logs = '\n'.join(line for line in device.log_since(start) if line.split()[1:2] == [original])
        rows = [dict(epoch=float(stamp), photos=int(count)) for stamp, count in re.findall(
            r'([0-9]+[.][0-9]+)[^\n]*\[plugin:gallery\] Local gallery scanned (\d+) photos', logs)]
        if rows and rows[-1]['photos'] == 300: break
        if time.monotonic() >= deadline: raise RuntimeError('Gallery did not scan the final 300-photo library: ' + str(rows[-3:]))
        time.sleep(.25)
    (measurements.output / 'gallery-scans.json').write_text(json.dumps(rows, indent=2) + '\n')
    measurements.stop('album')
    elapsed = measurements.rows[-1]['seconds']
    print(f'PASS gallery scanned {len(rows)} times through 300 photos in {elapsed:.1f}s; starting matched idle interval', flush=True)
    measurements.begin_phase()
    time.sleep(elapsed)
    measurements.stop('baseline')
    assert original == device.shell('pidof', measurements.package).strip()
    assert 'clock.face|AMBIENT|' in device.debug('benchmark_state')
