from base64 import b64encode
from contextlib import redirect_stdout
from copy import deepcopy
import hashlib
import heapq
from http.client import HTTPSConnection
from io import StringIO
from itertools import count
import json
from pathlib import Path
import socket
import ssl
import struct
import sys
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import patch
from urllib.parse import quote
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from simulator.link import BACKUP_BYTES, DIAGNOSTICS_BYTES, Device, Endpoint, LINK_PREFIX, LINK_VERSION, serve_link


def consent(row):
    return {key: row[key] for key in ('repo', 'commit', 'tier', 'permissions')}


class Peer:
    def __init__(self, test, **options):
        self.test = test
        temporary = TemporaryDirectory()
        test.addCleanup(temporary.cleanup)
        self.device = Device('Synthetic device', Path(temporary.name), **options)
        self.endpoint = Endpoint(self.device, '127.0.0.1', 0, None)
        test.addCleanup(self.endpoint.close)
        self.context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        self.context.check_hostname = False
        self.context.load_verify_locations(cafile=str(self.device.directory / 'local.crt'))
        self.connection = HTTPSConnection(self.endpoint.host, self.endpoint.port, context=self.context, timeout=5)
        test.addCleanup(self.connection.close)
        self.owner = self.grant('owner')

    def grant(self, role):
        client_id = str(uuid4())
        with self.device.cv:
            grant = self.device.grant(dict(clientId=client_id, name=role, platform='linux'))
            self.device.clients[client_id]['role'] = role
        return grant['token']

    def request(self, method, route, body=None, *, status=200, code=None, token=None, headers=None, raw=None):
        token = self.owner if token is None else token
        request_headers = {'X-Link-Proto': str(LINK_VERSION), 'Accept-Language': 'en', **(headers or {})}
        if token:
            request_headers['Authorization'] = 'Bearer ' + token
        if body is not None:
            raw = json.dumps(body).encode()
        self.connection.request(method, LINK_PREFIX + route, raw, request_headers)
        response = self.connection.getresponse()
        self.headers = response.headers
        raw_reply = response.read()
        data = json.loads(raw_reply) if raw_reply else None
        self.test.assertEqual(status, response.status, (method, route, data.get('error') if isinstance(data, dict) else None))
        if code:
            self.test.assertEqual(code, data['error']['code'], route)
            return data['error']
        return data

    def get(self, route, **kwargs):
        return self.request('GET', route, **kwargs)

    def patch_settings(self, scope, **values):
        route = 'settings/' + scope
        return self.request('PATCH', route, {'values': values}, headers={'If-Match': '"' + self.get(route)['rev'] + '"'})

    def location(self, name, zone='Asia/Hong_Kong'):
        self.request('POST', 'location', {'manual': dict(name=name, latitude=23.25, longitude=113.75, timezone=zone)},
                     headers={'If-Match': '"' + self.get('settings/system')['rev'] + '"'})

    def deck(self, config):
        return self.request('PUT', 'deck', config, headers={'If-Match': '"' + self.get('deck')['rev'] + '"'})

    def releases(self, plugin_id, **changes):
        with self.device.cv:
            registry = self.device.plugins.registry
            rows, _, _ = registry.current()
            rows[plugin_id].update(changes)
            registry.publish(list(rows.values()))

    def restore(self, backup, plan=None):
        if plan is None:
            plan = self.request('POST', 'restore/preview', backup)
        return self.request('POST', 'restore', dict(backup=backup, planId=plan['planId']))

    def until(self, route, predicate):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            result = self.get(route)
            if predicate(result):
                return result
            time.sleep(0.02)
        self.test.fail('Timed out waiting for ' + route)


class Events:
    def __init__(self, peer, token=None):
        ticket = peer.request('POST', 'events/ticket', token=token)['ticket']
        address = peer.endpoint.host, peer.endpoint.port
        connection = peer.context.wrap_socket(socket.create_connection(address, timeout=5), server_hostname=address[0])
        peer.test.addCleanup(connection.close)
        self.stream = connection.makefile('rb')
        peer.test.addCleanup(self.stream.close)
        key = b64encode(bytes(range(16))).decode()
        connection.sendall((f'GET {LINK_PREFIX}events?ticket={ticket} HTTP/1.1\r\nHost: {address[0]}\r\n'
                            f'Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\n'
                            'Sec-WebSocket-Version: 13\r\n\r\n').encode())
        peer.test.assertIn(b' 101 ', self.stream.readline())
        while self.stream.readline() not in (b'\r\n', b''):
            pass
        self.test = peer.test
        self.test.assertEqual('state', self.read()['type'])

    def read(self):
        opcode, length = self.stream.read(2)
        self.test.assertEqual(0x81, opcode)
        if length == 126:
            length = struct.unpack('!H', self.stream.read(2))[0]
        return json.loads(self.stream.read(length))

    def through(self, predicate):
        events = []
        while len(events) < 64:
            events.append(self.read())
            if predicate(events[-1]):
                return events
        self.test.fail('Expected event was not received')


class ManagementTests(unittest.TestCase):
    def test_control_levels_report_device_steps_and_only_publish_changes(self):
        peer = Peer(self)
        events = Events(peer)
        for command, field, cases in (
            ('media.volume', 'volume', [(55, 53), (54, 53), (3, 0), (0, 0), (10, 13),
                                        (30, 33), (93, 93), (97, 100), (100, 100)]),
            ('display.brightness', 'brightness', [(100, 100), (63, 65), (64, 65), (62, 60),
                                                  (10, 20), (0, 20), (100, 100)]),
        ):
            for requested, reported in cases:
                with self.subTest(command=command, requested=requested):
                    before = peer.get('state')
                    reply = peer.request('POST', 'commands', dict(target=command, args={'level': requested}))
                    self.assertEqual({'ok': True}, reply)
                    state = peer.get('state')
                    expected = {'level': reported}
                    if field == 'volume':
                        expected['muted'] = reported == 0
                    self.assertEqual(expected, state[field])
                    changed = expected != before[field]
                    self.assertEqual(before['rev'] + int(changed), state['rev'])
                    if changed:
                        event = events.through(lambda event: field in event.get('changed', {}))[-1]
                        self.assertEqual({'type': 'patch', 'rev': state['rev'], 'changed': {field: expected}}, event)

    def test_queue_preserves_existing_filename_and_media_type(self):
        peer = Peer(self)
        name = "Intro: + % &#='\"*?<>| 🎵e\u0301.flac"
        (peer.device.files.base/'music'/name).write_bytes(b'fLaC')
        peer.request('POST','commands',dict(target='media.queue',args={'items':[{'root':'music','path':name}],'start':1}))
        self.assertEqual(name, peer.get('state')['media']['title'])
        self.assertEqual('playing', peer.get('state')['media']['state'])

    def test_library_url_names_and_exact_cursor_round_trip(self):
        peer = Peer(self)
        events = Events(peer)
        directory = "相册 +%&#='＂🎵 (1) [Ａ]:"
        physical = peer.device.files.base / 'pictures' / directory
        physical.mkdir()
        name = "相片 +%&#='\"\\:*?<>|＂🎵 Ａe\u0301.jpg"
        normalized = name.replace('e\u0301', 'é')
        (physical / name).write_bytes(b'12345')
        (physical / 'a.jpg').write_bytes(b'0')
        address = 'library/pictures?dir=' + quote(directory, safe='')
        first = peer.get(address + '&limit=1')
        self.assertEqual('a.jpg', first['nextCursor'])
        page = peer.get(address + '&cursor=' + quote(first['nextCursor'], safe=''))
        self.assertEqual([directory + '/' + name], [item['path'] for item in page['items']])
        self.assertEqual([], peer.get(address + '&cursor=' + quote(name, safe=''))['items'])
        peer.get('library/pictures/file?path=' + quote(directory + '/' + normalized, safe=''), status=404, code='not_found')
        for character in '\\:*?"<>|':
            peer.request('POST', 'transfers', dict(root='pictures',dir='',name='new'+character+'.jpg',size=5,sha256='0'*64), status=400, code='invalid_args')
        file = 'library/pictures/file?path=' + quote(directory + '/' + name, safe='')
        self.assertEqual(12345, peer.get(file, headers={'Range':'bytes=0-4'}, status=206))
        peer.request('DELETE', file, status=204)
        self.assertFalse((physical / name).exists())
        events.through(lambda event: event.get('type') == 'library' and event.get('root') == 'pictures')
        peer.get('library/pictures?dir=%', status=400, code='bad_request')
        peer.get('library/pictures?dir=a&%64ir=b', status=400, code='bad_request')

    def test_library_delete_reports_filesystem_errors_without_losing_the_connection(self):
        peer = Peer(self)
        events = Events(peer)
        folder = peer.device.files.base / 'music'
        selected = folder / "中文 (24) [42]+A%2B&#='“引号”＂ｅé🎵.flac"
        other = folder / selected.name.replace(' ', '+')
        selected.write_bytes(b'selected')
        other.write_bytes(b'other')
        route = 'library/music/file?path='
        for failure, status, code in [(PermissionError(selected.name), 403, 'forbidden'),
                                      (OSError(selected.name), 500, 'internal')]:
            with patch.object(Path, 'unlink', side_effect=failure):
                error = peer.request('DELETE', route + quote(selected.name), status=status, code=code)
            self.assertNotIn(selected.name, json.dumps(error, ensure_ascii=False))
            self.assertEqual(b'selected', selected.read_bytes())
            self.assertFalse(peer.device.files.pending_events)
        encoded = quote(selected.name, safe='')
        for address in (encoded.replace('%20', '+'), encoded):
            selected.write_bytes(b'selected')
            peer.request('DELETE', route + address, status=204)
            self.assertFalse(selected.exists())
            self.assertEqual(b'other', other.read_bytes())
            self.assertIn(('library', 'music'), peer.device.files.pending_events)
            peer.request('DELETE', route + address, status=404, code='not_found')
            events.through(lambda event: event.get('type') == 'library' and event.get('root') == 'music')
        self.assertEqual([other.name], [item['name'] for item in peer.get('library/music')['items']])
        peer.request('DELETE', route + quote(other.name), status=204)
        self.assertFalse(other.exists())
        events.through(lambda event: event.get('type') == 'library' and event.get('root') == 'music')

    def test_multi_instance_console_keeps_models_identity_and_pairing_separate(self):
        output = StringIO()
        devices = []

        def commands():
            summary = json.loads(output.getvalue())['devices']
            self.assertEqual(3, len({row['port'] for row in summary}))
            self.assertEqual(3, len({row['fp'] for row in summary}))
            for row in summary:
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                context.check_hostname = False
                context.verify_mode = ssl.CERT_NONE
                connection = HTTPSConnection('127.0.0.1', row['port'], context=context, timeout=3)
                try:
                    connection.connect()
                    self.assertEqual(row['fp'], hashlib.sha256(connection.sock.getpeercert(binary_form=True)).hexdigest())
                    connection.request('GET', LINK_PREFIX + 'hello')
                    hello = json.load(connection.getresponse())
                    self.assertEqual(row['deviceId'], hello['deviceId'])
                    devices.append(hello)
                finally:
                    connection.close()
            yield '0 open'
            yield '1 display'
            yield '0 close'
            yield 'quit'

        with redirect_stdout(output), patch('sys.stdin', commands()):
            serve_link(3, '127.0.0.1', 0, False)
        self.assertGreater(len({row['model'] for row in devices}), 1)
        self.assertEqual(3, len({row['apk']['version'] for row in devices}))
        self.assertEqual([True, False, False], [json.loads(line)['open'] for line in output.getvalue().splitlines()[1:]])

    def test_owner_only_routes_and_optional_features(self):
        peer = Peer(self)
        control = peer.grant('control')
        features = {'plugins', 'update', 'diagnostics', 'backup'}
        self.assertTrue(features.issubset(peer.get('device')['features']))
        self.assertIn('rev', peer.get('state', token=control))
        routes = {'GET': ['plugins', 'plugins/catalog', 'update', 'diagnostics', 'backup'],
                  'POST': ['plugins/sim-radio/install', 'plugins/sim-weather/update', 'update/check', 'update/download',
                           'restore/preview', 'restore'], 'PUT': ['plugins/sim-weather/auto'], 'DELETE': ['plugins/sim-weather']}
        for method, paths in routes.items():
            for path in paths:
                with self.subTest(method=method, path=path):
                    peer.request(method, path, token=control, raw=b'{', status=403, code='forbidden')
                    peer.request(method, path, token='', status=401, code='unauthorized')
        for method, path in [('POST', 'update/install'), ('POST', 'power/reboot'), ('POST', 'power/shutdown'),
                             ('POST', 'plugins/sim-radio/push'), ('POST', 'plugins/sim-weather/disable'),
                             ('GET', 'update/download'), ('DELETE', 'plugins/catalog'), ('POST', 'plugins/Bad/install')]:
            peer.request(method, path, status=404, code='not_found')
        partial = Peer(self, management_features=('diagnostics',))
        self.assertEqual({'diagnostics'}, features.intersection(partial.get('device')['features']))
        partial.get('diagnostics')
        for method, path in [('GET', 'backup'), ('POST', 'restore/preview'), ('GET', 'plugins'), ('POST', 'update/check')]:
            partial.request(method, path, status=404, code='not_found')

    def test_catalog_and_current_verified_consent(self):
        peer = Peer(self)
        page = peer.get('plugins/catalog?tag=audio&query=station&refresh=1&limit=100')
        self.assertEqual((True, False, False, None, 0, 1), tuple(page[key] for key in
                         ('configured', 'expired', 'refreshing', 'error', 'offset', 'total')))
        first, = page['items']
        self.assertEqual(set('id name summary author repo license tier version commit digest size permissions why tags installed update revoked error'.split()), set(first))
        self.assertEqual(set(first['permissions']), set(first['why']))
        self.assertEqual([], peer.get('plugins/catalog?tag=audio&offset=1')['items'])
        self.assertEqual(1, len(peer.get('plugins/catalog?limit=1')['items']))
        translated = peer.get('plugins/catalog?tag=audio', headers={'Accept-Language': 'zh-Hant'})['items'][0]
        self.assertEqual('zh-Hant', peer.headers.get('Content-Language'))
        self.assertNotEqual(first['name'], translated['name'])
        self.assertNotEqual(first['why'], translated['why'])
        self.assertEqual(consent(first), consent(translated))
        for query in ('limit=x', 'offset=0&offset=1', 'refresh=sometimes'):
            peer.get('plugins/catalog?' + query, status=400, code='bad_request')

        route = 'plugins/' + first['id'] + '/install'
        agreed = consent(first)
        self.assertEqual(first, peer.request('POST', route, {}, status=428, code='consent_required')['offer'])
        for key in agreed:
            with self.subTest(missing=key):
                partial = {name: value for name, value in agreed.items() if name != key}
                peer.request('POST', route, {'consent': partial}, status=400, code='invalid_args')
        for bad in [None, [], {**agreed, 'permissions': 'network'}, {**agreed, 'permissions': [1]}, {**agreed, 'repo': ''}]:
            peer.request('POST', route, {'consent': bad}, status=400, code='invalid_args')
        for key, stale in [('repo', agreed['repo'] + 'x'), ('commit', 'f' * 40), ('tier', 'official'),
                           ('permissions', agreed['permissions'][:-1]), ('permissions', agreed['permissions'][::-1])]:
            with self.subTest(changed=key, value=stale):
                error = peer.request('POST', route, {'consent': {**agreed, key: stale}}, status=409, code='consent_mismatch')
                self.assertEqual(first, error['offer'])

        peer.releases(first['id'], repo='another-fixture/sim-radio')
        current = peer.get('plugins/catalog?tag=audio')['items'][0]
        self.assertEqual({**first, 'repo': current['repo']}, current)
        self.assertEqual(current, peer.request('POST', route, {'consent': agreed}, status=409, code='consent_mismatch')['offer'])
        self.assertFalse(current['installed'])
        self.assertEqual({'state': 'installing'}, peer.request('POST', route, {'consent': consent(current)}, status=202))
        peer.until('plugins/catalog?tag=audio', lambda catalog: catalog['items'][0]['installed'])
        record, = [row for row in peer.get('backup')['plugins'] if row['id'] == first['id']]
        self.assertEqual({key: current[key] for key in ('id', 'repo', 'commit', 'version')}, record)
        self.assertEqual('not-newer', peer.request('POST', route, {}, status=422, code='plugin_rejected')['reason'])

    def test_update_consent_for_increased_permissions_or_new_repo_only(self):
        peer = Peer(self)
        route = 'plugins/sim-weather/update'
        offer = peer.get('plugins/catalog?tag=weather')['items'][0]
        old = next(row for row in peer.get('plugins')['items'] if row['id'] == offer['id'])
        self.assertEqual({'version': offer['version']}, old['update'])
        self.assertGreater(len(offer['permissions']), len(old['permissions']))
        peer.request('PUT', 'plugins/sim-weather/auto', {'on': False})
        for stage in ('increase', 'source', 'same'):
            with self.subTest(stage=stage):
                if stage != 'increase':
                    changes = dict(version='1.2.0-rc.1' if stage == 'source' else '1.2.0')
                    if stage == 'source':
                        changes['repo'] = 'new-source/sim-weather'
                    peer.releases('sim-weather', **changes)
                row = peer.get('plugins/catalog?tag=weather')['items'][0]
                peer.request('POST', route, {'consent': {**consent(row), 'tier': 'official'}}, status=409, code='consent_mismatch')
                body = {}
                if stage != 'same':
                    self.assertEqual(row, peer.request('POST', route, {}, status=428, code='consent_required')['offer'])
                    body['consent'] = consent(row)
                peer.request('POST', route, body, status=202)
                peer.until('plugins/catalog?tag=weather', lambda catalog: not catalog['items'][0]['update'])
                installed = next(item for item in peer.get('plugins')['items'] if item['id'] == row['id'])
                self.assertEqual((row['version'], False, row['permissions']),
                                 (installed['version'], installed['autoUpdate'], installed['permissions']))

    def test_registry_unavailable_rejections_and_read_only_sources(self):
        peer = Peer(self)
        registry = peer.device.plugins.registry
        route = 'plugins/sim-radio/install'
        rows, _, _ = registry.current()
        signed = registry.document
        for attribute in ('online', 'configured'):
            with self.subTest(attribute=attribute), patch.object(registry, attribute, False):
                page = peer.get('plugins/catalog')
                self.assertEqual(attribute != 'configured', page['configured'])
                self.assertEqual('offline' if attribute == 'online' else None, page['error'])
                peer.request('POST', route, {}, status=503, code='unavailable')
                self.assertIn('sim-weather', [item['id'] for item in peer.get('plugins')['items']])
        with patch.object(registry, 'document', signed.replace(b'simulator/sim-radio', b'unverified/radio')):
            page = peer.get('plugins/catalog')
            self.assertEqual(([], 'signature'), (page['items'], page['error']))
            peer.request('POST', route, {'consent': consent(rows['sim-radio'])}, status=503, code='unavailable')
        registry.publish(list(rows.values()), expires=0)
        self.assertTrue(peer.get('plugins/catalog')['expired'])
        peer.request('POST', route, {}, status=503, code='unavailable')
        registry.publish(list(rows.values()))
        peer.releases('sim-radio', revoked=True)
        self.assertEqual('revoked', peer.request('POST', route, {}, status=422, code='plugin_rejected')['reason'])
        peer.releases('sim-radio', revoked=False, permissions=['system.apps'])
        self.assertEqual('blocked', peer.request('POST', route, {}, status=422, code='plugin_rejected')['reason'])
        registry.publish(list(rows.values()))
        for source in ('settings', 'sim-local'):
            peer.request('DELETE', 'plugins/' + source, status=409, code='not_removable')
            peer.request('PUT', 'plugins/' + source + '/auto', {'on': True}, status=409, code='not_removable')
        for item in peer.get('plugins')['items']:
            self.assertEqual(item['source'] == 'registry', item['removable'])
            self.assertEqual(item['removable'], 'autoUpdate' in item)
        peer.request('PUT', 'plugins/sim-weather/auto', {'on': 1}, status=400, code='invalid_args')
        for block in ('video', 'casting', 'limit'):
            with self.subTest(block=block):
                with peer.device.cv:
                    peer.device.casting = block == 'casting'
                    peer.device.state['media'].update(kind='video', state='playing' if block == 'video' else 'paused')
                    peer.device.settings.local['system']['plugins.max_installed'] = 1 if block == 'limit' else 16
                peer.request('POST', route, {}, status=503, code='unavailable')
        self.assertEqual('plugin-unavailable', peer.request('POST', 'plugins/unknown/install', {}, status=422, code='plugin_rejected')['reason'])

    def test_fast_install_and_failure_preserve_both_progress_events(self):
        for terminal in ('installed', 'failed'):
            with self.subTest(terminal=terminal):
                peer = Peer(self)
                owner = Events(peer)
                control = Events(peer, peer.grant('control'))
                original_deck = peer.get('deck')
                current_page = peer.get('state')['page']
                row = peer.get('plugins/catalog?tag=audio')['items'][0]
                route = 'plugins/' + row['id'] + '/install'
                pending, emitted = [], []
                serial = count()
                now = 0

                def schedule(delay, callback):
                    heapq.heappush(pending, (now + delay, next(serial), callback))

                deliver = peer.device.files.deliver

                def record(kind, fields):
                    emitted.append((now, dict(type=kind, **fields)))
                    deliver(kind, fields)

                with patch.object(peer.device, 'later', schedule), patch.object(peer.device.files, 'deliver', record):
                    peer.request('POST', route, dict(consent=consent(row)), status=202)
                    peer.request('POST', 'plugins/sim-weather/update', {}, status=409, code='busy')
                    if terminal == 'failed':
                        peer.releases(row['id'], revoked=True)
                    with peer.device.cv:
                        now, _, finish = heapq.heappop(pending)
                        finish()
                        self.assertIsNone(peer.device.plugins.installing)
                        self.assertFalse(emitted, 'Install should finish before the first event tick')
                        while pending:
                            now, _, publish = heapq.heappop(pending)
                            publish()
                progress = [(stamp, event) for stamp, event in emitted if event['type'] == 'plugin']
                self.assertEqual(['installing', terminal], [event['state'] for _, event in progress])
                self.assertGreaterEqual(progress[1][0] - progress[0][0], 0.5)
                seen = owner.through(lambda event: event.get('state') == terminal)
                self.assertEqual([event for _, event in progress], [event for event in seen if event['type'] == 'plugin'])
                if terminal == 'installed':
                    listing = peer.get('plugins')
                    self.assertIn({'type': 'plugins', 'rev': listing['rev']}, seen)
                    added = next(item for item in listing['items'] if item['id'] == row['id'])
                    self.assertEqual(['sim-radio.main'], added['pages'])
                    response = peer.request('DELETE', 'plugins/' + row['id'])
                    self.assertNotIn(row['id'], [item['id'] for item in response['items']])
                    seen += owner.through(lambda event: event.get('rev') == response['rev'])
                else:
                    self.assertEqual('revoked', progress[-1][1]['error'])
                    self.assertNotIn(row['id'], [item['id'] for item in peer.get('plugins')['items']])
                self.assertEqual(original_deck, peer.get('deck'))
                self.assertEqual(current_page, peer.get('state')['page'])
                self.assertNotIn('deck', [event['type'] for event in seen])
                peer.request('POST', 'commands', dict(target='media.volume', args=dict(level=12)))
                end = control.through(lambda event: 'volume' in event.get('changed', {}))
                self.assertEqual(['patch'], [event['type'] for event in end])

    def test_installed_revision_events_publish_the_final_change(self):
        peer = Peer(self)
        events = Events(peer)
        route = 'plugins/sim-weather/auto'
        timestamps = []
        deliver = peer.device.files.deliver

        def timed(kind, fields):
            if kind == 'plugins':
                timestamps.append(time.monotonic())
            deliver(kind, fields)

        with patch.object(peer.device.files, 'deliver', timed):
            first = peer.request('PUT', route, {'on': False})
            self.assertEqual({'type': 'plugins', 'rev': first['rev']}, events.read())
            revisions = [peer.request('PUT', route, {'on': on})['rev'] for on in (True, False, True)]
            self.assertEqual({'type': 'plugins', 'rev': revisions[-1]}, events.read())
        self.assertGreaterEqual(timestamps[1] - timestamps[0], 0.999)
        self.assertEqual(revisions[-1], peer.get('plugins')['rev'])

    def test_independent_update_checks_download_and_media_admission(self):
        current, older, third = (Peer(self, profile=index) for index in range(3))
        self.assertEqual(3, len({peer.get('device')['apk']['version'] for peer in (current, older, third)}))
        self.assertEqual(3, len({peer.get('hello')['deviceId'] for peer in (current, older, third)}))
        third_before = third.get('update')
        current.request('POST', 'update/download', status=409, code='not_applicable')
        current.request('POST', 'update/check', status=202)
        current.request('POST', 'update/check', status=409, code='not_applicable')
        self.assertFalse(current.until('update', lambda status: status['phase'] == 'up_to_date')['can_download'])
        events = Events(older)
        older.request('POST', 'update/check', status=202)
        available = older.until('update', lambda status: status['phase'] == 'available')
        self.assertTrue(available['can_download'])
        self.assertEqual({'type': 'update'}, events.read())
        with older.device.cv:
            older.device.state['media'].update(kind='video', state='playing')
        older.request('POST', 'update/download', status=409, code='not_applicable')
        with older.device.cv:
            older.device.state['media']['state'] = 'paused'
            older.device.casting = True
        older.request('POST', 'update/download', status=409, code='not_applicable')
        with older.device.cv:
            older.device.casting = False
        older.request('POST', 'update/download', status=202)
        older.request('POST', 'update/download', status=409, code='not_applicable')
        ready = older.until('update', lambda status: status['phase'] == 'ready')
        self.assertTrue(ready['can_install'])
        self.assertEqual((available['current_code'], ready['size']), (ready['current_code'], ready['downloaded']))
        self.assertEqual({'type': 'update'}, events.read())
        older.request('POST', 'update/install', status=404, code='not_found')
        older.patch_settings('system', **{'update.enabled': False})
        self.assertFalse(older.get('update')['can_check'])
        older.request('POST', 'update/check', status=409, code='not_applicable')
        self.assertEqual(third_before, third.get('update'))
        self.assertEqual('up_to_date', current.get('update')['phase'])

    def test_diagnostics_redacts_nested_text_but_direct_update_is_lossless(self):
        peer = Peer(self)
        device = peer.device
        private = 'fixture-private-string'
        release_notes = private + '-release-notes'
        result_text = {key: f'{private}-result-{key}' for key in ('message', 'notes', 'reason')}
        peer.location(private)
        peer.patch_settings('sim-weather', access_key=private)
        peer.patch_settings('weather', endpoint='https://private.invalid/' + private)
        with device.cv:
            device.updates.status.update(notes=release_notes, result=dict(kind='updated', version='1.0.3', code=3,
                extra=private, **result_text), components=[
                    dict(id='timesync', version='v1.1', code=1, state='current', extra=private),
                    dict(id='thinkos-cast', version='1.2.3-rc.4', code=2, state='ready'),
                    dict(id='thinkos-shell', version='v1.1-' + private, code=3, state='available'),
                    dict(id='thinkos-power', version='192.0.2.1', code=4, state='ready')])
            device.updates.status['inventory']['modules'][0]['installed_version'] = private
            device.plugins.items['weather']['error'] = private + '-plugin-error'
            device.crashes.append(dict(at=1234, message=private + '-crash-message', type=private))
            device.files.log[:] = [dict(at=stamp, event='alert.info') for stamp in range(510)]
        peer.request('POST', 'commands', dict(target='alert.show', args=dict(level='info', title=private, body=private)))
        public = peer.get('update')
        self.assertEqual(release_notes, public['notes'])
        self.assertEqual(result_text, {key: public['result'][key] for key in result_text})
        summary = peer.get('diagnostics')
        self.assertNotIn('logs', summary)
        report = peer.get('diagnostics?logs=1')
        for response in (summary, report):
            encoded = json.dumps(response, ensure_ascii=False).encode()
            self.assertLessEqual(len(encoded), DIAGNOSTICS_BYTES)
            self.assertNotIn('notes', response['update'])
            for text in (private, peer.owner, 'access_key', '192.0.2.1', 'https://private.invalid'):
                self.assertNotIn(text.encode(), encoded)
        self.assertEqual(['v1.1', '1.2.3-rc.4', '', ''], [row['version'] for row in report['update']['components']])
        self.assertEqual(dict(kind='updated', version='1.0.3', code=3, message='', notes=''), report['update']['result'])
        self.assertEqual('plugin_error', next(row for row in report['plugins'] if row['id'] == 'weather')['error'])
        self.assertEqual(dict(count=1, last=dict(at=1234, type='uncaught')), report['crashes'])
        self.assertIn('location.name', report['overrides']['system'])
        self.assertEqual(['endpoint'], report['overrides']['plugins']['weather'])
        self.assertEqual([dict(id='timesync', version='1')], report['modules'])
        self.assertEqual(peer.get('device')['modules'], report['modules'])
        self.assertEqual(dict(enabled=True, port=peer.endpoint.port, clients=1), report['link'])
        self.assertEqual(peer.get('logs?limit=500'), report['logs'])
        self.assertEqual(500, len(report['logs']))
        self.assertIn(private, public['components'][2]['version'])
        self.assertEqual(public, peer.get('update'))

    def test_cross_model_backup_merges_atomic_scopes_and_never_grants_permissions(self):
        source, target = Peer(self), Peer(self, profile=1)
        source.location('Source private place')
        source.patch_settings('system', **{'display.orientation': 'landscape', 'units.system': 'imperial'})
        source.patch_settings('weather', interval='30')
        source.patch_settings('sim-weather', refresh=False, access_key='private-plugin-key')
        config = {'order': ['tiles.main', 'clock.face'], 'hidden': ['aero.main'], 'roles': {'home': 'tiles.main'}}
        source.deck(config)
        with source.device.cv:
            source.device.settings.local['system'].update({'onboarding.done': 99, 'link.port': 8767})
            source.device.files.albums['private-album'] = {}
        backup = source.get('backup')
        self.assertEqual(source.get('hello')['model'], backup['model'])
        self.assertNotEqual(backup['model'], target.get('hello')['model'])
        self.assertEqual({'display.orientation': 'landscape', 'units.system': 'imperial'}, backup['settings']['system'])
        self.assertEqual({'sim-weather': {'refresh': False}, 'weather': {'interval': '30'}}, backup['settings']['plugins'])
        self.assertEqual(config, backup['deck'])
        registry_plugin, = backup['plugins']
        self.assertEqual({'id', 'repo', 'version', 'commit'}, set(registry_plugin))
        self.assertEqual('sim-weather', registry_plugin['id'])
        for private in ('Source private place', 'private-plugin-key', 'private-album', source.owner, source.device.id, 'link.', 'onboarding.'):
            self.assertNotIn(private, json.dumps(backup))

        target.location('Target private place', 'America/New_York')
        target.patch_settings('weather', endpoint='https://target.invalid/forecast')
        target_state = target.get('state')
        before = target.get('backup?location=1')
        target_location = {key: value for key, value in before['settings']['system'].items() if key.startswith('location.')}
        registry_plugin.update(permissions=['system.apps'], autoUpdate=True, repo='untrusted/repo')
        backup['plugins'] += [dict(registry_plugin, id='weather'), dict(registry_plugin, id='missing-elsewhere')]
        plan = target.request('POST', 'restore/preview', backup)
        self.assertEqual(before, target.get('backup?location=1'))
        self.assertEqual([dict(scope='system', key='display.orientation', reason='unknown'),
                          dict(scope='sim-weather', key='refresh', reason='not_installed')], plan['settings']['rejected'])
        self.assertEqual([{'scope': 'weather', 'key': 'interval', 'from': '15', 'to': '30'}], plan['settings']['changes'])
        self.assertEqual(['weather'], plan['plugins']['installed'])
        self.assertEqual([('sim-weather', True), ('missing-elsewhere', False)],
                         [(row['id'], row['offer']) for row in plan['plugins']['missing']])
        target.releases('sim-weather', revoked=True)
        target.request('POST', 'restore', dict(backup=backup, planId=plan['planId']), status=409, code='plan_changed')
        target.releases('sim-weather', revoked=False)
        result = target.restore(backup, plan)
        self.assertEqual(dict(scopes=['weather'], deck=True), result['applied'])
        self.assertEqual(plan['settings'], result['settings'])
        self.assertEqual(plan['deck'], result['deck'])
        self.assertEqual(target_state['page'], target.get('state')['page'])
        after = target.get('backup?location=1')
        self.assertEqual(config, after['deck'])
        self.assertEqual(target_location, after['settings']['system'])
        self.assertEqual({'endpoint': 'https://target.invalid/forecast', 'interval': '30'}, after['settings']['plugins']['weather'])
        self.assertEqual([], after['plugins'])
        self.assertEqual('metric', target.device.settings.get('system', 'units.system'))
        del backup['settings']['system']['display.orientation']
        self.assertEqual(['system'], target.restore(backup)['applied']['scopes'])
        self.assertEqual('imperial', target.device.settings.get('system', 'units.system'))
        offer = target.request('POST', 'plugins/sim-weather/install', {}, status=428, code='consent_required')['offer']
        self.assertNotEqual(registry_plugin['repo'], offer['repo'])
        self.assertNotIn('system.apps', offer['permissions'])
        self.assertEqual('owner', target.device.clients[next(iter(target.device.clients))]['role'])

    def test_round_trip_location_opt_in_unlisted_settings_and_deck_null(self):
        peer = Peer(self)
        peer.location('Original place')
        peer.patch_settings('system', **{'units.system': 'imperial'})
        peer.patch_settings('sim-weather', refresh=False, access_key='kept-on-target')
        backup = peer.get('backup')
        with_place = peer.get('backup?location=1')
        self.assertIsNone(backup['deck'])
        self.assertEqual({'units.system': 'imperial'}, backup['settings']['system'])
        self.assertEqual('Original place', with_place['settings']['system']['location.name'])
        peer.patch_settings('system', **{'units.system': 'metric', 'update.auto_install': False})
        peer.patch_settings('sim-weather', refresh=True)
        peer.location('Target place', 'Europe/London')
        current_deck = peer.deck({'roles': {'home': 'aero.main'}})
        omitted = dict(backup)
        del omitted['deck']
        plan = peer.request('POST', 'restore/preview', omitted)
        self.assertFalse(plan['deck']['change'])
        peer.patch_settings('system', **{'display.brightness_max': 75})
        peer.request('POST', 'restore', {'planId': plan['planId'], 'backup': omitted}, status=409, code='plan_changed')
        self.assertEqual('metric', peer.device.settings.get('system', 'units.system'))
        fresh = peer.request('POST', 'restore/preview', omitted)
        result = peer.restore(omitted, fresh)
        self.assertEqual({'scopes': ['system', 'sim-weather'], 'deck': False}, result['applied'])
        peer.request('POST', 'restore', {'planId': fresh['planId'], 'backup': omitted}, status=409, code='plan_changed')
        self.assertEqual(current_deck, peer.get('deck'))
        self.assertEqual('Target place', peer.get('backup?location=1')['settings']['system']['location.name'])
        restored = peer.get('backup')
        self.assertEqual({'units.system': 'imperial', 'display.brightness_max': 75, 'update.auto_install': False},
                         restored['settings']['system'])
        self.assertEqual(backup['settings']['plugins'], restored['settings']['plugins'])
        self.assertEqual('kept-on-target', peer.device.settings.get('sim-weather', 'access_key'))
        self.assertEqual({'scopes': [], 'deck': True}, peer.restore(backup)['applied'])
        self.assertIsNone(peer.get('backup')['deck'])
        self.assertEqual(peer.get('deck')['defaults']['roles'], peer.get('deck')['roles'])
        self.assertEqual({'scopes': [], 'deck': False}, peer.restore(backup)['applied'])
        peer.restore(with_place)
        current = peer.get('backup?location=1')['settings']['system']
        self.assertEqual(with_place['settings']['system'], {key: current[key] for key in with_place['settings']['system']})
        with_place['settings']['system']['location.timezone'] = 'US/Pacific'
        with_place['settings']['plugins']['radio'] = {'country': 'hk'}
        peer.restore(with_place)
        normalized = peer.get('backup?location=1')['settings']
        self.assertEqual('America/Los_Angeles', normalized['system']['location.timezone'])
        self.assertEqual('HK', normalized['plugins']['radio']['country'])
        peer.restore(dict(backup, deck={}))
        self.assertEqual({}, peer.get('backup')['deck'])

    def test_restore_field_permissions_constraints_and_invalid_decks(self):
        peer = Peer(self)
        peer.location('Preserved')
        backup = peer.get('backup')
        baseline = peer.get('backup?location=1')
        cases = [({'link.enabled': False, 'link.port': 1234, 'onboarding.done': 8, 'location.search_url': 'private'}, 'unknown'),
                 ({'display.brightness_max': 'bright'}, 'type'), ({'display.brightness_max': 200}, 'range'),
                 ({'display.brightness_max': 81, 'location.name': 'must not bypass the step'}, 'step'),
                 ({'sleep.start': '23:00', 'sleep.end': '23:00'}, 'constraint'),
                 ({'location.latitude': 95}, 'range'), ({'location.timezone': 'Unknown/Zone'}, 'choice'),
                 ({'location.name': 'x' * 161}, 'choice'), ({'cast.miracast': True}, 'module')]
        for values, reason in cases:
            with self.subTest(values=values):
                sample = dict(backup, settings=dict(system={**values, 'units.system': 'imperial'},
                    plugins={'sim-weather': {'access_key': 'forged', 'refresh': False}, 'weather': {'units.system': 'metric'}}))
                plan = peer.request('POST', 'restore/preview', sample)
                rejected = {(row['scope'], row['key']): row['reason'] for row in plan['settings']['rejected']}
                self.assertIn(reason, [value for (scope, _), value in rejected.items() if scope == 'system'])
                if reason == 'constraint':
                    self.assertTrue(all(rejected['system', key] == reason for key in values))
                self.assertEqual('unknown', rejected['sim-weather', 'access_key'])
                self.assertEqual('scope', rejected['weather', 'units.system'])
                self.assertNotIn('forged', json.dumps(plan))
                self.assertEqual([], plan['settings']['changes'])
                self.assertEqual(dict(scopes=[], deck=False), peer.restore(sample, plan)['applied'])
                self.assertEqual(baseline, peer.get('backup?location=1'))
        original = peer.get('deck')
        for config, reason in [({'order': ['absent.page']}, 'unknown_page'), ({'hidden': ['sim-weather.main']}, 'not_navigable'),
                               ({'roles': {'ambient': 'tiles.main'}}, 'role_not_declared'),
                               ({'hidden': [original['roles']['home']]}, 'home_hidden'),
                               ({'order': ['clock.face'], 'hidden': ['clock.face']}, 'duplicate')]:
            sample = dict(backup, deck=config)
            plan = peer.request('POST', 'restore/preview', sample)
            self.assertFalse(plan['deck']['change'])
            self.assertEqual(reason, plan['deck']['problems'][0]['reason'])
            self.assertFalse(peer.restore(sample, plan)['applied']['deck'])
        self.assertEqual(original, peer.get('deck'))

    def test_restore_body_limits_malformed_documents_and_plan_binding(self):
        peer = Peer(self)
        backup = peer.get('backup')
        raw = json.dumps(backup).encode()
        plan = peer.request('POST', 'restore/preview', raw=raw.rjust(BACKUP_BYTES))
        self.assertRegex(plan['planId'], r'^[a-f0-9]{64}$')
        apply = json.dumps(dict(planId=plan['planId'], backup=backup)).encode()
        peer.request('POST', 'restore', raw=apply.rjust(BACKUP_BYTES))
        for route, size in [('restore/preview', BACKUP_BYTES + 1), ('restore', BACKUP_BYTES + 1),
                            ('plugins/sim-radio/install', 65537), ('update/check', 65537)]:
            peer.request('POST', route, raw=b'', headers={'Content-Length': str(size)}, status=413, code='too_large')
            self.assertEqual('close', peer.headers['Connection'])
        for invalid in [None, {}, dict(backup, version=True), dict(backup, model=[]), dict(backup, api=-1),
                        dict(backup, settings={'system': {}}), dict(backup, settings={'system': {}, 'plugins': {'system': {}}}),
                        dict(backup, settings={'system': {}, 'plugins': {'sim-weather': []}}),
                        dict(backup, deck=[]), dict(backup, plugins=[{'id': 'bad/slash'}]),
                        dict(backup, plugins=backup['plugins'] * 2)]:
            with self.subTest(invalid=invalid):
                problem = peer.request('POST', 'restore/preview', raw=json.dumps(invalid).encode(), status=400, code='invalid_backup')
                self.assertTrue(problem['problems'])
        for invalid_json in (b'{"x":1,"x":2}', b'{"x":NaN}', b'{"x":1e999}', b'\xff', b'[' * 1100):
            self.assertTrue(peer.request('POST', 'restore/preview', raw=invalid_json, status=400, code='invalid_backup')['problems'])
        too_many = dict(backup, settings=dict(system={str(index): 0 for index in range(8193)}, plugins={}))
        self.assertTrue(peer.request('POST', 'restore/preview', too_many, status=400, code='invalid_backup')['problems'])
        plan = peer.request('POST', 'restore/preview', backup)
        reordered = dict(reversed(list(backup.items())))
        self.assertEqual(plan, peer.request('POST', 'restore/preview', reordered))
        altered = deepcopy(backup)
        altered['settings']['system']['units.system'] = 'imperial'
        peer.request('POST', 'restore', {'planId': plan['planId'], 'backup': altered}, status=409, code='plan_changed')
        peer.deck({'hidden': ['aero.main']})
        peer.request('POST', 'restore', {'planId': plan['planId'], 'backup': backup}, status=409, code='plan_changed')
        self.assertEqual('metric', peer.device.settings.get('system', 'units.system'))
