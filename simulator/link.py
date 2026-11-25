import base64
from dataclasses import dataclass
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
from pathlib import Path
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


class Device:
    def __init__(self, name, directory):
        self.id, self.name, self.directory = uuid.uuid4().hex, name, directory
        from .link_media import MediaStore
        self.files = MediaStore(self)
        from .link_settings import LinkSettings
        self.settings = LinkSettings(self)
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
        if self.language: self.send_header('Content-Language',self.language)
        self.end_headers()
        if raw: self.wfile.write(raw)
    def route(self):
        device=self.server.device
        self.language=None
        try:
            target=urllib.parse.urlsplit(self.path)
            route=target.path.removeprefix(LINK_PREFIX)
            chunk=self.command=='PUT' and route.startswith('transfers/')
            size=int(self.headers.get('Content-Length','0'))
            if not 0<=size<=(4<<20 if chunk else 65536): self.close_connection=True; raise Fault(413,'too_large')
            raw=self.rfile.read(size) if size else b''
            data=raw if chunk else json.loads(raw) if raw else {}
            if not chunk and not isinstance(data,dict): raise ValueError('object')
            if not device.enabled or self.server.endpoint.server is not self.server:
                self.close_connection=True
                return
            if target.path!=LINK_PREFIX+route: raise Fault(404,'not_found')
            if route=='events' and self.command=='GET': return self.events(device,urllib.parse.parse_qs(target.query).get('ticket',[''])[0])
            with device.cv:
                identity=dict(deviceId=device.id,name=device.name,model='starfire',apk={'version':'sim','code':1},api=27)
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
                if self.command=='GET' and route=='device': return self.respond(200,dict(**identity,screen=dict(w=800,h=1280,dpi=160),modules=[],features=['pair.qr','pair.sas','events','commands','transfer','library','albums','storage','settings','location','deck'],commands=list(COMMANDS+file_commands)))
                if route == 'deck':
                    if client['role'] != 'owner': raise Fault(403,'forbidden')
                    from .link_settings import language
                    self.language = language(self.headers.get('Accept-Language'))
                    return self.respond(200, device.deck.route(self.command, self.headers, data, self.language))
                if route.split('/')[0] in ('settings','location','choices'):
                    if client['role']!='owner': raise Fault(403,'forbidden')
                    from .link_settings import language
                    self.language=language(self.headers.get('Accept-Language'))
                    return self.respond(200,device.settings.route(self.command,route,self.headers,data,cid,self.language))
                if route.split('/')[0] in ('transfers','library','storage','screenshot','albums','logs'):
                    if client['role']!='owner': raise Fault(403,'forbidden')
                    reply=device.files.route(self,urllib.parse.unquote(route),dict(urllib.parse.parse_qsl(target.query)),cid,data)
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
                        self.server.endpoint.close()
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
            level=args['level']
            if level>100: raise Fault(400,'invalid_args')
            device.patch(volume=dict(level=level,muted=level==0)); return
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
                'v=1','id='+self.device.id[:16],'name='+self.device.name,'fp='+self.device.fp.hex()[:16],'m=starfire'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)

    def disconnect(self):
        with self.device.cv:
            self.device.tickets.clear()
            for group in list(self.device.peers.values()):
                for peer in list(group): peer.close_ws(1001)

    def close(self):
        with self.device.cv:
            self.device.enabled = False
            self.device.clear()
            self.disconnect()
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
            if action=='off': self.close(); return {'enabled':False}
            if action=='disconnect': self.disconnect(); return {'disconnected':True}
            if action=='rotate':
                self.close(); self.device.rotate_certificate(); self.start()
                return {'deviceId':self.device.id,'port':self.port,'fp':self.device.fp.hex()}
            if action=='move':
                if not ipaddress.ip_address(self.host).is_loopback: raise ValueError('move is a loopback fixture')
                self.close(); self.host='::1' if self.host=='127.0.0.1' else '127.0.0.1'; self.port=0; self.start()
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
                device=Device('ThinkOS 模拟器 '+str(index+1),directory)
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
