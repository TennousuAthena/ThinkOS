import json
import math
import re
import threading
import time
import uuid
from functools import lru_cache
from pathlib import Path

from .link import Fault


ROOT = Path(__file__).resolve().parents[1]
DEVICE_ONLY = {'link.enabled', 'link.port'}
PLACE = {'location.' + part for part in ('mode', 'name', 'latitude', 'longitude', 'elevation', 'timezone')}


@lru_cache(maxsize=256)
def table(scope, tag):
    directory = ROOT / 'shared/i18n/system' if scope == 'system' else ROOT / 'plugins' / scope / 'i18n'
    path = directory / (tag + '.json')
    return json.loads(path.read_text()) if path.is_file() else {}


def label(scope, text, tag):
    if text.startswith('@@'): return text[1:]
    if not text.startswith('@'): return text
    key = text[1:].replace('.', '_') if scope == 'system' else text[1:]
    return table(scope, tag).get(key, table(scope, 'en').get(key, text[1:]))


def language(header):
    weights = []
    for part in (header or '').split(','):
        name, _, weight = part.strip().partition(';q=')
        try: priority = float(weight or '1')
        except ValueError: continue
        if 0 < priority <= 1: weights.append((priority, name.lower()))
    for _, name in sorted(weights, key=lambda row: -row[0]):
        base = name.split('-')[0]
        if base == 'zh': return 'zh-Hant' if any(t in name.split('-') for t in ('hant', 'tw', 'hk', 'mo')) else 'zh-Hans'
        if base in ('en','ar','bn','es','fr','hi','pt','ru','ur'): return base
    return 'zh-Hans'


def invalid(key, reason, *others):
    return Fault(400, 'invalid_settings', fields=[dict(key=name, reason=reason) for name in (key, *others)])


class LinkSettings:
    def __init__(self, device):
        self.device = device
        system = json.loads((ROOT/'shared/schema/settings/system.json').read_text())
        self.schemas = {'system': dict(name='@setting.system.name', **system)}
        for path in sorted((ROOT/'plugins').glob('*/manifest.json')):
            plugin = json.loads(path.read_text())
            if plugin.get('settings') or plugin.get('related'):
                self.schemas[plugin['id']] = dict(name=plugin['name'], fields=plugin.get('settings', {}), related=plugin.get('related', []))
        self.local = {scope: {} for scope in self.schemas}
        self.local['system']['link.enabled'] = True
        self.revs = {scope: uuid.uuid4().hex for scope in self.schemas}
        self.pending, self.answers, self.searched = set(), {}, {}
        self.zones = {items[0]: items[1:4] for line in (ROOT/'shared/tzdata/zones.tsv').read_text().splitlines() if len(items := line.split('	')) >= 4}
        self.regions = dict(line.split('	', 1) for line in (ROOT/'shared/tzdata/countries.tsv').read_text().splitlines())

    def get(self, scope, key):
        return self.local[scope].get(key, self.schemas[scope]['fields'][key]['default'])

    def enabled(self, scope, field):
        if field.get('hidden') or field.get('level') == 'hidden': return False
        dep = field.get('depends')
        if not dep: return True
        val = self.get(scope, dep['key'])
        match = val != dep['not'] if 'not' in dep else val in dep.get('in', [dep.get('value')])
        return match and self.enabled(scope, self.schemas[scope]['fields'][dep['key']])

    def page(self, scope, lang):
        schema = self.schemas[scope]
        fields = []
        for owner, key in [('system', key) for key in schema.get('related', [])] + [(scope, key) for key in schema['fields']]:
            raw = self.schemas[owner]['fields'][key]
            if not self.enabled(owner, raw): continue
            value = self.get(owner, key)
            row = dict(raw, key=key, value=value, level=raw.get('level','normal'), overridden=key in self.local[owner])
            row.pop('depends', None)
            for keyname in ('label','help','group','placeholder','warn'):
                if keyname in row: row[keyname] = label(owner, row[keyname], lang)
            if value is not True: row.pop('warn', None)
            if owner != scope: row['scope'] = owner
            if owner == 'system' and key in DEVICE_ONLY: row['deviceOnly'] = True
            if raw.get('secret'): row.update(value='', default='', set=bool(value))
            if 'choices' in row: row['choices'] = [dict(option, label=label(owner,option['label'],lang)) for option in row['choices']]
            if 'presets' in row: row['presets'] = [dict(value=v,label=str(v)) for v in row['presets']]
            row['display'] = '' if raw.get('secret') or raw['type']=='bool' else next((c['label'] for c in row.get('choices',[]) if c['value']==value), str(value))
            if raw.get('source') == 'place':
                row['place'] = {part[9:]: self.get('system',part) for part in PLACE}
                row['overridden'] = bool(PLACE.intersection(self.local['system']))
            fields.append(row)
        page = dict(scope=scope, name=label(scope,schema['name'],lang), rev=self.revs[scope], fields=fields)
        if scope == 'system': page['sections'] = [dict(section,label=label(scope,section['label'],lang)) for section in schema['sections']]
        return page

    def changed(self, scope):
        self.revs[scope] = uuid.uuid4().hex
        if scope in self.pending: return
        self.pending.add(scope)
        def publish():
            with self.device.cv:
                self.pending.discard(scope)
                self.device.files.deliver('settings', dict(scope=scope, rev=self.revs[scope]))
        timer = threading.Timer(1, publish); timer.daemon = True; timer.start()

    def validate(self, key, field, value, place):
        kind = field['type']
        if kind == 'bool' and type(value) is not bool: raise invalid(key, 'type')
        if kind == 'number':
            if type(value) not in (int,float) or not math.isfinite(value): raise invalid(key,'type')
            if not field.get('min', -math.inf) <= value <= field.get('max', math.inf): raise invalid(key,'range')
            if not place and field.get('step') and value not in field.get('presets',[]):
                ticks = (value-field.get('min',0))/field['step']
                if abs(ticks-round(ticks))>1e-6: raise invalid(key,'step')
        if kind in ('choice','text','time') and type(value) is not str: raise invalid(key,'type')
        if kind == 'time' and not re.fullmatch(r'(?:[01][0-9]|2[0-3]):[0-5][05]',value): raise invalid(key,'format')
        if kind == 'text' and len(value.encode('utf-16-le'))//2 > field.get('maxLength',1024): raise invalid(key,'length')
        if kind == 'choice' and value and field.get('source') == 'timezone' and value not in self.zones: raise invalid(key,'choice')
        if kind == 'choice' and value and field.get('source') == 'region' and value not in self.regions: raise invalid(key,'choice')
        if 'choices' in field and value not in [c['value'] for c in field['choices']] and not (value=='' and field.get('allowEmpty')): raise invalid(key,'choice')

    def route(self, method, route, headers, data, client, lang):
        parts = route.split('/')
        if method == 'GET' and route == 'settings':
            return dict(scopes=[dict(scope=scope,name=label(scope,s['name'],lang),count=sum(1 for f in s['fields'].values() if not f.get('hidden') and f.get('level')!='hidden')+len(s.get('related',[]))) for scope,s in self.schemas.items()])
        if method == 'GET' and parts[:1]==['choices'] and len(parts)==2:
            if parts[1]=='timezone': rows=[dict(value=z,label=z.split('/')[-1].replace('_',' '),detail=self.regions.get(v[0],'')) for z,v in self.zones.items()]
            elif parts[1]=='region': rows=[dict(value=k,label=v) for k,v in self.regions.items()]
            else: raise Fault(404,'not_found')
            return dict(items=[dict(value='',label=label('system','@form.tz.none' if parts[1]=='timezone' else '@form.region.all',lang))]+sorted(rows,key=lambda v:v['label']))
        if method=='POST' and route=='location/search':
            text=data.get('query'); stamp=time.monotonic()
            if not isinstance(text,str) or not 1<=len(text.strip().encode())<=80: raise Fault(400,'bad_request')
            if stamp-self.searched.get(client,-10)<1: raise Fault(429,'rate_limited',retryAfterMs=1000)
            self.searched[client]=stamp
            self.answers={key: val for key,val in self.answers.items() if val[1]>stamp}
            items=[]
            for zone,(country,lat,lon) in self.zones.items():
                if text.casefold() not in (zone+' '+self.regions.get(country,'')).replace('_',' ').casefold(): continue
                key=uuid.uuid4().hex; name=zone.split('/')[-1].replace('_',' ')
                self.answers[key]=(client,stamp+600,dict(name=name,latitude=float(lat),longitude=float(lon),elevation=0,timezone=zone))
                items.append(dict(id=key,name=name,detail=self.regions.get(country,'')))
                if len(items)>=20: break
            return dict(items=items,offline=True)
        place = route=='location' and method=='POST'
        scope = 'system' if place else (parts[1] if len(parts)>=2 and parts[0]=='settings' else None)
        if scope not in self.schemas: raise Fault(404,'not_found')
        if method=='GET' and len(parts)==2: return self.page(scope,lang)
        reset = method=='POST' and len(parts)==3 and parts[2]=='reset'
        if not (place or reset or (method=='PATCH' and len(parts)==2)): raise Fault(404,'not_found')
        revision=headers.get('If-Match')
        if revision is None: raise Fault(428,'rev_required')
        if revision!='"'+self.revs[scope]+'"': raise Fault(412,'rev_mismatch',rev=self.revs[scope])
        fields=self.schemas[scope]['fields']
        if place:
            if set(data)=={'placeId'}:
                entry=self.answers.get(data['placeId'])
                if not entry or entry[0]!=client or entry[1]<=time.monotonic(): raise Fault(404,'not_found')
                place_data=entry[2]
            elif set(data)=={'manual'}: place_data=data['manual']
            else: raise Fault(400,'bad_request')
            if not isinstance(place_data,dict) or set(place_data)-{'name','latitude','longitude','elevation','timezone'} or not {'name','latitude','longitude','timezone'}<=place_data.keys(): raise Fault(400,'bad_request')
            values={'location.elevation':0,'location.mode':'manual'}
            values.update({'location.'+k:v for k,v in place_data.items()})
        elif reset:
            keys=data.get('keys',[k for k,f in fields.items() if not f.get('hidden') and f.get('level')!='hidden' and not (scope=='system' and k in DEVICE_ONLY)])
            if not isinstance(keys,list) or not all(isinstance(k,str) for k in keys): raise Fault(400,'bad_request')
            values=dict.fromkeys(keys)
        else: values=data.get('values')
        if not isinstance(values,dict): raise Fault(400,'bad_request')
        for key in values:
            if key in self.schemas[scope].get('related',[]): raise invalid(key,'scope')
            if key not in fields: raise invalid(key,'unknown')
            if not place and (fields[key].get('hidden') or fields[key].get('level')=='hidden'): raise Fault(404,'not_found')
            if scope=='system' and key in DEVICE_ONLY: raise Fault(403,'device_only')
            if not reset and not place and key=='location.name': raise invalid(key,'format')
            if not reset: self.validate(key,fields[key],values[key],place)
        if reset and scope=='system' and 'location.name' in values: values.update(dict.fromkeys(PLACE))
        candidate=dict(self.local[scope]); changed=set()
        for key,value in values.items():
            if reset or value==fields[key]['default']: candidate.pop(key,None)
            else: candidate[key]=value
            if self.get(scope,key)!=candidate.get(key,fields[key]['default']): changed.add(key)
        for low,high in self.schemas[scope].get('constraints',[]):
            if not {low,high}.intersection(values): continue
            first=candidate.get(low,fields[low]['default']); second=candidate.get(high,fields[high]['default'])
            if first==second or (fields[low]['type']=='number' and first>second): raise invalid(low,'constraint',high)
        if scope=='system' and 'cast.miracast' in changed and candidate.get('cast.miracast',fields['cast.miracast']['default']): raise Fault(503,'unavailable',fields=[dict(key='cast.miracast',reason='module')])
        self.local[scope]=candidate; self.changed(scope)
        if scope=='system':
            for plugin, schema in self.schemas.items():
                if changed.intersection(schema.get('related',[])): self.changed(plugin)
        return dict(rev=self.revs[scope]) if place else self.page(scope,lang)
