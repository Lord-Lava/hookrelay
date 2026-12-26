#!/usr/bin/env python3
"""Tests of scripts/fake-resend.py, the fake email provider of the disposable stacks
(docs/EMAIL_PLAN.md E3). The handler runs on plain HTTP on the loopback here; the stacks wrap the
same handler in TLS. Run: cd scripts && python3 -m unittest test_fake_resend
"""

import http.client
import faulthandler
import http.server
import importlib.util
import json
import os
import signal
import tempfile
import threading
import time
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('fake_resend', Path(__file__).with_name('fake-resend.py'))
fake = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fake)

API_KEY = 're_synthetic_fake_resend_test_key'
EMAIL = {'from': '"HookRelay" <notifications@notify.smoke.test>', 'to': ['invitee@example.test'],
         'subject': 'HookRelay: You\'re invited to join Acme', 'text': 'link', 'html': '<p>link</p>'}


class FakeResendTest(unittest.TestCase):

    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory(prefix='fake-resend-test-')
        self.mailbox = Path(self.scratch.name)
        self.server = http.server.ThreadingHTTPServer(
            ('127.0.0.1', 0), fake.handler_class(API_KEY, fake.Mailbox(self.mailbox)))
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)
        self.scratch.cleanup()

    def send(self, body=None, headers=None, method='POST', path='/emails', raw=None):
        connection = http.client.HTTPConnection('127.0.0.1', self.server.server_address[1], timeout=5)
        try:
            data = raw if raw is not None else (json.dumps(body if body is not None else EMAIL).encode())
            sent = {'Authorization': f'Bearer {API_KEY}', 'User-Agent': 'HookRelay/test',
                    'Content-Type': 'application/json'}
            sent.update(headers or {})
            sent = {name: value for name, value in sent.items() if value is not None}
            connection.request(method, path, body=data, headers=sent)
            response = connection.getresponse()
            return response.status, json.loads(response.read() or b'{}')
        finally:
            connection.close()

    def delivered(self):
        return sorted(self.mailbox.glob('*.json'))

    # ==================== DELIVERY ====================

    def test_givenValidRequest_whenSent_thenOneMailboxFileWithTheRenderedParts(self):
        # When
        status, body = self.send(headers={'Idempotency-Key': 'message-1'})

        # Then
        self.assertEqual(200, status)
        files = self.delivered()
        self.assertEqual([f'{body["id"]}.json'], [path.name for path in files])
        stored = json.loads(files[0].read_text())
        self.assertEqual((body['id'], 'message-1', ['invitee@example.test'], 'link', '<p>link</p>'),
                         (stored['id'], stored['idempotencyKey'], stored['to'], stored['text'], stored['html']))
        self.assertEqual([], list(self.mailbox.glob('.*.tmp')))

    def test_givenRepeatWithTheSameBody_whenSent_thenSameIdWithoutASecondFile(self):
        # Given
        _, first = self.send(headers={'Idempotency-Key': 'message-1'})

        # When
        status, second = self.send(headers={'Idempotency-Key': 'message-1'})

        # Then
        self.assertEqual((200, first['id']), (status, second['id']))
        self.assertEqual(1, len(self.delivered()))

    def test_givenRepeatWithAnotherBody_whenSent_then409InvalidIdempotentRequest(self):
        # Given
        self.send(headers={'Idempotency-Key': 'message-1'})

        # When
        status, body = self.send(dict(EMAIL, subject='Another subject'), headers={'Idempotency-Key': 'message-1'})

        # Then
        self.assertEqual((409, 'invalid_idempotent_request'), (status, body['name']))
        self.assertEqual(1, len(self.delivered()))

    # ==================== REFUSALS ====================

    def test_givenMissingOrWrongKey_whenSent_then401AndNothingDelivered(self):
        for authorization in (None, 'Bearer re_wrong_key_wrong_key_wrong', f'Basic {API_KEY}'):
            with self.subTest(authorization=authorization):
                # When
                status, _ = self.send(headers={'Authorization': authorization})

                # Then
                self.assertEqual(401, status)
        self.assertEqual([], self.delivered())

    def test_givenMissingUserAgent_whenSent_then403(self):
        # When
        status, body = self.send(headers={'User-Agent': None})

        # Then: http.client adds no User-Agent of its own
        self.assertEqual((403, 'missing_user_agent'), (status, body['name']))

    def test_givenOtherPathOrMethod_whenSent_then404Or405(self):
        # When / Then
        self.assertEqual(404, self.send(path='/domains')[0])
        self.assertEqual(404, self.send(method='GET', raw=b'')[0])
        self.assertEqual(405, self.send(method='PUT')[0])

    def test_givenBodyWithoutRecipient_whenSent_then422(self):
        # When
        status, body = self.send({'from': EMAIL['from'], 'subject': 'x'})

        # Then
        self.assertEqual((422, 'validation_error'), (status, body['name']))

    def test_givenBodyAboveTheLimit_whenSent_then413(self):
        # When: the declared length is checked before any body byte is read
        status, _ = self.send(raw=b'{}', headers={'Content-Length': str(fake.MAX_BODY_BYTES + 1)})

        # Then
        self.assertEqual(413, status)
        self.assertEqual([], self.delivered())

    # ==================== SHUTDOWN ====================

    def _stopped_by(self, number):
        """Serves in the main thread, as main does, until signal number arrives 0.2 s later; returns
        how long serve_forever ran. faulthandler ends the process if it never returns."""
        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), fake.handler_class(API_KEY, fake.Mailbox(self.mailbox)))
        previous = signal.getsignal(signal.SIGTERM), signal.getsignal(signal.SIGINT)
        sender = threading.Timer(0.2, os.kill, (os.getpid(), number))
        try:
            fake.stop_on_signals(server)
            faulthandler.dump_traceback_later(10, exit=True)
            sender.start()
            started = time.monotonic()
            server.serve_forever()
            return time.monotonic() - started
        finally:
            faulthandler.cancel_dump_traceback_later()
            sender.cancel()
            signal.signal(signal.SIGTERM, previous[0])
            signal.signal(signal.SIGINT, previous[1])
            server.server_close()

    def test_givenServerStoppingOnSignals_whenSigtermArrives_thenServeForeverReturnsAtOnce(self):
        # Given: as PID 1 of its container the fake ignores SIGTERM unless it installs a handler, so
        # docker compose down waited its whole --timeout for it

        # When
        served = self._stopped_by(signal.SIGTERM)

        # Then
        self.assertLess(served, 5)

    def test_givenServerStoppingOnSignals_whenSigintArrives_thenServeForeverReturnsAtOnce(self):
        # When
        served = self._stopped_by(signal.SIGINT)

        # Then
        self.assertLess(served, 5)


if __name__ == '__main__':
    unittest.main()
