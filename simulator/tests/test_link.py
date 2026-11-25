from base64 import b64encode
from dataclasses import replace
from http.client import HTTPSConnection
import json
from pathlib import Path
import ssl
import sys
from tempfile import TemporaryDirectory
import unittest
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from simulator.link import Device, Endpoint, LINK_PREFIX, LINK_VERSION, encode


class LinkProtocolTests(unittest.TestCase):
    def test_native_pairing_window_rejects_web_platform(self):
        with TemporaryDirectory() as directory:
            device = Device('Pairing test', Path(directory))
            device.local('open', '127.0.0.1:8766')
            client = dict(clientId=str(uuid4()), name='Web', platform='web', secret=encode(bytes(16)), commit=encode(bytes(32)))
            for route in ('qr', 'sas/start'):
                with self.subTest(route=route), self.assertRaises(ValueError):
                    device.pair(route, client)
            self.assertIsNone(device.attempt)
            self.assertFalse(device.clients)

    def test_ticket_is_bound_to_the_version_accepted_at_issue(self):
        with TemporaryDirectory() as directory:
            device = Device('Ticket test', Path(directory))
            endpoint = Endpoint(device, '127.0.0.1', 0, None)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            context.check_hostname = False
            context.load_verify_locations(cafile=str(device.directory / 'local.crt'))
            connection = HTTPSConnection(endpoint.host, endpoint.port, context=context, timeout=3)
            try:
                with device.cv:
                    grant = device.grant(dict(clientId=str(uuid4()), name='Test', platform='macos'))
                auth = {'Authorization': 'Bearer ' + grant['token']}
                for headers in (auth, {**auth, 'X-Link-Proto': str(LINK_VERSION + 1)}):
                    connection.request('POST', LINK_PREFIX + 'events/ticket', headers=headers)
                    response = connection.getresponse()
                    self.assertEqual(400, response.status)
                    self.assertEqual('proto_unsupported', json.load(response)['error']['code'])

                connection.request('POST', LINK_PREFIX + 'events/ticket', headers={**auth, 'X-Link-Proto': str(LINK_VERSION)})
                response = connection.getresponse()
                self.assertEqual(200, response.status)
                key = json.load(response)['ticket']
                with device.cv:
                    ticket = device.tickets[key]
                    self.assertEqual(LINK_VERSION, ticket.version)
                    device.tickets[key] = replace(ticket, version=LINK_VERSION + 1)

                connection.request('GET', LINK_PREFIX + 'events?ticket=' + key, headers={
                    'Connection': 'Upgrade', 'Upgrade': 'websocket', 'Sec-WebSocket-Version': '13',
                    'Sec-WebSocket-Key': b64encode(bytes(range(16))).decode('ascii'),
                })
                response = connection.getresponse()
                self.assertEqual(401, response.status)
                self.assertEqual('unauthorized', json.load(response)['error']['code'])
            finally:
                connection.close()
                endpoint.close()
