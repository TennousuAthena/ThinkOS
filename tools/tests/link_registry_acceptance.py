"""Assertions against an actual paired Link peer, the live Hub VM and a signed REG-2b LAN origin."""
import copy
import json
import time

from link_registry_prepare import need
from registry_fixture_origin import decoded

OFFER = ('repo', 'commit', 'tier', 'permissions')


def four(row):
    return {key: row[key] for key in OFFER}


def consent_cases(offer):
    yield 'missing', {}, 428, 'consent_required'
    for key in OFFER:
        partial = dict(offer)
        del partial[key]
        yield 'absent_' + key, {'consent': partial}, 400, 'invalid_args'
        changed = copy.deepcopy(offer)
        if key == 'commit':
            changed[key] = ('a' if offer[key][0] != 'a' else 'b') + offer[key][1:]
        elif key == 'tier':
            changed[key] = 'community' if offer[key] == 'reviewed' else 'reviewed'
        elif key == 'permissions':
            changed[key][0] += 'x'
        else:
            changed[key] += 'x'
        yield 'different_' + key, {'consent': changed}, 409, 'consent_mismatch'


def lua_json(value):
    if isinstance(value, dict):
        return {key: lua_json(item) for key, item in value.items() if item is not None}
    if isinstance(value, list):
        return [lua_json(item) for item in value]
    return value


class Acceptance:
    def __init__(self, peer, witness, origin, offline, report):
        self.peer, self.witness, self.origin, self.offline, self.report = peer, witness, origin, offline, report
        self.material = origin.material
        self.ident = self.material.ident
        self.route = 'plugins/' + self.ident
        self.blocked = False

    def request(self, method, route, expected=200, body=None, query=None):
        result = self.peer.call('request', method=method, route=route, body=body, query=query,
                                language=self.language, offline=self.blocked)
        need(result['status'] == expected, f'{method} {route.replace(self.ident, "fixture")} expected {expected}, received {result["status"]}')
        return result['data']

    def events(self):
        events = self.peer.call('events')
        need(events['open'] and events['deck'] == self.baseline_events, 'Event observation dropped or deck event emitted')
        need('failed' not in events['progress'], 'A remote plugin job failed after admission')
        return events

    def unchanged(self):
        state = self.witness.command('snapshot')
        need(state['armed'] and state['pid'] == self.pid and state['focused'] and state['page'] == self.page and
             state['consents'] == state['focusLosses'] == state['pageChanges'] == 0,
             'Native consent, focus loss, page transition or process change observed')
        need(self.request('GET', 'deck') == self.deck and self.request('GET', 'state')['page'] == self.link_page,
             'Link layout, revision, role, eligible page or current page changed')
        self.events()
        return state

    def payload_hits(self):
        server = self.origin.server
        with server.hit_lock:
            return {name: count for name, count in server.hits.items() if '/registry/files/' in name or '/blobs/' in name}

    def catalog(self, *, refresh=False):
        return self.request('GET', 'plugins/catalog', query={'refresh': '1'} if refresh else None)

    def item(self, listing):
        rows = [row for row in listing['items'] if row['id'] == self.ident]
        need(len(rows) <= 1, 'Duplicate installed fixture')
        return rows[0] if rows else None

    def projection(self, catalog, version=None):
        link = self.request('GET', 'plugins')
        hub = self.witness.hub()
        need(not hub.get('fault') and lua_json(catalog) == lua_json(hub['catalog']), 'Same-language public Lua and Link catalogs differ')
        registry = [row for row in link['items'] if row['source'] == 'registry']
        need([item['id'] for item in registry] == [item['id'] for item in hub['installed']], 'Public installed inventories differ')
        entry = self.item(link)
        if version is None:
            need(entry is None and not registry, 'Fixture should be absent')
        else:
            native = hub['installed'][0]
            need(entry is not None and entry['removable'] and entry['pages'] == [self.ident + '.main'] and
                 native['enabled'] and not native['revoked'] and entry['version'] == version and
                 all(entry[key] == native[key] for key in ('id', 'version', 'name')) and
                 entry['autoUpdate'] == native['auto'] and bool(entry.get('update')) == native['update'],
                 'Installed Link metadata differs from the live Hub inventory')
            if entry.get('update'):
                need(entry['update']['version'] == native['available_version'], 'Offered update differs from Hub')
        return entry

    def offer(self, level, version, installed):
        raw = self.material.response(self.material.prefix + 'registry/index.json')
        signed = decoded(raw)
        catalog = self.catalog(refresh=True)
        need(catalog['configured'] and not catalog['expired'] and not catalog['refreshing'] and not catalog['error'] and
             catalog['total'] == len(catalog['items']) == 1 and catalog['offset'] == 0, 'Fixture catalog unavailable or wrong page')
        row = catalog['items'][0]
        entry = signed['plugins'][0]
        release = entry['releases'][0]
        need(level['seq'] == self.witness.ledger()['seq'] and row['id'] == self.ident and row['version'] == release['version'] == version and
             row['digest'] == release['digest'] and row['commit'] == release['commit'] and row['repo'] == entry['repo'] and
             row['tier'] == entry['tier'] and set(row['permissions']) == set(release['permissions']) == set(row['why']) and
             all(row['why'].values()) and row['installed'] == bool(installed) and row['update'] == bool(installed),
             'Device offer is not the currently authenticated signed fixture')
        self.projection(catalog, installed)
        return four(row)

    def reject_then_install(self, action, version, previous, offer):
        before = self.witness.record()
        hits = self.payload_hits()
        previous_progress = self.events()['progress']
        path = self.route + '/' + action
        for label, body, status, code in consent_cases(offer):
            result = self.request('POST', path, status, body)['error']
            need(result['code'] == code and (status == 400 or four(result['offer']) == offer), 'Incorrect rejection or replacement offer')
            state = self.unchanged()
            need(state['vm'] == previous and self.witness.record() == before and self.payload_hits() == hits,
                 'Rejected consent changed a VM, durable record or fetched package content')
            need(self.events()['progress'] == previous_progress, 'Rejected consent emitted plugin job progress')
            self.report(action + '_' + label, status)
        prior = self.events()
        accepted_at = time.monotonic()
        need(self.request('POST', path, 202, {'consent': offer}) == {'state': 'installing'}, 'Job acceptance body differs')
        self.report(action + '_matching_consent_http', 202)

        def activated():
            state = self.witness.command('snapshot')
            return state['vm'] == state['luaVersion'] == version and state['denied'] == 7 and self.witness.marker('REGISTRY_STARTED', version)

        self.witness.wait(activated, 45, 'Signed Lua did not start in the observed process')
        record = self.witness.record()
        need(record and record['version'] == version and record['trial'] and record['enabled'] and
             record['digest'] == self.material.meta['digests'][version] and set(record['confirmed']) == set(offer['permissions']),
             'Activated record is not the consented signed version')
        index = self.material.prefix + 'registry/files/' + record['digest'] + '.json'
        after = self.payload_hits()
        need(after.get(index, 0) > hits.get(index, 0) and any('/blobs/' in name and count > hits.get(name, 0)
             for name, count in after.items()), 'Activation lacked real LAN index/blob requests')
        self.witness.wait(lambda: self.events()['progress'][len(prior['progress']):] == ['installing', 'installed'] and
                          self.events()['inventory'] > prior['inventory'], 8, 'Missing plugin progress or inventory events')
        self.report(action + '_websocket_progress', self.events()['progress'][len(prior['progress']):])
        row = self.projection(self.catalog(), version)
        need(set(row['permissions']) == set(offer['permissions']), 'Wrong installed permission set')
        self.unchanged()
        self.report(action + '_accepted_and_running', 202)
        return accepted_at

    def run(self):
        self.language = self.witness.command('snapshot')['locale']
        self.deck = self.request('GET', 'deck')
        need(self.deck['order'] and all(self.deck['roles'].get(key) for key in ('home', 'ambient', 'sleep')), 'Factory deck is not ready')
        self.link_page = self.request('GET', 'state')['page']
        self.baseline_events = self.peer.call('events')['deck']
        armed = self.witness.command('arm')
        self.page, self.pid = armed['page'], armed['pid']
        self.witness.pid = self.pid
        initial = self.offer(self.origin.publish(level=1), '1.0.0', None)
        started = self.reject_then_install('install', '1.0.0', None, initial)
        self.witness.command('sentinels')
        suffix = self.witness.package.rsplit('.', 1)[1]
        diagnostics = self.request('GET', 'diagnostics', query={'logs': '1'})
        text = json.dumps(diagnostics, ensure_ascii=False)
        need(diagnostics.get('plugins') and all(value not in text for value in ('test-secret-' + suffix,
             'Test Place ' + suffix, 'https://example.invalid/fixture/' + suffix + '?marker=private')),
             'HTTP diagnostics leaked a fixture SettingsStore value or lacked runtime data')
        self.report('http_diagnostics_excluded_three_verified_setting_sentinels', 200)
        for flag in (False, True, False):
            self.toggle(flag)
        ledger = self.witness.ledger()
        with self.offline():
            self.blocked = True
            before = self.payload_hits()
            catalog = self.catalog(refresh=True)
            need(catalog['configured'] and not catalog['expired'] and catalog['error'] == 'catalog-unavailable' and
                 catalog['items'][0]['installed'], 'Offline cache, expiry or availability is wrong')
            self.projection(catalog, '1.0.0')
            error = self.request('POST', self.route + '/install', 503, {'consent': initial})['error']
            need(error['code'] == 'unavailable' and self.witness.ledger() == ledger and self.payload_hits() == before,
                 'Offline installation did not fail cleanly')
            need(not self.witness.marker('REGISTRY_TAP', '1.0.0'), 'Offline tap marker predates disconnection')
            self.witness.command('offlineTap')
            self.witness.wait(lambda: self.witness.marker('REGISTRY_TAP', '1.0.0'), 8, 'No post-disconnect Lua execution witness')
            need(self.unchanged()['vm'] == '1.0.0', 'Installed VM stopped offline')
        self.blocked = False
        self.report('isolated_uid_offline_lua_ran_and_install_refused', 503)
        self.witness.wait(lambda: self.witness.record().get('trial') is False, 630, 'Original 600-second trial did not complete', interval=3)
        elapsed = time.monotonic() - started
        need(elapsed >= 600, 'Real trial completed prematurely')
        self.report('install_health_elapsed_s', round(elapsed, 2))
        updated = self.offer(self.origin.publish(level=4), '1.0.3', '1.0.0')
        need(set(updated['permissions']) > set(initial['permissions']), 'Update must expand permissions')
        self.reject_then_install('update', '1.0.3', '1.0.0', updated)
        need(self.witness.record()['auto'] is False, 'Update lost per-plugin auto setting')
        self.toggle(True)
        previous = self.events()['inventory']
        need(self.item(self.request('DELETE', self.route)) is None, 'DELETE response still lists fixture')
        self.witness.wait(lambda: self.witness.record() is None and self.witness.command('snapshot')['vm'] is None and
                          self.events()['inventory'] > previous, 10, 'Removal did not unload instance, record and notify peer')
        catalog = self.catalog()
        need(not catalog['items'][0]['installed'] and not catalog['items'][0]['update'], 'Removed offer still marked installed')
        self.projection(catalog)
        time.sleep(1.3)
        self.unchanged()
        self.report('removed_no_native_window_no_page_or_deck_change', 200)

    def toggle(self, flag):
        before = self.events()['inventory']
        result = self.request('PUT', self.route + '/auto', body={'on': flag})
        need(self.item(result)['autoUpdate'] is flag and self.witness.record()['auto'] is flag, 'Auto toggle not durable')
        row = self.projection(self.catalog(), self.witness.record()['version'])
        need(row['autoUpdate'] is flag, 'Hub or Link auto setting differs')
        self.witness.wait(lambda: self.events()['inventory'] > before, 5, 'Auto toggle did not publish inventory event')
        self.unchanged()
        self.report('auto_' + ('on' if flag else 'off'), 200)
