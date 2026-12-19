"""Exercise local pairing on a Chinese reference device. Pass --samples for the announced muted media measurement."""
import argparse
from contextlib import ExitStack
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools'))
sys.path.insert(0, str(ROOT / 'tools/tests'))
from device_app_files import read_app_file
from device_hierarchy import dump_hierarchy, node_bounds, visible_nodes
from media_device import Device
from media_stream_device import BASE, PORT, Origin


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', default=os.environ.get('ANDROID_SERIAL', 'HUA0BWUT'))
    parser.add_argument('--samples', type=Path)
    parser.add_argument('--management', type=Path, help='Exercise owner management and merge restore on the paired reference device')
    parser.add_argument('--files', type=Path, help='Run the P2 media checks with generated fixtures in this directory')
    parser.add_argument('--throughput', action='store_true', help='Run the pre-announced P2 throughput measurement with --files')
    parser.add_argument('--repeat-song', type=Path, metavar='OUTPUT', help='Measure three interrupted uploads of the second song and matched idle periods')
    parser.add_argument('--commit-crash', action='store_true', help='Stop the debug application on both sides of its atomic rename')
    parser.add_argument('--verify-library', action='store_true', help='Check the marked HEIC fixture and countercheck the displayed player tabs')
    parser.add_argument('--library-policy', action='store_true', help='Check the reserve and album ownership using two independent native identities')
    parser.add_argument('--gallery-sync', type=Path, nargs=3, metavar=('OUTPUT', 'JPEG_A', 'JPEG_B'), help='Capture the idle gallery before and after syncing a real two-photo album')
    parser.add_argument('--album-burst', type=Path, metavar='OUTPUT', help='Measure a 300-photo sync, its trailing library event and matched idle clock')
    parser.add_argument('--lifecycle', type=Path, metavar='OUTPUT', help='Verify normal session removal, service shutdown and Wi-Fi transitions on the signed reference build')
    parser.add_argument('--deck-fault', action='store_true', help='Exercise restart with a damaged test-owned deck.json')
    parser.add_argument('--deck-check', type=Path, metavar='OUTPUT', help='Verify P3 layout navigation and reset on the paired device')
    parser.add_argument('--settings-check', type=Path, metavar='OUTPUT', help='Check P3 settings on the paired reference device')
    parser.add_argument('--settings-readonly', action='store_true', help='Only compare descriptions and languages on the paired device')
    parser.add_argument('--recover-place', type=Path, help='Recover the approved reference location through native search and the Link picker')
    parser.add_argument('--wifi-control', action='store_true', help='Run the announced matched idle Wi-Fi outage without an upload')
    parser.add_argument('--lockout', action='store_true', help='Check the five-failure gate on an otherwise unpaired reference device')
    args = parser.parse_args()
    if args.repeat_song and any((args.throughput, args.files, args.samples, args.lifecycle, args.gallery_sync, args.album_burst, args.wifi_control, args.commit_crash, args.lockout, args.library_policy, args.verify_library)):
        parser.error('Run the repeated song measurement on its own')
    if args.lifecycle and any((args.files, args.samples, args.lockout, args.gallery_sync, args.album_burst)):
        parser.error('Run the lifecycle checks on their own')
    if (args.gallery_sync or args.album_burst) and (any((args.files, args.samples, args.lockout)) or (args.gallery_sync and args.album_burst)):
        parser.error('Run one gallery exercise at a time')
    if any((args.throughput, args.commit_crash, args.verify_library, args.library_policy, args.wifi_control)) and not args.files:
        parser.error('P2 tests require --files pointing to their fixture directory')
    if sum((args.throughput, args.commit_crash, args.library_policy, args.wifi_control)) > 1:
        parser.error('Choose one device exercise per invocation')
    os.environ['ADB_MDNS'] = '0'
    dart = shutil.which('dart')
    if not dart or not shutil.which('zbarimg'):
        raise RuntimeError('dart and zbarimg are required')
    device = Device(args.serial)
    with ExitStack() as cleanup:
        if args.repeat_song:
            args.repeat_song.mkdir(parents=True, exist_ok=True)
            args.files = Path(cleanup.enter_context(tempfile.TemporaryDirectory(dir=args.repeat_song)))
            args.throughput = True
        if args.album_burst:
            from link_gallery_burst import make_photos
            args.album_burst.mkdir(parents=True, exist_ok=True)
            args.files = Path(cleanup.enter_context(tempfile.TemporaryDirectory(dir=args.album_burst)))
            make_photos(args.files)
        cleanup.enter_context(device.muted_media())
        run(args, device, dart)


def restore_tested_settings(device, keys, original, destination):
    expected = {key: original[key] for key in sorted(keys) if key in original}
    for key in sorted(keys):
        if key in expected:
            value = expected[key]
            device.debug('setting', key=key, value=str(value).lower() if isinstance(value, bool) else str(value))
        else:
            device.debug('setting', key=key, reset='true')

    deadline = time.monotonic() + 6
    while True:
        time.sleep(.8)
        system = json.loads(read_app_file(device.serial, 'files/settings/local.json') or b'{}').get('system', {})
        observed = {key: system[key] for key in sorted(keys) if key in system}
        if observed == expected or time.monotonic() >= deadline:
            break
    destination.write_text(json.dumps(observed, ensure_ascii=False, indent=2), encoding='utf-8')
    if observed != expected:
        raise RuntimeError(f'Settings restoration failed. Observed overrides saved to {destination}')


def run(args, device, dart):
    tested_settings = {'location.'+part for part in ('mode','name','latitude','longitude','elevation','timezone')} | {'units.system','cast.miracast'}
    if args.settings_check and not args.settings_readonly: time.sleep(1)
    prefs = json.loads(read_app_file(args.serial, 'files/settings/local.json') or b'{}').get('system', {})
    if args.settings_check and not args.settings_readonly:
        baseline = {key:prefs[key] for key in sorted(tested_settings) if key in prefs}
        destination=args.settings_check/'device-state-before.json'
        if destination.exists() and json.loads(destination.read_text())!=baseline: raise RuntimeError('Stored baseline differs from device')
        destination.write_text(json.dumps(baseline,ensure_ascii=False,indent=2))
    if prefs.get('link.enabled', False):
        raise RuntimeError('Use a reference device with Link initially disabled')
    path = '/data/local/tmp/thinkos-link-' + uuid.uuid4().hex + '.xml'

    def tree():
        dump_hierarchy(args.serial, path, compressed=True)
        return ET.fromstring(device.shell('cat', path))

    def find(predicate):
        deadline = time.monotonic()+14
        while time.monotonic()<deadline:
            node = next((node for node in visible_nodes(tree()) if predicate(node)), None)
            if node is not None: return node
        raise RuntimeError('Expected Android control did not appear')

    def tap(label):
        node = find(lambda node: label in (node.get('text'), node.get('content-desc')))
        left, top, right, bottom = node_bounds(node)
        device.tap((left+right)//2, (top+bottom)//2)

    def navigate(page):
        device.debug('hold_attention', value='AWAKE')
        for attempt in range(5):
            if attempt: device.shell('input', 'keyevent', 'KEYCODE_BACK')
            device.debug('page', value=page)
            time.sleep(.65)
            state = device.debug('benchmark_state').split('data=')[-1].strip().strip('"')
            if state.split('|')[0] == page: return
        raise RuntimeError('Could not open ' + page + '; current page ' + state.split('|')[0])

    def qr():
        end = time.monotonic()+12
        while time.monotonic() < end:
            scan = subprocess.run(['zbarimg','--quiet','--raw','-'],input=device.adb('exec-out','screencap','-p'),capture_output=True, timeout=5)
            value = scan.stdout.decode().strip()
            if scan.returncode==0 and value.startswith('thinkos-link://pair?'): return value
            time.sleep(.2)
        raise RuntimeError('No pairing QR found on the device')

    def listeners():
        return [line for line in device.shell('netstat','-tln').splitlines() if 'LISTEN' in line and re.search(r':(876[6-9]|877[0-5])\s',line)]

    if listeners(): raise RuntimeError('A service is already using a default Link port')
    program = 'link_files_device.dart' if args.files or args.gallery_sync else 'link_device.dart'
    deck = None
    if args.deck_check:
        from link_deck_device import DeckExercise
        deck = DeckExercise(device, args.deck_check, tree, tap, args.deck_fault)
        program = 'link_deck_device.dart'
    if args.management: program = 'link_management_device.dart'
    if args.settings_check: program = 'link_settings_device.dart'
    if args.recover_place: program = 'link_recover_place.dart'
    lifecycle = None
    if args.lifecycle:
        from link_lifecycle_device import LifecycleObservation
        lifecycle = LifecycleObservation(device, args.lifecycle)
        program = 'link_lifecycle_device.dart'
    measurements = None
    if args.throughput or args.wifi_control or args.album_burst:
        from link_transfer_measurements import TransferMeasurements
        measurements = TransferMeasurements(device, args.files.resolve().parent, trace_frames=bool(args.repeat_song))
        if args.throughput: program = 'link_throughput_device.dart'
    command = [dart,'--packages=.dart_tool/package_config.json',str(ROOT/'tools/tests'/program)]
    if args.management: command.append(str(args.management.resolve()))
    if args.deck_check: command.append(str(args.deck_check.resolve()))
    if args.deck_check and args.deck_fault: command.append('fault')
    if args.settings_check: command.append(str(args.settings_check.resolve()))
    if args.settings_readonly: command.append('--readonly')
    if args.recover_place: command.append(str(args.recover_place.resolve()))
    gallery = None
    if args.gallery_sync:
        from link_gallery_observation import GalleryObservation
        output, first, second = (path.resolve() for path in args.gallery_sync)
        gallery = GalleryObservation(device, output, (first, second))
        command.extend([str(output), '--gallery-sync', str(first), str(second)])
    if args.files: command.append(str(args.files.resolve()))
    if args.repeat_song: command.append('--repeat-song')
    if args.album_burst: command.append('--album-burst')
    if args.wifi_control: command.append('--wifi-control')
    if args.library_policy: command.append('--library-policy')
    inspect_ui = args.verify_library or args.commit_crash
    if inspect_ui: command.append('--verify-library')
    boundary = None
    if args.commit_crash:
        if not args.files or args.throughput:
            raise ValueError('--commit-crash requires the functional file fixtures')
        from link_commit_breakpoint import CommitBreakpoint
        boundary = CommitBreakpoint(device)
        command.append('--commit-crash')
    if args.lockout: command.append('--lockout')
    origin = None
    if args.samples:
        if f'tcp:{PORT}' in device.adb('reverse','--list').decode(): raise RuntimeError('Media fixture port already in use')
        if not (args.samples/'audio-mp3-cbr192.mp3').is_file(): raise RuntimeError('Missing standard audio fixture')
        command.append('--media')
        origin = Origin(args.samples)
    process = None
    settings_forward = None
    wifi_interrupted = False
    try:
        device.debug('hold_attention',value='ENGAGED')
        device.debug('page',value='home.main'); device.debug('settings',value='system'); tap('ThinkOS 伙伴')
        print('PASS settings entry and initially closed listener',flush=True)
        if lifecycle and any(lifecycle.counts.values()):
            for node in visible_nodes(tree()):
                if 'Link 生命周期验收' in (node.get('text'), node.get('content-desc')):
                    tap('Link 生命周期验收')
                    break
        process = subprocess.Popen(command,cwd=ROOT/'companion/packages/thinkos_link',stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,bufsize=1)
        for line in process.stdout:
            line = line.rstrip()
            if not line.startswith('LOCAL '):
                print(line,flush=True); continue
            action, value = line[6:], 'ok'
            if action=='qr': tap('配对新伙伴'); value=qr()
            elif deck and action.startswith('deck '): value=deck.run(action[5:])
            elif args.settings_check and action.startswith('offlineSearch '):
                port = int(action.split()[1]); assert 8766 <= port <= 8775
                settings_forward = device.adb('forward','tcp:0',f'tcp:{port}').decode().strip()
                assert settings_forward.isdigit() and device.shell('settings','get','global','wifi_on').strip()=='1'
                wifi_interrupted = True
                device.shell('svc','wifi','disable')
                deadline=time.monotonic()+15
                while 'Active default network: none' not in device.shell('dumpsys','connectivity'):
                    if time.monotonic()>deadline: raise TimeoutError('Wi-Fi still connected')
                    time.sleep(.2)
                value=settings_forward
            elif args.settings_check and action=='restoreWifi':
                device.shell('svc','wifi','enable')
                deadline=time.monotonic()+40
                while not re.search(r'Active default network: [0-9]+',device.shell('dumpsys','connectivity')):
                    if time.monotonic()>deadline: raise TimeoutError('Wi-Fi did not reconnect')
                    time.sleep(.3)
                wifi_interrupted=False
            elif args.settings_check and action.startswith('nativePlace '):
                section,expected = json.loads(action.removeprefix('nativePlace '))
                device.shell('input','keyevent','KEYCODE_BACK')
                device.debug('page',value='home.main'); device.debug('settings',value='system'); tap(section)
                find(lambda node: expected in node.get('text','') or expected in node.get('content-desc',''))
                device.screenshot(args.settings_check/'device-location.png')
            elif args.settings_check and action=='androidZone': value=device.shell('getprop','persist.sys.timezone').strip()
            elif lifecycle and action in ('switchOff', 'switchOn'):
                enabled = action == 'switchOn'
                if bool(listeners()) != enabled: tap('启用伙伴连接')
                lifecycle.wait(lambda: bool(listeners()) == enabled, 12)
            elif lifecycle and action == 'counts': value = json.dumps(lifecycle.counts)
            elif lifecycle and action == 'wifiCycle': value = lifecycle.cycle()
            elif lifecycle and action.startswith('completed '):
                _, operation, sequence = action.split()
                if operation == 'remove': lifecycle.wait(lambda: not listeners(), 8)
                lifecycle.complete(operation, int(sequence))
            elif action == 'galleryBefore' and gallery: gallery.before(navigate)
            elif action.startswith('gallerySynced ') and gallery: gallery.after(action.split()[1])
            elif action=='openSas': tap('配对新伙伴')
            elif action=='displayedCode': value=find(lambda node: re.fullmatch('[0-9]{6}',node.get('text',''))).get('text')
            elif action=='approve': tap('配对')
            elif action=='queue' and origin:
                origin.start(); device.adb('reverse',f'tcp:{PORT}',f'tcp:{PORT}')
                track=BASE+'/files/audio-mp3-cbr192.mp3'
                device.debug('media_load',url=track+'|'+track,kind='audio')
            elif action=='stopMedia' and origin: device.debug('media_stop')
            elif action=='stopMedia' and args.files: device.debug('media_stop')
            elif action=='measureStart' and measurements: measurements.start()
            elif action=='albumStart' and args.album_burst:
                from link_gallery_burst import begin_album
                album_start = begin_album(device, measurements)
            elif action=='albumStop' and args.album_burst:
                from link_gallery_burst import finish_album
                finish_album(device, measurements, album_start)
            elif action=='measureStop' and measurements: measurements.stop()
            elif action=='wifiOff' and measurements: measurements.wifi_off()
            elif args.repeat_song and action in ('resume', 'commit'): measurements.mark(action)
            elif action=='outageControl' and measurements: measurements.outage_control()
            elif action in ('arm-before', 'arm-after') and boundary:
                boundary.arm('destination' if action == 'arm-before' else 'finish')
            elif action == 'interrupt' and boundary: boundary.interrupt()
            elif action == 'verify-tabs' and inspect_ui:
                from PIL import Image, ImageChops, ImageStat
                directory = args.files.resolve().parent
                def pixels(name):
                    with Image.open(directory / (name + '.png')) as shot:
                        return shot.convert('RGB').resize((200, 320))
                def distance(left, right):
                    return sum(ImageStat.Stat(ImageChops.difference(left, right)).mean)
                music, video = pixels('screen-player'), pixels('screen-video')
                actual = pixels('video')
                matching, wrong = distance(actual, video), distance(actual, music)
                (directory / 'tabs.json').write_text(json.dumps(dict(videoToVideo=matching, videoToMusic=wrong),indent=2)+'\n')
                if not matching < wrong * .65: raise RuntimeError('Link screenshot did not capture the displayed video tab')
                print('PASS the Link video screenshot matches its USB screen reference', flush=True)
            elif action in ('gallery', 'player', 'video', 'clock') and args.files:
                if action == 'gallery':
                    if 'NIGHT' in device.debug('benchmark_state'):
                        device.debug('theme', value='DARK')
                        print('Gallery uses transient daytime rendering while the reference device is in NIGHT.', flush=True)
                    navigate('gallery.slideshow')
                    if inspect_ui:
                        from PIL import Image
                        for attempt in range(24):
                            time.sleep(1.1)
                            shot = Image.open(io.BytesIO(device.adb('exec-out', 'screencap', '-p'))).convert('RGB')
                            thumbnail = shot.resize((40, 40))
                            pixels = [thumbnail.getpixel((x, y)) for y in range(40) for x in range(40)]
                            red = sum(red > 145 and green < 115 and blue < 115 for red, green, blue in pixels)
                            blue = sum(blue > 120 and red < 115 and blue > green for red, green, blue in pixels)
                            if red > 240 and blue > 240: break
                            if attempt >= 2: device.tap(shot.width // 2, shot.height // 2)
                        else:
                            shot.save(args.files.resolve().parent / 'gallery-diagnostic.png')
                            raise RuntimeError('The oriented test photo did not appear on the gallery page')
                elif action in ('player', 'video'):
                    navigate('player.library')
                    tap('媒体库'); tap('音乐' if action == 'player' else '视频')
                    if inspect_ui:
                        def fixture(node):
                            label = node.get('text','') + ' ' + node.get('content-desc','')
                            return ('LINK2 测试曲' in label if action == 'player' else 'LINK2-视频-' in label)
                        found = find(fixture)
                        print('PASS visible', action, (found.get('text') or found.get('content-desc')).splitlines()[0], flush=True)
                        device.screenshot(args.files.resolve().parent / ('screen-' + action + '.png'))
                else: device.debug('page',value='clock.face')
                if action in ('gallery', 'clock'): time.sleep(1)
            elif action=='restart' and args.files:
                device.shell('am','force-stop','moe.kiwi.thinkos'); device.shell('am','start','-W','-n','moe.kiwi.thinkos/.MainActivity'); time.sleep(4)
            else: raise RuntimeError('Unknown fixture operation')
            print(value,file=process.stdin,flush=True)
        if process.wait(timeout=8): raise RuntimeError('Dart device smoke failed')
        for _ in range(30):
            if not listeners(): break
            time.sleep(.2)
        else: raise RuntimeError('Link still listening after last removal')
        print('PASS last removal closes the listener',flush=True)
    finally:
        if wifi_interrupted: device.shell('svc','wifi','enable')
        if settings_forward: device.adb('forward','--remove','tcp:'+settings_forward,check=False)
        if boundary: boundary.close()
        if process and process.poll() is None:
            process.stdin.close()
            try: process.wait(timeout=8)
            except subprocess.TimeoutExpired: process.terminate(); process.wait(timeout=5)
        if deck: deck.close()
        if origin:
            device.debug('media_stop'); device.adb('reverse','--remove',f'tcp:{PORT}',check=False); origin.stop()
        if args.settings_check and not args.settings_readonly:
            restore_tested_settings(device, tested_settings, prefs, args.settings_check/'device-state-after.json')
            print('PASS original location and units overrides restored',flush=True)
        if 'link.enabled' in prefs: device.debug('setting',key='link.enabled',value='false')
        else: device.debug('setting',key='link.enabled',reset='true')
        if args.files or (gallery and gallery.preview): device.debug('theme')
        device.shell('rm','-f',path); device.debug('page',value='clock.face'); device.debug('hold_attention')
        if measurements: measurements.close()
        if args.album_burst: device.stop_log()


if __name__ == '__main__':
    main()
