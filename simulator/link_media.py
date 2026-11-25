import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import struct
import threading
import time
import unicodedata
import uuid
import zlib

from .link import Fault


ROOTS = {'pictures': ('image', 30 << 20), 'music': ('audio', 500 << 20), 'movies': ('video', 4 << 30)}
COMMANDS = ('display.brightness', 'display.wake', 'mode.set', 'page.go', 'alert.show', 'media.queue', 'plugin.player.toggle', 'plugin.player.prev', 'plugin.player.next', 'plugin.gallery.refresh', 'plugin.weather.refresh', 'plugin.iptv.next', 'plugin.iptv.prev')


def segment(raw):
    value = existing_segment(unicodedata.normalize('NFC', raw))
    if value.startswith('.'): raise Fault(400, 'bad_request')
    if any(c in '\\:*?"<>|' for c in value): raise Fault(400, 'invalid_args')
    return value


def existing_segment(value):
    if not 1 <= len(value.encode()) <= 255 or value in ('.', '..') or any(c == '/' or unicodedata.category(c) == 'Cc' for c in value):
        raise Fault(400, 'bad_request')
    return value


def media_formats(head):
    return {
        'pictures': {'jpg': head.startswith(b'\xff\xd8\xff'), 'jpeg': head.startswith(b'\xff\xd8\xff'), 'png':head.startswith(b'\x89PNG\r\n\x1a\n'), 'gif':head[:6] in (b'GIF87a',b'GIF89a'),'webp':head[:4]==b'RIFF' and head[8:12]==b'WEBP','bmp':head.startswith(b'BM')},
        'music': {'wav':head[:4]==b'RIFF' and head[8:12]==b'WAVE', 'flac':head.startswith(b'fLaC'),'m4a':head[4:8]==b'ftyp','mp3':head.startswith(b'ID3') or head[:1]==b'\xff','aac':head[:1]==b'\xff',**dict.fromkeys(('oga','ogg','opus'),head.startswith(b'OggS')),'mka':head.startswith(b'\x1aE\xdf\xa3'),**dict.fromkeys(('ac3','eac3'),head.startswith(b'\x0b\x77'))},
        'movies': {**dict.fromkeys(('m4v','mp4','mov','3gp'),head[4:8]==b'ftyp'),**dict.fromkeys(('mkv','webm'),head.startswith(b'\x1aE\xdf\xa3')),'avi':head[8:12]==b'AVI ','flv':head.startswith(b'FLV'),'ts':head[:1]==b'G',**dict.fromkeys(('mpg','mpeg','vob'),head.startswith(b'\0\0\1\xba'))}}


EXTENSIONS = {root: set(formats) for root, formats in media_formats(b'').items()}


def signature(root, name, head):
    return media_formats(head)[root].get(name.rsplit('.', 1)[-1].lower(), False)


class MediaStore:
    def __init__(self, device):
        self.device=device
        self.base=device.directory/'media'; self.staging=device.directory/'staging'; self.staging.mkdir()
        for root in ROOTS:(self.base/root).mkdir(parents=True)
        self.transfers={}; self.hashes={}; self.albums={}; self.alerts={}; self.log=[]
        self.pending_events = {}
        self.root_usage = {root: dict(bytes=0, files=0) for root in ROOTS}
        self.reserve=1024<<20

    def path(self,root,raw,allow_empty=False, *, existing=False):
        if root not in ROOTS: raise Fault(404,'not_found')
        base=self.base/root
        if raw=='' and allow_empty: return base
        parts=raw.split('/')
        if len(parts)>8: raise Fault(400,'bad_request')
        path=base
        for part in parts:
            name = existing_segment(part) if existing else segment(part)
            if existing:
                if not path.is_dir() or not any(p.name == name for p in path.iterdir()): raise Fault(404,'not_found')
            elif path.is_dir():
                matches=[p.name for p in path.iterdir() if p.name.casefold()==name.casefold()]
                if any(match != name for match in matches) or (not matches and (path/name).exists()): raise Fault(409,'not_applicable')
            path=path/name
            if path.is_symlink():raise Fault(400,'bad_request')
        return path

    def event(self,kind,**fields):
        if kind in ('transfer', 'library'):
            if kind == 'library':
                self.root_usage[fields['root']] = None
            key = (kind, fields['id'] if kind == 'transfer' else fields['root'])
            scheduled = key in self.pending_events
            self.pending_events[key] = fields
            if not scheduled:
                def publish():
                    with self.device.cv:
                        self.deliver(kind, self.pending_events.pop(key))
                        if kind == 'library':
                            root = fields['root']
                            count = total = 0
                            for path in (self.base / root).rglob('*'):
                                if not path.name.startswith('.') and not path.is_symlink() and path.is_file():
                                    count += 1
                                    total += path.stat().st_size
                            self.root_usage[root] = dict(bytes=total, files=count)
                            current = self.space()
                            previous = self.device.state.get('storage') or {}
                            free = previous.get('freeBytes', 0)
                            if abs(current['freeBytes'] - free) > free / 100 or current['reserveBytes'] != previous.get('reserveBytes'):
                                self.device.patch(storage=current)
                timer = threading.Timer(.5 if kind == 'transfer' else 2, publish)
                timer.daemon = True
                timer.start()
        else:
            self.deliver(kind, fields)

    def deliver(self,kind,fields):
        for client,peers in self.device.peers.items():
            if self.device.clients.get(client,{}).get('role')=='owner':
                for peer in list(peers): peer.send_event(dict(type=kind,**fields))

    def space(self): return {'freeBytes':shutil.disk_usage(self.base).free,'reserveBytes':self.reserve}
    def item(self,root,path):
        try:
            info=path.lstat()
        except FileNotFoundError:
            raise Fault(404,'not_found')
        if not stat.S_ISREG(info.st_mode) or path.suffix[1:].lower() not in EXTENSIONS[root]:raise Fault(404,'not_found')
        result=dict(path=path.relative_to(self.base/root).as_posix(),name=path.name,kind=ROOTS[root][0],size=info.st_size,modifiedAt=int(info.st_mtime*1000))
        if path in self.hashes:result['sha256']=self.hashes[path]
        return result

    def background(self,req):
        state=self.device.state; media=state.get('media') or {}
        if req.get('priority')=='background' and (state['attention'] not in ('AMBIENT','ASLEEP') or media.get('kind')=='video' and media.get('state')=='playing'):
            raise Fault(503,'busy',retryAfterMs=1000)

    def emit_transfer(self,job,state):
        self.event('transfer',id=job['id'],state=state,received=job['received'],size=job['req']['size'])

    def transfer(self,method,parts,client,data,headers):
        for key,old in list(self.transfers.items()):
            if time.monotonic()-old['touch']>86400:old['part'].unlink(missing_ok=True);del self.transfers[key]
        if not parts and method=='POST':
            req=data.copy();root=req['root'];size=req['size'];name=segment(req['name']); sha=req['sha256'];self.background(req)
            if root not in ROOTS or type(size)!=int or size<1 or not re.fullmatch('[a-f0-9]{64}',sha): raise Fault(400,'invalid_args')
            if size>ROOTS[root][1]:raise Fault(413,'too_large')
            album=req.get('albumId'); directory=req['dir']
            if album:
                row=self.albums.get(album)
                if not row:raise Fault(404,'not_found')
                if row['ownerClientId']!=client:raise Fault(409,'album_owned_by_other')
                if root!='pictures' or directory not in ('',album) or not any(item=={'name':name,'sha256':sha,'size':size} for item in row['items']):raise Fault(400,'invalid_args')
                directory=album
            elif root=='pictures' and directory.split('/')[0] in self.albums: raise Fault(409,'not_applicable')
            path=self.path(root,'/'.join(filter(None,[directory,name])));path.parent.mkdir(parents=True,exist_ok=True)
            for existing in path.parent.iterdir():
                if existing.is_symlink() or not existing.is_file() or existing.name.startswith('.') or existing.stat().st_size!=size:continue
                with existing.open('rb') as src: digest=self.hashes.get(existing) or hashlib.file_digest(src,'sha256').hexdigest()
                if digest==sha:return 200,{'done':True,'item':self.item(root,existing)}
            if path.exists() and req.get('onConflict')=='skip':return 200,{'done':True,'item':self.item(root,path)}
            active=[job for job in self.transfers.values() if job['state']=='receiving']
            for job in active:
                if job['client']==client and job['req']==req:return 201,dict(id=job['id'],chunkMax=4<<20,received=job['received'])
            if len(active)>=2:raise Fault(409,'too_many_transfers')
            if self.space()['freeBytes']-self.reserve<size+sum(j['req']['size']-j['received'] for j in active):raise Fault(507,'no_space')
            key=str(uuid.uuid4());stage=self.staging/key;stage.touch(exist_ok=False)
            self.transfers[key]=dict(id=key,req=req,client=client,part=stage,dest=path,received=0,hash=hashlib.sha256(),state='receiving',touch=time.monotonic())
            return 201,dict(id=key,chunkMax=4<<20,received=0)
        if not parts:raise Fault(404,'not_found')
        job=self.transfers.get(parts[0]);
        if not job or job['client']!=client:raise Fault(404,'not_found')
        req=job['req'];job['touch']=time.monotonic();size=req['size'];root=req['root'];part=job['part'];offset=job['received'];path=job['dest']
        if len(parts)==1 and method=='GET':return 200,dict(received=offset,size=size,state=job['state'])
        if len(parts)==1 and method=='DELETE':
            self.emit_transfer(job,'cancelled');part.unlink(missing_ok=True);del self.transfers[parts[0]];return 204,None
        self.background(req)
        if len(parts)==1 and method=='PUT':
            if not data or offset+len(data)>size or headers.get('Content-Range')!=f'bytes {offset}-{offset+len(data)-1}/{size}' or job['state']!='receiving':raise Fault(409,'range_mismatch',received=offset)
            with part.open('ab') as output:output.write(data)
            job['received']+=len(data);job['hash'].update(data);self.emit_transfer(job,'receiving');return 200,{'received':job['received']}
        if parts[1:]==['commit'] and method=='POST':
            if job['state']=='done':return 200,{'item':self.item(root,path)}
            if offset!=size:raise Fault(409,'range_mismatch',received=offset)
            if job['hash'].hexdigest()!=req['sha256']:part.unlink();del self.transfers[parts[0]];raise Fault(422,'hash_mismatch')
            with part.open('rb') as source:
                if not signature(root,path.name,source.read(4096)):part.unlink();del self.transfers[parts[0]];raise Fault(415,'unsupported_type')
                os.fsync(source.fileno())
            if path.exists() and req.get('onConflict','rename')=='rename' and not req.get('albumId'):
                original=path;index=2
                while path.exists():path=original.with_name(f'{original.stem} ({index}){original.suffix}');index+=1
            part.replace(path);job['dest']=path;job['state']='done';self.hashes[path]=req['sha256'];self.emit_transfer(job,'done');self.event('library',root=root)
            return 200,{'item':self.item(root,path)}
        raise Fault(404,'not_found')

    def album(self,method,parts,client,data):
        if not parts and method=='GET':return 200,[dict(albumId=key,name=a['name'],ownerClientId=a['ownerClientId'],rev=a['rev'],count=len(a['items']),bytes=sum(i['size'] for i in a['items'])) for key,a in self.albums.items()]
        if len(parts)!=1:raise Fault(404,'not_found')
        key=segment(parts[0]);directory=self.path('pictures',key);old=self.albums.get(key)
        if method=='DELETE':
            if not old:raise Fault(404,'not_found')
            desired=[]
        elif method=='PUT':
            desired=data['items'];name=segment(data['name']);rev=data['rev']
            if old and old['ownerClientId']!=client:raise Fault(409,'album_owned_by_other')
            if len(desired)>300:raise Fault(413,'too_many_items')
            for item in desired: segment(item['name'])
            if len({i['name'] for i in desired})!=len(desired) or any(not re.fullmatch('[a-f0-9]{64}',i['sha256']) or i['name']!=i['sha256'][:16]+'.jpg' or not 0<i['size']<=30<<20 for i in desired):raise Fault(400,'bad_request')
            if not old and directory.exists():raise Fault(409,'not_applicable')
            same=old and old['name']==name and old['items']==desired
            if not same and rev!=(old or {}).get('rev',0):raise Fault(409,'not_applicable')
        else:raise Fault(404,'not_found')
        for item in (old or {}).get('items',[]):
            if item not in desired:
                path=self.path('pictures',key+'/'+item['name']);path.unlink(missing_ok=True);self.hashes.pop(path,None)
                self.event('library',root='pictures')
        manifest=directory/'.thinkos-album.json'
        if method=='DELETE':
            del self.albums[key];manifest.unlink(missing_ok=True)
            if not any(directory.iterdir()):directory.rmdir()
            self.event('album',albumId=key,rev=old['rev']+1);return 204,None
        directory.mkdir(exist_ok=True);row=dict(albumId=key,name=name,ownerClientId=client,rev=old['rev'] if same else rev+1,items=desired)
        self.albums[key]=row; temp=directory/'.manifest.new';temp.write_text(json.dumps(row));temp.replace(manifest);self.event('album',albumId=key,rev=row['rev'])
        return 200,dict(missing=[i['sha256'] for i in desired if self.hashes.get(directory/i['name'])!=i['sha256']],rev=row['rev'])

    def library(self,handler,parts,query):
        if not parts or parts[0] not in ROOTS:raise Fault(404,'not_found')
        root=parts[0];method=handler.command
        if len(parts)==1 and method=='GET':
            directory=self.path(root,query.get('dir',''),True,existing=True);limit=int(query.get('limit','100'));cursor=query.get('cursor','')
            if not 1<=limit<=200:raise Fault(400,'bad_request')
            if not directory.is_dir():raise Fault(404,'not_found')
            names = set()
            for entry in directory.iterdir():
                if entry.is_symlink(): continue
                if not entry.is_dir() and not (entry.is_file() and entry.suffix[1:].lower() in EXTENSIONS[root]): continue
                try: name = existing_segment(entry.name)
                except Fault: continue
                if name.encode('utf-16-be') > cursor.encode('utf-16-be'):
                    names.add(name)
            ordered = sorted(names, key=lambda name: name.encode('utf-16-be'))
            dirs, items = [], []
            for name in ordered[:limit]:
                entry = directory / name
                if entry.is_dir(): dirs.append(name)
                elif entry.is_file(): items.append(self.item(root,entry))
            return 200,dict(dirs=dirs,items=items,nextCursor=ordered[limit-1] if len(ordered)>limit else None)
        if parts[1:]!=['file']:raise Fault(404,'not_found')
        path=self.path(root,query['path'],existing=True);item=self.item(root,path)
        if method=='DELETE':
            if root=='pictures' and query['path'].split('/')[0] in self.albums:raise Fault(409,'not_applicable')
            path.unlink();self.hashes.pop(path,None);self.event('library',root=root);return 204,None
        if method!='GET':raise Fault(404,'not_found')
        size=item['size'];first=0;end=size-1;rng=handler.headers.get('Range')
        if rng:
            match=re.fullmatch(r'bytes=(\d*)-(\d*)',rng)
            if not match or not any(match.groups()):raise Fault(416,'range_mismatch')
            a,b=match.groups();first=int(a) if a else max(0,size-int(b));end=min(size-1,int(b)) if a and b else size-1
            if first>end:raise Fault(416,'range_mismatch')
        handler.send_response(206 if rng else 200);handler.send_header('Content-Type','application/octet-stream');handler.send_header('Accept-Ranges','bytes');handler.send_header('Content-Length',str(end-first+1))
        if rng:handler.send_header('Content-Range',f'bytes {first}-{end}/{size}')
        handler.end_headers()
        with path.open('rb') as stream:
            stream.seek(first);left=end-first+1
            while left:
                block=stream.read(min(left,65536));handler.wfile.write(block);left-=len(block)
        return None

    def route(self,handler,route,query,client,data):
        group,*parts=route.split('/');method=handler.command
        if group=='transfers':return self.transfer(method,parts,client,data,handler.headers)
        if group=='albums':return self.album(method,parts,client,data)
        if group=='library':return self.library(handler,parts,query)
        if parts or method!='GET':raise Fault(404,'not_found')
        if group=='storage':
            return 200,dict(**self.space(),roots=self.root_usage.copy())
        if group=='logs':return 200,[row for row in self.log if row['at']>=int(query.get('since',0))][-min(500,max(1,int(query.get('limit',100)))):]
        if group=='screenshot':
            def chunk(name,content):return struct.pack('!I',len(content))+name+content+struct.pack('!I',zlib.crc32(name+content))
            png=b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('!2I5B',16,16,8,2,0,0,0))+chunk(b'IDAT',zlib.compress((b'\0'+b'\x40\x60\x80'*16)*16))+chunk(b'IEND',b'')
            handler.send_response(200);handler.send_header('Content-Type','image/png');handler.send_header('Content-Length',str(len(png)));handler.end_headers();handler.wfile.write(png);return None
        raise Fault(404,'not_found')

    def command(self,target,args,client):
        device=self.device
        if target=='display.brightness':
            level = args['level']
            if type(level) is not int or not 0 <= level <= 100: raise Fault(400, 'invalid_args')
            bounds = device.settings.schemas['system']['fields']['display.brightness_max']
            step = bounds['step']
            rounded = (level + step // 2) // step * step
            percent = max(bounds['min'], min(bounds['max'], rounded))
            if percent != device.state['brightness']['level']:
                device.patch(brightness={'level': percent})
        elif target=='display.wake':
            if device.state['mode']=='sleep':raise Fault(409,'not_applicable')
            device.patch(attention='AWAKE')
        elif target=='mode.set':
            mode=args['mode'];
            if mode not in ('day','redshift','sleep','auto'):raise Fault(400,'invalid_args')
            device.patch(mode='day' if mode=='auto' else mode)
        elif target=='page.go':
            page=args['page'];
            if page not in device.deck.describe('zh-Hans')['order']:raise Fault(404,'not_found')
            device.patch(page=page)
        elif target=='alert.show':
            if args['level'] not in ('info','urgent') or len(args['title'].encode())>80 or len(args['body'].encode())>400:raise Fault(400,'invalid_args')
            if time.monotonic()-self.alerts.get(client,-10)<2:raise Fault(429,'cooldown')
            self.alerts[client]=time.monotonic(); self.log.append({'at':int(time.time()*1000),'event':'alert.'+args['level']});del self.log[:-500]
            if device.state['mode']!='sleep' and args['level']=='urgent':device.patch(attention='AWAKE')
        elif target=='media.queue':
            queue=args['items'];start=args['start'];
            if not 1<=start<=len(queue)<=200:raise Fault(400,'invalid_args')
            if device.state['mode']=='sleep':raise Fault(409,'not_applicable')
            for row in queue:self.item(row['root'],self.path(row['root'],row['path'],existing=True))
            row=queue[start-1];device.patch(media=dict(device.state['media'],state='playing',kind=ROOTS[row['root']][0],title=Path(row['path']).name,queueIndex=start,queueLength=len(queue),positionMs=0))
        elif target.startswith('plugin.') and target in COMMANDS:
            if target=='plugin.player.toggle':device.patch(media=dict(device.state['media'],state='paused' if device.state['media']['state']=='playing' else 'playing'))
        else:return False
        return True
