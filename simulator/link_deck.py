import json
import os
import uuid

from .link import Fault
from .link_settings import ROOT, label


ROLES = ('home', 'ambient', 'sleep')


class LinkDeck:
    def __init__(self, device):
        self.device = device
        self.path = device.directory / 'deck.json'
        self.defaults = json.loads((ROOT / 'shared/deck/defaults.json').read_text())
        self.rev = uuid.uuid4().hex
        self.pages = {}
        for path in sorted((ROOT / 'plugins').glob('*/manifest.json')):
            manifest = json.loads(path.read_text())
            apps = {app['page'] for app in manifest.get('apps', [])}
            for page in manifest.get('pages', []):
                key = manifest['id'] + '.' + page['id']
                roles = page.get('roles', [])
                navigable = not page.get('live') and page['id'] not in apps and not set(roles).intersection(('panel', 'settings', 'onboarding'))
                self.pages[key] = dict(key=key, plugin=manifest['id'], title=page.get('title', page['id']), roles=roles, navigable=navigable)
        self.config = {}
        if self.path.is_file():
            try:
                data = json.loads(self.path.read_text())
                self.shape(data)
                self.config = data
            except (ValueError, TypeError, Fault):
                pass

    @staticmethod
    def shape(data):
        if not isinstance(data, dict) or set(data) - {'order', 'hidden', 'roles'}:
            raise Fault(400, 'bad_request')
        roles = data.get('roles', {})
        if not isinstance(roles, dict):
            raise Fault(400, 'bad_request')
        invalid = [dict(key=role, reason='role_not_declared') for role in roles if role not in ROLES]
        if invalid:
            raise Fault(400, 'invalid_deck', problems=invalid)
        lists = [data.get(name, []) for name in ('order', 'hidden')]
        if not all(isinstance(keys, list) for keys in lists):
            raise Fault(400, 'bad_request')
        keys = lists[0] + lists[1]
        if not all(isinstance(k, str) and 0 < len(k.encode()) <= 255 for k in keys + list(roles.values())):
            raise Fault(400, 'bad_request')
        if len(keys) > 64:
            raise Fault(413, 'too_many_items')
        duplicate = [dict(key=k, reason='duplicate') for k in dict.fromkeys(keys) if keys.count(k) > 1]
        if duplicate:
            raise Fault(400, 'invalid_deck', problems=duplicate)

    def describe(self, lang):
        available = {k: p for k, p in self.pages.items() if p['navigable']}
        roles = {}
        for role in ROLES:
            for key in (self.config.get('roles', {}).get(role), self.defaults['roles'][role]):
                if key in available and role in available[key]['roles']:
                    roles[role] = key
                    break
        hidden = [k for k in self.config.get('hidden', []) if k in available and k != roles.get('home')]
        order = [k for k in dict.fromkeys(self.config.get('order', []) + self.defaults['order'] + list(available)) if k in available and k not in hidden]
        pages = [dict(key=k, plugin=p['plugin'], title=label(p['plugin'], p['title'], lang), roles=p['roles'], inDeck=k in order) for k, p in available.items()]
        return dict(rev=self.rev, order=order, hidden=hidden, roles=roles, defaults=self.defaults, pages=pages)

    def route(self, method, headers, data, lang):
        if method == 'GET':
            return self.describe(lang)
        if method not in ('PUT', 'DELETE'):
            raise Fault(404, 'not_found')
        if 'If-Match' not in headers:
            raise Fault(428, 'rev_required')
        if headers['If-Match'] != '"' + self.rev + '"':
            raise Fault(412, 'rev_mismatch', rev=self.rev)
        if method == 'DELETE':
            if not self.path.exists():
                return self.describe(lang)
            self.path.unlink()
            self.config = {}
        else:
            self.shape(data)
            roles = data.get('roles', {})
            problems = []
            for key in dict.fromkeys(data.get('order', []) + data.get('hidden', []) + list(roles.values())):
                page = self.pages.get(key)
                if not page:
                    problems.append(dict(key=key, reason='unknown_page'))
                elif not page['navigable']:
                    problems.append(dict(key=key, reason='not_navigable'))
                elif any(value == key and name not in page['roles'] for name, value in roles.items()):
                    problems.append(dict(key=key, reason='role_not_declared'))
            home = roles.get('home', self.defaults['roles']['home'])
            if home in data.get('hidden', []):
                problems.append(dict(key=home, reason='home_hidden'))
            if problems:
                raise Fault(400, 'invalid_deck', problems=problems)
            temp = self.path.with_suffix('.new')
            with temp.open('w') as stream:
                json.dump(data, stream)
                stream.flush()
                os.fsync(stream.fileno())
            temp.replace(self.path)
            self.config = data
        self.rev = uuid.uuid4().hex
        self.device.files.deliver('deck', dict(rev=self.rev))
        return self.describe(lang)
