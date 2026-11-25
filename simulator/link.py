import base64
from collections import deque
from dataclasses import dataclass
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import uuid


LINK_VERSION = 1
LINK_PREFIX = f'/link/v{LINK_VERSION}/'
MANAGEMENT_FEATURES = ('plugins', 'update', 'diagnostics', 'backup')
PLUGIN_ID = re.compile(r'[a-z][a-z0-9-]{0,63}')
COMPONENT_VERSION = re.compile(r'v?[0-9]+(?:\.[0-9]+){0,2}(?:-(?:alpha|beta|rc)[.-]?[0-9]+)?')
CONSENT_KEYS = ('repo', 'commit', 'tier', 'permissions')
BACKUP_BYTES = 1 << 20
DIAGNOSTICS_BYTES = 256 << 10
PLUGIN_API = 15


@dataclass(frozen=True)
class EventTicket:
    client_id: str
    version: int
    expires: float


def encode(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode()


def decode(text, size):
    raw = base64.b64decode(text + '=' * (-len(text) % 4), altchars=b'-_', validate=True)
    if encode(raw) != text or len(raw) != size: raise ValueError('invalid encoding')
    return raw


class Fault(Exception):
    def __init__(self, status, code, **fields):
        super().__init__(code)
        self.status, self.code, self.fields = status, code, fields


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False).encode()


def bounded(value, maximum):
    if len(json_bytes(value)) > maximum:
        raise Fault(413, 'too_large')
    return value


def select_fields(row, keys):
    return {key: row[key] for key in keys if key in row}


def wire_string(value, maximum, minimum=0):
    return isinstance(value, str) and minimum <= len(value.encode()) <= maximum


def url_component(raw):
    if re.search(r'%(?![a-fA-F0-9]{2})', raw):
        raise Fault(400, 'bad_request')
    return urllib.parse.unquote(raw)


def link_query(raw):
    result = {}
    for field in filter(None, raw.split('&')):
        key, _, value = field.partition('=')
        key = url_component(key.replace('+', ' '))
        if key in result:
            raise Fault(400, 'bad_request')
        result[key] = url_component(value.replace('+', ' '))
    return result


def management_feature(method, route):
    if method == 'GET' and route in ('plugins', 'plugins/catalog', 'update', 'diagnostics', 'backup'):
        return route.split('/')[0]
    if method == 'POST':
        if route in ('restore', 'restore/preview'):
            return 'backup'
        if route in ('update/check', 'update/download'):
            return 'update'
    parts = route.split('/')
    if len(parts) < 2 or parts[0] != 'plugins' or not PLUGIN_ID.fullmatch(parts[1]):
        return None
    if ((method == 'DELETE' and len(parts) == 2 and parts[1] != 'catalog') or
            (method == 'PUT' and parts[2:] == ['auto']) or
            (method == 'POST' and parts[2:] in (['install'], ['update']))):
        return 'plugins'
    return None


def query_flag(query, key):
    value = query.get(key, '0')
    if value not in ('0', '1', 'false', 'true'):
        raise Fault(400, 'bad_request')
    return value in ('1', 'true')


def fixture_release(plugin_id, version, name, summary, permissions, tag):
    digest = hashlib.sha256(f'{plugin_id}/{version}'.encode()).hexdigest()
    reasons = {'network': ('Read the station list', '读取电台列表', '讀取電台列表') if tag == 'audio' else summary,
               'media': ('Play a station', '播放电台', '播放電台'),
               'location': ('Select the local forecast', '选择当地预报', '選擇當地預報')}
    return dict(id=plugin_id, name=name, summary=summary, author='ThinkOS Simulator',
                repo='simulator/' + plugin_id, license='MIT', tier='reviewed', version=version,
                commit=digest[:40], digest=digest, size=4096, permissions=permissions,
                why={key: reasons[key] for key in permissions}, tags=[tag], revoked=False, error=None)


class RegistryFixture:
    def __init__(self, directory):
        self.key = directory / 'fixture-registry.key'
        self.public = directory / 'fixture-registry.pub'
        self.signature = directory / 'fixture-registry.sig'
        self.configured = self.online = True
        subprocess.run(['openssl', 'genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256',
                        '-out', self.key], capture_output=True, check=True)
        subprocess.run(['openssl', 'pkey', '-in', self.key, '-pubout', '-out', self.public],
                       capture_output=True, check=True)
        self.publish([
            fixture_release('sim-radio', '1.0.0', ('Radio', '电台', '電台'),
                            ('Play simulated stations', '播放模拟电台', '播放模擬電台'), ['network', 'media'], 'audio'),
            fixture_release('sim-weather', '1.1.0', ('Forecast', '天气预报', '天氣預報'),
                            ('Read a local forecast', '读取当地预报', '讀取當地預報'), ['location', 'network'], 'weather'),
        ])

    def publish(self, releases, expires=None):
        document = json_bytes(dict(releases=releases, expires=time.time() + 86400 if expires is None else expires))
        subprocess.run(['openssl', 'dgst', '-sha256', '-sign', self.key, '-out', self.signature],
                       input=document, capture_output=True, check=True)
        self.document = document

    def current(self):
        if not self.configured:
            return {}, False, None
        verified = subprocess.run(['openssl', 'dgst', '-sha256', '-verify', self.public, '-signature', self.signature],
                                  input=self.document, capture_output=True)
        if verified.returncode:
            return {}, False, 'signature'
        data = json.loads(self.document)
        releases = {row['id']: row for row in data['releases']}
        return releases, time.time() > data['expires'], None if self.online else 'offline'


def localized(words, language):
    return words[{'zh-Hans': 1, 'zh-Hant': 2}.get(language, 0)]


def registry_version(value):
    core, _, suffix = value.partition('-')
    prerelease = tuple((0, int(part)) if part.isdecimal() else (1, part) for part in suffix.split('.'))
    return tuple(map(int, core.split('.'))), not suffix, prerelease


class LinkPlugins:
    def __init__(self, device, seed_installed):
        from .link_settings import ROOT
        self.device = device
        self.registry = RegistryFixture(device.directory)
        self.rev = uuid.uuid4().hex
        self.installing = None
        self.items = {}
        for path in sorted((ROOT / 'plugins').glob('*/manifest.json')):
            manifest = json.loads(path.read_text())
            plugin_id = manifest['id']
            self.items[plugin_id] = dict(id=plugin_id, name=manifest['name'], version=manifest['version'],
                source='builtin', removable=False, permissions=manifest.get('permissions', []),
                pages=[plugin_id + '.' + page['id'] for page in manifest.get('pages', [])])
        self.items['sim-local'] = dict(id='sim-local', name='Local fixture', version='1.0.0', source='local',
                                       removable=False, permissions=[], pages=[], stopped=True)
        if seed_installed:
            row = self.registry.current()[0]['sim-weather']
            self.activate(dict(row, version='1.0.0', commit='0' * 40, permissions=['network']))

    def activate(self, release):
        plugin_id = release['id']
        previous = self.items.get(plugin_id, {})
        page = plugin_id + '.main'
        self.items[plugin_id] = dict(select_fields(release, ('id', 'name', 'version', *CONSENT_KEYS)),
            source='registry', removable=True, autoUpdate=previous.get('autoUpdate', True), pages=[page])
        self.device.deck.pages[page] = dict(key=page, plugin=plugin_id, title=plugin_id, roles=[], navigable=False)
        settings = self.device.settings
        if plugin_id not in settings.schemas:
            settings.schemas[plugin_id] = dict(name=localized(release['name'], 'en'), fields={
                'refresh': dict(type='bool', label='Refresh automatically', default=True),
                'access_key': dict(type='text', label='Access key', default='', secret=True),
            })
            settings.local[plugin_id] = {}
            settings.revs[plugin_id] = uuid.uuid4().hex

    def newer(self, row):
        old = self.items.get(row['id'])
        return (old is not None and old['source'] == 'registry' and
                registry_version(row['version']) > registry_version(old['version']))

    def listing(self, language):
        from .link_settings import label
        releases, _, _ = self.registry.current()
        items = []
        for plugin_id, item in sorted(self.items.items()):
            public = select_fields(item, ('id', 'name', 'version', 'source', 'removable', 'autoUpdate', 'pages', 'permissions'))
            public['name'] = (localized(item['name'], language) if item['source'] == 'registry'
                              else label(plugin_id, item['name'], language))
            release = releases.get(plugin_id)
            if release and self.newer(release):
                public['update'] = dict(version=release['version'])
            items.append(public)
        return dict(rev=self.rev, items=items)

    def catalog_row(self, row, language):
        return dict(row, name=localized(row['name'], language), summary=localized(row['summary'], language),
                    installed=row['id'] in self.items, update=self.newer(row),
                    why={key: localized(words, language) for key, words in row['why'].items()})

    def catalog(self, query, language):
        query_flag(query, 'refresh')
        offset = max(0, min(256, int(query.get('offset', 0))))
        limit = max(1, min(50, int(query.get('limit', 50))))
        search, tag = query.get('query', '')[:128].casefold(), query.get('tag', '')[:40]
        releases, expired, error = self.registry.current()
        rows = []
        for release in releases.values():
            row = self.catalog_row(release, language)
            if search in ' '.join((row['id'], row['name'], row['summary'])).casefold() and (not tag or tag in row['tags']):
                rows.append(row)
        return dict(items=rows[offset:offset + limit], total=len(rows), offset=offset, configured=self.registry.configured,
                    refreshing=False, error=error, expired=expired)

    @staticmethod
    def consent(body):
        if 'consent' not in body:
            return None
        consent = body['consent']
        if not isinstance(consent, dict) or not all((wire_string(consent.get('repo'), 256, 1),
                wire_string(consent.get('tier'), 40, 1), wire_string(consent.get('commit'), 64))):
            raise Fault(400, 'invalid_args')
        permissions = consent.get('permissions')
        if not isinstance(permissions, list) or len(permissions) > 64 or not all(wire_string(key, 128) for key in permissions):
            raise Fault(400, 'invalid_args')
        return select_fields(consent, CONSENT_KEYS)

    @staticmethod
    def rejected(row):
        if not row:
            return 'plugin-unavailable'
        if row['revoked']:
            return 'revoked'
        if any(key.startswith('system.') for key in row['permissions']):
            return 'blocked'
        return None

    def changed(self):
        self.rev = uuid.uuid4().hex
        self.device.management_event('plugins', rev=self.rev)

    def install(self, plugin_id, body, language):
        consent = self.consent(body)
        if self.installing is not None:
            raise Fault(409, 'busy')
        releases, expired, error = self.registry.current()
        if not self.registry.configured or expired or error or self.device.video_or_casting():
            raise Fault(503, 'unavailable')
        release = releases.get(plugin_id)
        reason = self.rejected(release)
        if reason:
            raise Fault(422, 'plugin_rejected', reason=reason)
        old = self.items.get(plugin_id)
        if old and not self.newer(release):
            raise Fault(422, 'plugin_rejected', reason='not-newer')
        if not old and sum(item['removable'] for item in self.items.values()) >= self.device.settings.get('system', 'plugins.max_installed'):
            raise Fault(503, 'unavailable')
        offer = self.catalog_row(release, language)
        required = not old or old['repo'] != offer['repo'] or not set(offer['permissions']).issubset(old['permissions'])
        if required and consent is None:
            raise Fault(428, 'consent_required', offer=offer)
        if consent is not None and consent != select_fields(offer, CONSENT_KEYS):
            raise Fault(409, 'consent_mismatch', offer=offer)
        self.installing = plugin_id
        self.device.management_event('plugin', id=plugin_id, state='installing')

        def finish():
            try:
                current, expired, error = self.registry.current()
                row = current.get(plugin_id)
                failure = self.rejected(row) if self.registry.configured and not expired and not error else 'unavailable'
                if not failure and (row != release or self.device.video_or_casting()):
                    failure = 'unavailable'
                if failure:
                    self.device.management_event('plugin', id=plugin_id, state='failed', error=failure)
                else:
                    self.activate(release)
                    self.changed()
                    self.device.management_event('plugin', id=plugin_id, state='installed')
            finally:
                self.installing = None
        self.device.later(0.15, finish)
        return dict(state='installing')

    def mutate(self, method, plugin_id, data, language):
        if method == 'PUT' and type(data.get('on')) is not bool:
            raise Fault(400, 'invalid_args')
        if self.installing == plugin_id:
            raise Fault(409, 'busy')
        item = self.items.get(plugin_id)
        if not item or not item['removable']:
            raise Fault(409, 'not_removable')
        if method == 'DELETE':
            del self.items[plugin_id]
            for page in item['pages']:
                self.device.deck.pages.pop(page, None)
            settings = self.device.settings
            settings.schemas.pop(plugin_id)
            settings.local.pop(plugin_id)
            settings.revs[plugin_id] = 'removed'
            self.changed()
        elif item['autoUpdate'] != data['on']:
            item['autoUpdate'] = data['on']
            self.changed()
        return self.listing(language)


class LinkUpdates:
    def __init__(self, device):
        self.device = device
        self.status = dict(schema=1, phase='idle', channel='stable', current_version=device.apk['version'],
            current_code=device.apk['code'], configured=True, can_check=True, can_download=False, can_install=False,
            downloaded=0, size=0, components=[], inventory=dict(updater='read_only', modules=[dict(id='timesync', installed_code=1)]))
        self.generation = 0

    def sync_settings(self):
        settings = self.device.settings
        channel, enabled = (settings.get('system', key) for key in ('update.channel', 'update.enabled'))
        if channel == self.status['channel'] and enabled == self.status['configured']:
            return
        self.generation += 1
        for key in ('version', 'code', 'notes'):
            self.status.pop(key, None)
        self.status.update(channel=channel, configured=enabled, phase='idle' if enabled else 'unavailable',
                           can_check=enabled, can_download=False, can_install=False, downloaded=0, size=0)
        self.device.management_event('update')

    def request(self, download):
        status = self.status
        if not status['can_download' if download else 'can_check'] or (download and self.device.video_or_casting()):
            raise Fault(409, 'not_applicable')
        generation = self.generation
        status.update(phase='downloading' if download else 'checking', can_check=False, can_download=False, can_install=False)
        self.device.management_event('update')

        def finish():
            if generation != self.generation:
                return
            latest = 4 if status['channel'] == 'beta' else 3
            if download or status['size'] and status['downloaded'] == status['size']:
                status.update(phase='ready', downloaded=status['size'], can_install=True)
            elif status['current_code'] < latest:
                status.update(phase='available', can_download=True, version=f'1.0.{latest}', code=latest,
                              size=65536, notes='Simulator release notes')
            else:
                status['phase'] = 'up_to_date'
            status['can_check'] = True
            self.device.management_event('update')
        self.device.later(0.25, finish)

    def modules(self):
        return [dict(id=row['id'], version=str(row['installed_code'])) for row in self.status.get('inventory', {}).get('modules', [])
                if row.get('installed_code', 0) > 0]

    def diagnostics(self):
        status = self.status
        result = select_fields(status, ('schema', 'phase', 'channel', 'current_version', 'current_code', 'configured',
            'can_check', 'can_download', 'can_install', 'downloaded', 'size', 'version', 'code', 'error', 'blocked', 'silent_install'))
        result['components'] = []
        for row in status['components']:
            component = select_fields(row, ('id', 'code', 'state', 'installed_code', 'downloaded', 'size', 'result'))
            version = row['version']
            component['version'] = version if isinstance(version, str) and COMPONENT_VERSION.fullmatch(version) else ''
            result['components'].append(component)
        if 'inventory' in status:
            inventory = status['inventory']
            result['inventory'] = dict(updater=inventory['updater'], modules=[select_fields(row, ('id', 'installed_code'))
                                                                             for row in inventory['modules']])
        if 'result' in status:
            result['result'] = dict(select_fields(status['result'], ('kind', 'version', 'code')), message='', notes='')
        return result


def invalid_backup(part):
    return Fault(400, 'invalid_backup', problems=[dict(key=part, reason='format')])


class LinkBackups:
    def __init__(self, device):
        from .link_settings import ROOT
        self.device = device
        self.store = device.settings
        self.deck = device.deck
        self.zone_aliases = dict(line.split('\t') for line in (ROOT / 'shared/tzdata/links.tsv').read_text().splitlines())

    def eligible(self, scope, key, location):
        from .link_settings import DEVICE_ONLY, PLACE
        field = self.store.schemas.get(scope, {}).get('fields', {}).get(key)
        if not field or field.get('secret') or field.get('deviceOnly'):
            return False
        if scope == 'system':
            if key.startswith('location.'):
                return location and key in PLACE
            if key.startswith(('link.', 'onboarding.')) or key in DEVICE_ONLY:
                return False
        return not field.get('hidden') and field.get('level') != 'hidden'

    def configuration(self):
        return self.deck.config if self.deck.path.is_file() else None

    def export(self, location):
        plugins = self.device.plugins.items
        overrides = {scope: {key: value for key, value in local.items() if self.eligible(scope, key, location)}
                     for scope, local in self.store.local.items() if scope == 'system' or scope in plugins}
        system = overrides.pop('system')
        records = [select_fields(item, ('id', 'version', 'repo', 'commit')) for _, item in sorted(plugins.items())
                   if item['source'] == 'registry']
        return bounded(dict(format='thinkos-backup', version=1, model=self.device.model, api=PLUGIN_API,
            settings=dict(system=system, plugins={scope: fields for scope, fields in overrides.items() if fields}),
            deck=self.configuration(), plugins=records), BACKUP_BYTES)

    def scopes(self, backup):
        if (not isinstance(backup, dict) or backup.get('format') != 'thinkos-backup' or
                type(backup.get('version')) is not int or backup['version'] != 1 or not wire_string(backup.get('model'), 128) or
                type(backup.get('api')) is not int or backup['api'] < 0):
            raise invalid_backup('backup')
        settings = backup.get('settings')
        if not isinstance(settings, dict) or not all(isinstance(settings.get(key), dict) for key in ('system', 'plugins')):
            raise invalid_backup('settings')
        scopes = {'system': settings['system']}
        for scope, values in sorted(settings['plugins'].items()):
            if scope == 'system' or not PLUGIN_ID.fullmatch(scope) or not isinstance(values, dict):
                raise invalid_backup('settings.plugins')
            scopes[scope] = values
        if sum(map(len, scopes.values())) > 8192 or any(not wire_string(key, 128) for values in scopes.values() for key in values):
            raise invalid_backup('settings.key')
        return scopes

    def plugin_plan(self, records):
        if not isinstance(records, list) or len(records) > 256:
            raise invalid_backup('plugins')
        installed, missing, seen = [], [], set()
        plugins = self.device.plugins
        releases, expired, error = plugins.registry.current()
        for row in records:
            if (not isinstance(row, dict) or not isinstance(row.get('id'), str) or not PLUGIN_ID.fullmatch(row['id']) or
                    row['id'] in seen or not all(wire_string(row.get(key), limit) for key, limit in
                                                 (('version', 64), ('repo', 256), ('commit', 64)))):
                raise invalid_backup('plugins')
            plugin_id = row['id']
            seen.add(plugin_id)
            if plugin_id in plugins.items:
                installed.append(plugin_id)
            else:
                offer = not expired and not error and plugins.rejected(releases.get(plugin_id)) is None
                missing.append(dict(id=plugin_id, version=row['version'], offer=offer))
        return dict(installed=installed, missing=missing)

    def scope_plan(self, scope, supplied):
        from .link_settings import PLACE
        values = supplied.copy()
        schema = self.store.schemas.get(scope, {})
        fields = schema.get('fields', {})
        issues = []
        with_place = scope == 'system' and not PLACE.isdisjoint(values)
        if with_place:
            for key in PLACE:
                values.setdefault(key, 'manual' if key == 'location.mode' else fields[key]['default'])
            for key in ('location.name', 'location.timezone'):
                if isinstance(values[key], str):
                    values[key] = values[key].strip()
        for key, value in sorted(values.items()):
            if scope != 'system' and scope not in self.device.plugins.items:
                reason = 'not_installed'
            elif key in schema.get('related', []):
                reason = 'scope'
            elif not self.eligible(scope, key, True):
                reason = 'unknown'
            elif (key == 'location.name' and with_place and isinstance(value, str) and
                  (len(value.encode('utf-16-le')) > 320 or any(char < ' ' for char in value))):
                reason = 'choice'
            elif fields[key]['type'] == 'text' and isinstance(value, str) and any(char < ' ' and char != '\t' for char in value):
                reason = 'format'
            else:
                try:
                    field = fields[key]
                    if isinstance(value, str) and field.get('source') == 'timezone':
                        value = self.zone_aliases.get(value, value)
                    if isinstance(value, str) and field.get('source') == 'region':
                        value = value.upper()
                    self.store.validate(key, field, value, with_place and key in PLACE)
                    values[key] = value
                    continue
                except Fault as fault:
                    reason = fault.fields['fields'][0]['reason']
                except OverflowError:
                    reason = 'range'
            issues.append(dict(scope=scope, key=key, reason=reason))
        if not issues:
            for low, high in schema.get('constraints', []):
                if low not in values and high not in values:
                    continue
                first, second = (values.get(key, self.store.get(scope, key)) for key in (low, high))
                if first == second or (fields[low]['type'] == 'number' and first > second):
                    issues.extend(dict(scope=scope, key=key, reason='constraint') for key in (low, high))
            if scope == 'system' and values.get('cast.miracast') is True and not self.store.get(scope, 'cast.miracast'):
                issues.append(dict(scope=scope, key='cast.miracast', reason='module'))
        if issues:
            return [], issues
        changes = [dict(scope=scope, key=key, **{'from': self.store.get(scope, key), 'to': value})
                   for key, value in sorted(values.items()) if self.store.get(scope, key) != value]
        return changes, []

    def deck_plan(self, backup):
        config = backup.get('deck')
        problems = []
        if config is not None:
            try:
                self.deck.shape(config)
            except Fault as fault:
                if 'problems' not in fault.fields:
                    raise invalid_backup('deck') from fault
                return dict(change=False, problems=fault.fields['problems'])
            roles = config.get('roles', {})
            hidden = config.get('hidden', [])
            for key in dict.fromkeys(config.get('order', []) + hidden + list(roles.values())):
                page = self.deck.pages.get(key)
                if page is None:
                    reason = 'unknown_page'
                elif not page['navigable']:
                    reason = 'not_navigable'
                elif any(target == key and role not in page['roles'] for role, target in roles.items()):
                    reason = 'role_not_declared'
                else:
                    continue
                problems.append(dict(key=key, reason=reason))
            home = roles.get('home', self.deck.defaults['roles']['home'])
            if home in hidden:
                problems.append(dict(key=home, reason='home_hidden'))
        return dict(change='deck' in backup and not problems and config != self.configuration(), problems=problems)

    def restore(self, body, apply, language):
        backup = body.get('backup') if apply else body
        if apply and not isinstance(body.get('planId'), str):
            raise invalid_backup('planId')
        scopes = self.scopes(backup)
        plugins = self.plugin_plan(backup.get('plugins'))
        changes, rejected, writes = [], [], {}
        for scope, values in scopes.items():
            accepted, issues = self.scope_plan(scope, values)
            changes.extend(accepted)
            rejected.extend(issues)
            if accepted:
                writes[scope] = {change['key']: change['to'] for change in accepted}
        if len(changes) > 8192 or len(rejected) > 8192:
            raise invalid_backup('settings')
        result = dict(settings=dict(changes=changes, rejected=rejected), deck=self.deck_plan(backup), plugins=plugins)
        digest = hashlib.sha256(json_bytes([backup, result, self.store.revs, self.deck.rev])).hexdigest()
        if not apply:
            return bounded(dict(result, planId=digest), BACKUP_BYTES)
        if digest != body['planId']:
            raise Fault(409, 'plan_changed')
        change_deck = result['deck']['change']
        result.pop('plugins')
        result['applied'] = dict(scopes=list(writes), deck=change_deck)
        bounded(result, BACKUP_BYTES)
        if change_deck:
            config = backup['deck']
            self.deck.route('DELETE' if config is None else 'PUT', {'If-Match': '"' + self.deck.rev + '"'}, config, language)
        for scope, values in writes.items():
            local = self.store.local[scope].copy()
            for key, value in values.items():
                if value == self.store.schemas[scope]['fields'][key]['default']:
                    local.pop(key, None)
                else:
                    local[key] = value
            self.store.local[scope] = local
            self.store.changed(scope)
            if scope == 'system':
                for plugin_id, schema in self.store.schemas.items():
                    if not values.keys().isdisjoint(schema.get('related', [])):
                        self.store.changed(plugin_id)
                self.device.updates.sync_settings()
        return result


class Device:
    def __init__(self, name, directory, *, profile=0, management_features=MANAGEMENT_FEATURES):
        self.id, self.name, self.directory = uuid.uuid4().hex, name, directory
        self.model = 'sim-fixed-display' if profile % 2 else 'starfire'
        code = 3 - profile % 3
        self.apk = dict(version=f'1.0.{code}', code=code)
        self.management_features = tuple(key for key in MANAGEMENT_FEATURES if key in management_features)
        from .link_media import MediaStore
        self.files = MediaStore(self)
        from .link_settings import LinkSettings
        self.settings = LinkSettings(self)
        if self.model == 'sim-fixed-display':
            del self.settings.schemas['system']['fields']['display.orientation']
        from .link_deck import LinkDeck
        self.deck = LinkDeck(self)
        self.rotate_certificate()
        self.cv = threading.Condition()
        self.clients, self.tickets, self.peers = {}, {}, {}
        self.deadline = self.locked = self.failures = 0
        self.attempt = self.secret = None
        self.enabled = True
        self.state = dict(rev=1,attention='AWAKE',mode='day',theme='DARK',page='clock.face',volume={'level':0,'muted':True},
                          brightness={'level':65},media=dict(state='paused',kind='audio',title='模拟曲目 1',artist='ThinkOS',album='',artRev=None,
                          positionMs=0,durationMs=180000,live=False,queueIndex=1,queueLength=3),clients={'connected':0},storage=self.files.space())
        self.casting = False
        self.crashes = []
        self.timers = set()
        self.pending_events, self.last_events = {}, {}
        self.plugins = LinkPlugins(self, seed_installed=profile % 2 == 0)
        self.updates = LinkUpdates(self)
        self.backups = LinkBackups(self)

    def video_or_casting(self):
        media = self.state.get('media') or {}
        return self.casting or (media.get('kind') == 'video' and media.get('state') == 'playing')

    def later(self, delay, action):
        def run():
            with self.cv:
                if timer in self.timers:
                    self.timers.remove(timer)
                    action()
        timer = threading.Timer(delay, run)
        timer.daemon = True
        self.timers.add(timer)
        timer.start()

    def management_event(self, kind, **fields):
        if ('plugins' if kind == 'plugin' else kind) not in self.management_features:
            return
        key = kind, fields.get('id')
        if key in self.pending_events:
            self.pending_events[key].append(fields)
            return
        interval = 0.5 if kind == 'plugin' else 1
        queue = deque([fields], maxlen=2 if kind == 'plugin' else 1)
        self.pending_events[key] = queue

        def publish():
            self.last_events[key] = time.monotonic()
            self.files.deliver(kind, queue.popleft())
            if queue:
                self.later(interval, publish)
            else:
                del self.pending_events[key]
        delay = max(0.25, self.last_events.get(key, 0) + interval - time.monotonic())
        self.later(delay, publish)

    def diagnostics(self, port, logs):
        overrides = {}
        for scope, local in self.settings.local.items():
            fields = self.settings.schemas[scope]['fields']
            overrides[scope] = sorted(key for key in local if key in fields and not fields[key].get('secret'))
        system = overrides.pop('system')
        plugins = []
        for _, item in sorted(self.plugins.items.items()):
            row = select_fields(item, ('id', 'version', 'source'))
            row['state'] = 'stopped' if item.get('stopped') else 'running'
            if item.get('error'):
                row.update(state='error', error='plugin_error')
            plugins.append(row)
        status = self.updates.diagnostics()
        zone = self.settings.get('system', 'location.timezone')
        result = dict(generatedAt=int(time.time() * 1000), app=dict(self.apk, api=PLUGIN_API),
            device=dict(model=self.model, sdk=27, abi='armeabi-v7a', locale='zh-Hans',
                        timezone=dict(thinkos=zone if zone in self.settings.zones else 'UTC', android='UTC')),
            modules=self.updates.modules(), link=dict(enabled=self.enabled, port=port, clients=len(self.clients)), plugins=plugins,
            overrides=dict(system=system, plugins={scope: keys for scope, keys in overrides.items() if keys}),
            crashes=dict(count=len(self.crashes), last=dict(at=max(row['at'] for row in self.crashes), type='uncaught') if self.crashes else None),
            storage=self.files.space(), update=status)
        if logs:
            result['logs'] = self.files.log[-500:]
        return bounded(result, DIAGNOSTICS_BYTES)

    def management(self, method, route, query, data, language, port):
        if route == 'plugins':
            return 200, self.plugins.listing(language)
        if route == 'plugins/catalog':
            return 200, self.plugins.catalog(query, language)
        if route.startswith('plugins/'):
            plugin_id = route.split('/')[1]
            if method == 'POST':
                return 202, self.plugins.install(plugin_id, data, language)
            return 200, self.plugins.mutate(method, plugin_id, data, language)
        if route == 'update':
            return 200, self.updates.status
        if route.startswith('update/'):
            self.updates.request(route == 'update/download')
            return 202, {}
        if route == 'diagnostics':
            return 200, self.diagnostics(port, query_flag(query, 'logs'))
        if route == 'backup':
            return 200, self.backups.export(query_flag(query, 'location'))
        return 200, self.backups.restore(data, route == 'restore', language)

    def rotate_certificate(self):
        key, cert = self.directory / 'local.key', self.directory / 'local.crt'
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-days','2',
                        '-subj', '/CN=ThinkOS '+self.id[:8], '-keyout', str(key), '-out',str(cert)], check=True, capture_output=True)
        self.fp = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).digest()
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(cert, key)

    def clear(self):
        self.attempt = self.secret = None
        self.deadline = 0
        self.cv.notify_all()

    def local(self, action, authority):
        with self.cv:
            if action == 'open':
                self.check_lock(); self.clear(); self.enabled = True
                self.secret, self.deadline = secrets.token_bytes(16), time.monotonic()+120
            elif action == 'approve' and self.attempt and self.attempt.get('code'):
                self.attempt['approved'] = True; self.cv.notify_all()
            elif action == 'reject' and self.attempt:
                self.attempt['denied'] = True; self.clear(); self.fail()
            elif action == 'close': self.clear()
            elif action not in ('display','approve','reject'): raise ValueError('unknown local action')
            if self.deadline <= time.monotonic(): return {'open':False}
            query = urllib.parse.urlencode(dict(v='1',id=self.id,a=authority,fp=encode(self.fp),s=encode(self.secret)))
            return {'open':True,'qr':'thinkos-link://pair?'+query,'code':self.attempt.get('code') if self.attempt else None}

    def check_lock(self):
        if self.locked > time.monotonic(): raise Fault(423,'locked',retryAfterMs=int((self.locked-time.monotonic())*1000))
        if self.locked: self.failures = self.locked = 0

    def fail(self):
        self.failures += 1
        if self.failures >= 5: self.locked = time.monotonic()+600; self.clear(); self.check_lock()
        raise Fault(403,'pairing_rejected')

    def grant(self, client):
        cid = client['clientId']
        if cid not in self.clients and len(self.clients)>=8: raise Fault(409,'too_many_clients')
        token = encode(secrets.token_bytes(32))
        now = int(time.time()*1000)
        self.revoke(cid)
        self.clients[cid] = {**{k:client[k] for k in ('clientId','name','platform')},'role':'owner','createdAt':now,'lastSeenAt':now,
                            'digest':hashlib.sha256(token.encode()).digest()}
        self.clear(); self.failures = 0
        return dict(deviceId=self.id,name=self.name,token=token,role='owner')

    def revoke(self, cid):
        self.clients.pop(cid,None)
        self.tickets = {key: ticket for key, ticket in self.tickets.items() if ticket.client_id != cid}
        for peer in list(self.peers.get(cid,())): peer.close_ws(4001)

    def pair(self, route, data):
        self.check_lock()
        if self.deadline <= time.monotonic(): raise Fault(409,'pairing_closed')
        if route in ('qr','sas/start'):
            cid = data['clientId']
            if str(uuid.UUID(cid))!=cid or data['platform'] not in ('android','ios','macos','windows','linux') or not (0<len(data['name'].encode())<=64) or not data['name'].isprintable(): raise ValueError('client')
            if self.attempt: raise Fault(409,'pairing_busy')
            if route == 'qr':
                if not hmac.compare_digest(self.secret,decode(data['secret'],16)): self.fail()
                return self.grant(data)
            self.attempt = dict(id=secrets.token_urlsafe(16),nd=secrets.token_bytes(32),commit=decode(data['commit'],32),client=data)
            return dict(pairingId=self.attempt['id'],nd=encode(self.attempt['nd']))
        attempt = self.attempt
        if not attempt or attempt['id']!=data['pairingId']: raise Fault(409,'pairing_closed')
        if route == 'sas/reveal':
            if 'code' in attempt: raise Fault(409,'pairing_busy')
            nonce = decode(data['nc'],32)
            if not hmac.compare_digest(hashlib.sha256(b'thinkos-link/sas-commit/v1'+nonce).digest(),attempt['commit']):
                self.attempt=None; self.fail()
            digest = hashlib.sha256(b'thinkos-link/sas/v1'+self.fp+attempt['client']['clientId'].encode()+nonce+attempt['nd']).digest()
            attempt['code']=f'{int.from_bytes(digest[:4],"big")%1000000:06d}'
            return {}
        if route == 'sas/cancel':
            attempt['denied']=True; self.clear()
            try: self.fail()
            except Fault as error:
                if error.status==423: raise
            return {}
        if route != 'sas/confirm': raise Fault(404,'not_found')
        if 'code' not in attempt or attempt.get('waiting'): raise Fault(409,'pairing_busy')
        attempt['waiting']=True
        remaining = min(60,self.deadline-time.monotonic())
        if not self.cv.wait_for(lambda: attempt.get('approved') or self.attempt is not attempt,timeout=remaining):
            self.clear(); raise Fault(408,'pairing_timeout')
        if attempt.get('denied'): raise Fault(403,'pairing_rejected')
        if self.attempt is not attempt: raise Fault(409,'pairing_closed')
        return self.grant(attempt['client'])

    def patch(self, **parts):
        self.state.update(parts); self.state['rev']+=1
        for group in list(self.peers.values()):
            for peer in list(group): peer.send_event(dict(type='patch',rev=self.state['rev'],changed=parts))


class Handler(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.1'
    def setup(self):
        self.request.settimeout(6)
        self.request=self.server.device.tls.wrap_socket(self.request,server_side=True)
        self.send_lock=threading.Lock()
        super().setup()
        with self.server.connection_lock:
            self.server.connections.add(self.connection)
            self.server.tls_handshakes += 1

    def finish(self):
        try: super().finish()
        finally:
            with self.server.connection_lock: self.server.connections.discard(self.connection)
            self.connection.close()
    def log_message(self,*args): pass
    def respond(self,status,data):
        raw=json.dumps(data,ensure_ascii=False,separators=(',',':')).encode() if data is not None else b''
        self.send_response(status); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(raw)))
        if self.close_connection: self.send_header('Connection', 'close')
        if self.language: self.send_header('Content-Language',self.language)
        self.end_headers()
        if raw: self.wfile.write(raw)
    def route(self):
        device=self.server.device
        self.language=None
        try:
            target=urllib.parse.urlsplit(self.path)
            parts = [url_component(part) for part in target.path.removeprefix(LINK_PREFIX).split('/')]
            if any('/' in part for part in parts): raise Fault(400, 'bad_request')
            route = '/'.join(parts)
            feature = management_feature(self.command, route)
            restore = self.command == 'POST' and target.path in (LINK_PREFIX + 'restore', LINK_PREFIX + 'restore/preview')
            chunk=self.command=='PUT' and route.startswith('transfers/')
            size=int(self.headers.get('Content-Length','0'))
            maximum = BACKUP_BYTES if restore else 65536
            if not 0 <= size <= (4 << 20 if chunk else maximum):
                self.close_connection = True
                raise Fault(413, 'too_large')
            raw=self.rfile.read(size) if size else b''
            data = raw if chunk else {}
            if raw and not chunk and not feature:
                data = json.loads(raw)
            if not chunk and not isinstance(data,dict): raise ValueError('object')
            if not device.enabled or self.server.endpoint.server is not self.server:
                self.close_connection=True
                return
            if not target.path.startswith(LINK_PREFIX): raise Fault(404,'not_found')
            if route=='events' and self.command=='GET': return self.events(device,link_query(target.query).get('ticket',''))
            with device.cv:
                identity=dict(deviceId=device.id,name=device.name,model=device.model,apk=device.apk,api=27)
                if route=='hello' and self.command=='GET': return self.respond(200,dict(**identity,proto=LINK_VERSION,protoMin=LINK_VERSION,pairing={'open':device.deadline>time.monotonic(),'methods':['qr','sas']}))
                if route.startswith('pair/') and self.command=='POST':
                    self.version(); return self.respond(200,device.pair(route[5:],data))
                bearer=self.headers.get('Authorization','')
                digest=hashlib.sha256(bearer.removeprefix('Bearer ').encode()).digest()
                client=next((v for v in device.clients.values() if bearer.startswith('Bearer ') and hmac.compare_digest(v['digest'],digest)),None)
                if not client: raise Fault(401,'unauthorized')
                request_version = self.version()
                cid=client['clientId']; client['lastSeenAt']=int(time.time()*1000)
                from .link_media import COMMANDS as file_commands
                if self.command == 'GET' and route == 'device':
                    features = ['pair.qr', 'pair.sas', 'events', 'commands', 'transfer', 'library', 'albums', 'storage',
                                'settings', 'location', 'deck', *device.management_features]
                    return self.respond(200, dict(**identity, screen=dict(w=800, h=1280, dpi=160),
                        modules=device.updates.modules(), features=features, commands=list(COMMANDS + file_commands)))
                if feature:
                    if client['role'] != 'owner': raise Fault(403, 'forbidden')
                    if feature not in device.management_features: raise Fault(404, 'not_found')
                    from .contracts import loads
                    from .link_settings import language
                    self.language = language(self.headers.get('Accept-Language'))
                    query = link_query(target.query)
                    if len(query) > 16: raise Fault(400, 'bad_request')
                    try:
                        data = loads(raw) if raw else {}
                        if not isinstance(data, dict): raise ValueError('object')
                        json_bytes(data)
                    except (ValueError, RecursionError) as error:
                        if restore: raise invalid_backup('json') from error
                        raise Fault(400, 'invalid_args' if feature == 'plugins' else 'bad_request') from error
                    return self.respond(*device.management(self.command, route, query, data, self.language, self.server.server_port))
                if route == 'deck':
                    if client['role'] != 'owner': raise Fault(403,'forbidden')
                    from .link_settings import language
                    self.language = language(self.headers.get('Accept-Language'))
                    return self.respond(200, device.deck.route(self.command, self.headers, data, self.language))
                if route.split('/')[0] in ('settings','location','choices'):
                    if client['role']!='owner': raise Fault(403,'forbidden')
                    from .link_settings import language
                    self.language=language(self.headers.get('Accept-Language'))
                    result = device.settings.route(self.command,route,self.headers,data,cid,self.language)
                    if self.command != 'GET': device.updates.sync_settings()
                    return self.respond(200,result)
                if route.split('/')[0] in ('transfers','library','storage','screenshot','albums','logs'):
                    if client['role']!='owner': raise Fault(403,'forbidden')
                    try:
                        reply=device.files.route(self,route,link_query(target.query),cid,data)
                    except FileNotFoundError:
                        raise Fault(404, 'not_found')
                    except PermissionError:
                        raise Fault(403, 'forbidden')
                    except OSError:
                        raise Fault(500, 'internal')
                    if reply is not None: self.respond(*reply)
                    return
                if self.command=='GET' and route=='state': return self.respond(200,device.state)
                if self.command=='GET' and route=='media/art': raise Fault(404,'not_found')
                if self.command=='GET' and route=='clients': return self.respond(200,{'clients':[{**{key:value for key,value in row.items() if key!='digest'},'self':cid==row['clientId']} for row in device.clients.values()]})
                if self.command=='DELETE' and route.startswith('clients/'):
                    target_id=cid if route=='clients/self' else route[8:]
                    if target_id not in device.clients: raise Fault(404,'not_found')
                    device.revoke(target_id); self.respond(204,None)
                    if not device.clients:
                        device.enabled=False; device.clear(); self.close_connection=True
                        self.server.endpoint.close(shutdown=False)
                    return
                if self.command=='POST' and route=='events/ticket':
                    now = time.monotonic()
                    device.tickets = {key: ticket for key, ticket in device.tickets.items() if ticket.expires > now}
                    if len(device.tickets)>=32: raise Fault(429,'rate_limited')
                    ticket = secrets.token_urlsafe(32)
                    device.tickets[ticket] = EventTicket(cid, request_version, now + 30)
                    return self.respond(200,dict(ticket=ticket,expiresInMs=30000))
                if self.command=='POST' and route=='commands':
                    if not device.files.command(data['target'],data['args'],cid): self.command_media(device,data)
                    return self.respond(200,{'ok':True})
                raise Fault(404,'not_found')
        except Fault as error: self.respond(error.status,dict(error=dict(code=error.code,message=error.code.replace('_',' '),**error.fields)))
        except (ValueError,TypeError,KeyError): self.respond(400,dict(error=dict(code='bad_request',message='invalid data')))
    do_GET=do_POST=do_PUT=do_DELETE=do_PATCH=route

    def version(self):
        if self.headers.get('X-Link-Proto') != str(LINK_VERSION):
            raise Fault(400, 'proto_unsupported', min=LINK_VERSION, max=LINK_VERSION)
        return LINK_VERSION

    def command_media(self,device,data):
        target,args=data['target'],data['args']; media=device.state['media'].copy()
        if target not in COMMANDS: raise Fault(404,'unknown_target')
        required={'media.seek':'positionMs','media.volume':'level'}.get(target)
        if not isinstance(args,dict) or set(args)!=({required} if required else set()): raise Fault(400,'invalid_args')
        if required and (type(args[required]) is not int or args[required]<0): raise Fault(400,'invalid_args')
        if target=='device.identify': return
        if target=='media.volume':
            level = args['level']
            if level > 100: raise Fault(400, 'invalid_args')
            max_index = 15
            index = (level * max_index + 50) // 100
            percent = (index * 100 + max_index // 2) // max_index
            volume = {'level': percent, 'muted': index == 0}
            if volume != device.state['volume']:
                device.patch(volume=volume)
            return
        if target in ('media.next','media.prev'):
            media['queueIndex']=(media['queueIndex']-1+(1 if target=='media.next' else -1))%3+1
            media['title']=f"模拟曲目 {media['queueIndex']}"; media['positionMs']=0
        elif target=='media.seek': media['positionMs']=min(args['positionMs'],media['durationMs'])
        else: media['state']='playing' if target=='media.play' or (target=='media.toggle' and media['state']!='playing') else 'paused'
        device.patch(media=media)

    def send_frame(self,opcode,payload):
        size=len(payload)
        prefix=bytes([0x80|opcode,size]) if size<126 else bytes([0x80|opcode,126])+struct.pack('!H',size)
        with self.send_lock: self.connection.sendall(prefix+payload)
    def send_event(self,data):
        try: self.send_frame(1,json.dumps(data,separators=(',',':')).encode())
        except OSError: pass
    def close_ws(self,code):
        try: self.send_frame(8,struct.pack('!H',code)); self.connection.shutdown(socket.SHUT_RDWR)
        except OSError: pass

    def events(self,device,ticket):
        with device.cv:
            entry=device.tickets.pop(ticket,None)
            if not entry or entry.version != LINK_VERSION or entry.expires <= time.monotonic() or entry.client_id not in device.clients:
                raise Fault(401, 'unauthorized')
            key=self.headers.get('Sec-WebSocket-Key','')
            if len(base64.b64decode(key,validate=True))!=16 or self.headers.get('Upgrade','').lower()!='websocket': raise Fault(400,'bad_request')
            group=device.peers.setdefault(entry.client_id,set())
            if len(group)>=4: raise Fault(429,'rate_limited')
            accept=base64.b64encode(hashlib.sha1((key+'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').encode()).digest()).decode()
            self.send_response(101); self.send_header('Upgrade','websocket'); self.send_header('Connection','Upgrade'); self.send_header('Sec-WebSocket-Accept',accept); self.end_headers()
            group.add(self); self.close_connection=True
            device.state['clients']={'connected':sum(bool(peers) for peers in device.peers.values())}; device.state['rev']+=1
            self.send_event(dict(type='state',rev=device.state['rev'],state=device.state))
        stop=threading.Event(); pong=[time.monotonic()]
        def heartbeat():
            while not stop.wait(20):
                if time.monotonic()-pong[0]>40: self.close_ws(4000); return
                self.send_event({'type':'ping'})
        timer=threading.Thread(target=heartbeat,daemon=True); timer.start(); self.connection.settimeout(42)
        try:
            while True:
                prefix=self.rfile.read(2)
                if len(prefix)!=2: break
                first,second=prefix; size=second&127
                if first not in (0x81,0x88,0x89,0x8a) or not second&128: break
                if size==126: size=struct.unpack('!H',self.rfile.read(2))[0]
                elif size==127: size=struct.unpack('!Q',self.rfile.read(8))[0]
                if size>65536 or (first!=0x81 and size>125): break
                mask=self.rfile.read(4); payload=self.rfile.read(size)
                if len(mask)!=4 or len(payload)!=size: break
                data=bytes(value^mask[index%4] for index,value in enumerate(payload))
                if first==0x88: self.close_ws(1000); break
                if first==0x89: self.send_frame(10,data)
                if first==0x81 and json.loads(data).get('type')=='pong': pong[0]=time.monotonic()
        except (OSError,ValueError,struct.error): pass
        finally:
            stop.set()
            with device.cv:
                group.discard(self)
                device.patch(clients={'connected':sum(bool(peers) for peers in device.peers.values())})


COMMANDS=('device.identify','media.toggle','media.play','media.pause','media.next','media.prev','media.seek','media.volume')


class Server(ThreadingHTTPServer):
    def __init__(self, address, handler):
        self.connections = set()
        self.tls_handshakes = 0
        self.connection_lock = threading.Lock()
        super().__init__(address, handler)

    def server_close(self):
        super().server_close()
        with self.connection_lock:
            for connection in self.connections:
                try: connection.shutdown(socket.SHUT_RDWR)
                except OSError: pass
    def verify_request(self,request,address):
        peer=ipaddress.ip_address(address[0]); return self.device.enabled and (peer.is_private or peer.is_loopback)
    def handle_error(self,request,address): pass


class IPv6Server(Server):
    address_family = socket.AF_INET6


class Endpoint:
    def __init__(self, device, host, port, announce):
        self.device, self.host, self.port = device, host, port
        self.announce = announce
        self.server = self.advertiser = None
        self.start()

    def start(self):
        if self.server: return
        server_type = IPv6Server if ':' in self.host else Server
        self.server = server_type((self.host,self.port),Handler)
        self.server.device, self.server.endpoint = self.device, self
        self.port = self.server.server_port
        self.device.enabled = True
        threading.Thread(target=self.server.serve_forever,args=(.05,),daemon=True).start()
        if self.announce:
            self.advertiser = subprocess.Popen([self.announce,'-R',self.device.name,'_thinkos-link._tcp','local',str(self.port),
                'v=1','id='+self.device.id[:16],'name='+self.device.name,'fp='+self.device.fp.hex()[:16],'m='+self.device.model],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)

    def disconnect(self):
        with self.device.cv:
            self.device.tickets.clear()
            for group in list(self.device.peers.values()):
                for peer in list(group): peer.close_ws(1001)

    def close(self, *, shutdown=True):
        with self.device.cv:
            self.device.enabled = False
            self.device.clear()
            self.disconnect()
            if shutdown:
                for timer in self.device.timers: timer.cancel()
                self.device.timers.clear()
                self.device.pending_events.clear()
            if self.advertiser:
                self.advertiser.terminate(); self.advertiser.wait(timeout=5); self.advertiser=None
            if self.server:
                server,self.server=self.server,None
                server.shutdown(); server.server_close()

    def local(self, action):
        with self.device.cv:
            if action == 'handshakes':
                if self.server is None:
                    return {'count': 0}
                with self.server.connection_lock:
                    return {'count': self.server.tls_handshakes}
            if action=='off': self.close(shutdown=False); return {'enabled':False}
            if action=='disconnect': self.disconnect(); return {'disconnected':True}
            if action=='rotate':
                self.close(shutdown=False); self.device.rotate_certificate(); self.start()
                return {'deviceId':self.device.id,'port':self.port,'fp':self.device.fp.hex()}
            if action=='move':
                if not ipaddress.ip_address(self.host).is_loopback: raise ValueError('move is a loopback fixture')
                self.close(shutdown=False); self.host='::1' if self.host=='127.0.0.1' else '127.0.0.1'; self.port=0; self.start()
                return {'host':self.host,'port':self.port}
            if action=='open': self.start()
            host='['+self.host+']' if ':' in self.host else self.host
            return self.device.local(action,f'{host}:{self.port}')


def serve_link(count,host,port,announce):
    if not 1<=count<=8 or not 0<=port<=65535-count+1 or not ipaddress.ip_address(host).is_private: raise ValueError('invalid simulator address or count')
    endpoints=[]
    executable=shutil.which('dns-sd') if announce else None
    if announce and executable is None: raise ValueError('dns-sd unavailable')
    def output(data): print(json.dumps(data,ensure_ascii=False),flush=True)
    with tempfile.TemporaryDirectory(prefix='thinkos-link-sim-') as temp:
        try:
            for index in range(count):
                directory=Path(temp)/str(index); directory.mkdir()
                device=Device('ThinkOS 模拟器 '+str(index+1),directory,profile=index)
                endpoints.append(Endpoint(device,host,port+index if port else 0,executable))
            output({'devices':[{'index':i,'deviceId':ep.device.id,'name':ep.device.name,'port':ep.port,'fp':ep.device.fp.hex()} for i,ep in enumerate(endpoints)]})
            for line in sys.stdin:
                args=line.strip().split()
                if args==['quit']: break
                try:
                    if len(args)!=2 or not 0<=int(args[0])<count: raise ValueError('expected index and local action')
                    output(endpoints[int(args[0])].local(args[1]))
                except (Fault,ValueError) as error: output({'error':str(error)})
        finally:
            for endpoint in endpoints: endpoint.close()
