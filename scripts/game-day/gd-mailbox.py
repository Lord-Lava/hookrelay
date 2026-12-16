#!/usr/bin/env python3
"""Reads a link from the synthetic test mailbox (staging-game-day.md, section 1, Delegated conductor
(P11), item 3, "Mail"): S-A4's invitation link.

  gd-mailbox.py fetch --purpose invitation --recipient gd-member --since 2026-12-17T10:15:00Z
                      [--timeout 300] [--interval 10] [--app-url https://app.staging.hook-relay.dev]

IMAP over TLS (imaplib and ssl of the standard library; the certificate chain and the host name are
verified, TLS 1.2 or later) with the credential of the value files mailbox-host (host or host:port,
default port 993), mailbox-user and mailbox-password. The folder INBOX is opened read-only (EXAMINE)
and messages are fetched with BODY.PEEK, so nothing is marked or changed. The newest message
received at or after --since, addressed (To or Cc) to the recipient's address (the value file
<recipient>-address) and with the purpose's subject, must hold exactly the purpose's link on the
dashboard's host; that link is written to the value file link-invitation (0600; a superseded link is
deleted). It polls every --interval seconds until --timeout. It prints counts and receive times
only: never a link, a token, an address or a message. Exit 0 with the link written, 2 on a
credential, TLS or usage error, 3 when no usable message arrived in time.
"""
import argparse
import email
import email.header
import imaplib
import re
import socket
import ssl
import sys
import time
from datetime import datetime, timedelta, timezone
from email import policy
from email.utils import getaddresses
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import gdlib  # noqa: E402
from gdlib import GdError  # noqa: E402

APP = 'https://app.staging.hook-relay.dev'
# The dashboard's invitation email (frontend/e2e/mailbox.ts: subject and accept link).
PURPOSES = {
    'invitation': {'subject': "You're invited to join", 'value': 'link-invitation',
                   'link': r'/invitations/accept#token=hri_[A-Za-z0-9_-]{43}'},
}
MAX_MESSAGES = 200
FETCH_ITEMS = '(UID INTERNALDATE BODY.PEEK[HEADER.FIELDS (TO CC SUBJECT)])'
RESPONSE = re.compile(rb'UID (\d+)')


class LoginRefused(Exception):
    pass


def server():
    host, _, port = gdlib.read_value('mailbox-host').partition(':')
    if not re.fullmatch(r'[A-Za-z0-9.-]{1,253}', host) or (port and not port.isdigit()):
        raise GdError('mailbox-host is not a host name or host:port', 2)
    return host, int(port or 993)


def parse_utc(text):
    try:
        return datetime.strptime(text, '%Y-%m-%dT%H:%M:%SZ').replace(tzinfo=timezone.utc)
    except ValueError:
        raise GdError('--since must be UTC, for example 2026-12-17T10:15:00Z', 2) from None


def utc(moment):
    return moment.astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')


def internal_date(meta):
    parsed = imaplib.Internaldate2tuple(meta)
    return datetime.fromtimestamp(time.mktime(parsed), timezone.utc) if parsed else None


def fetched(data):
    """[(uid, internal date, bytes)] of a UID FETCH answer. UID and INTERNALDATE may come before the
    literal (in the tuple's first part) or after it (the next, plain item); RFC 3501 fixes no order."""
    out = []
    items = list(data or [])
    for index, item in enumerate(items):
        if isinstance(item, tuple) and len(item) == 2:
            trailing = items[index + 1] if index + 1 < len(items) and isinstance(items[index + 1], bytes) else b''
            meta = item[0] + b' ' + trailing
            uid = RESPONSE.search(meta)
            when = internal_date(meta)
            if uid and when:
                out.append((int(uid.group(1)), when, item[1]))
    return out


def addressed_to(headers, address):
    message = email.message_from_bytes(headers, policy=policy.compat32)
    recipients = getaddresses(message.get_all('To', []) + message.get_all('Cc', []))
    subject = str(email.header.make_header(email.header.decode_header(message.get('Subject', ''))))
    return any(addr.strip().lower() == address.lower() for _, addr in recipients), subject


def link_in(raw, pattern):
    message = email.message_from_bytes(raw, policy=policy.default)
    links = set()
    for part in message.walk():
        if part.get_content_type() in ('text/plain', 'text/html'):
            try:
                links.update(pattern.findall(part.get_content()))
            except (LookupError, ValueError):
                continue
    return links.pop() if len(links) == 1 else None


def poll(context, host, port, user, password, address, since, purpose, pattern):
    """(matching count, total, newest receive time or None, link or None) of one look at INBOX."""
    with imaplib.IMAP4_SSL(host, port, ssl_context=context, timeout=30) as mailbox:
        try:
            mailbox.login(user, password)
        except imaplib.IMAP4.error:
            raise LoginRefused() from None
        status, _ = mailbox.select('INBOX', readonly=True)
        if status != 'OK':
            raise GdError('INBOX cannot be opened read-only', 2)
        status, data = mailbox.uid('SEARCH', 'SINCE', (since - timedelta(days=1)).strftime('%d-%b-%Y'))
        uids = [int(uid) for uid in (data[0] or b'').split()][-MAX_MESSAGES:] if status == 'OK' else []
        if not uids:
            return 0, 0, None, None
        status, data = mailbox.uid('FETCH', ','.join(map(str, uids)), FETCH_ITEMS)
        candidates = []
        for uid, when, headers in fetched(data if status == 'OK' else []):
            to_recipient, subject = addressed_to(headers, address)
            if to_recipient and purpose['subject'] in subject and when >= since:
                candidates.append((when, uid))
        if not candidates:
            return 0, len(uids), None, None
        when, uid = max(candidates)
        status, data = mailbox.uid('FETCH', str(uid), '(UID INTERNALDATE BODY.PEEK[])')
        bodies = fetched(data if status == 'OK' else [])
        link = link_in(bodies[0][2], pattern) if bodies else None
        return len(candidates), len(uids), when, link


def cmd_fetch(args):
    purpose = PURPOSES[args.purpose]
    since = parse_utc(args.since)
    if not 1 <= args.timeout <= 1800 or not 0.2 <= args.interval <= 60:
        raise GdError('--timeout must be 1 to 1800 s and --interval 0.2 to 60 s', 2)
    if not re.fullmatch(r'https://[a-z0-9.-]+', args.app_url):
        raise GdError('--app-url must be an https:// origin', 2)
    pattern = re.compile(re.escape(args.app_url) + purpose['link'])
    host, port = server()
    user, password = gdlib.read_value('mailbox-user'), gdlib.read_value('mailbox-password')
    address = gdlib.read_value(f'{args.recipient}-address')
    context = ssl.create_default_context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    deadline = time.monotonic() + args.timeout
    last = 'no answer from the IMAP server'
    while True:
        try:
            matching, total, when, link = poll(context, host, port, user, password, address, since, purpose, pattern)
            if link:
                gdlib.write_value(purpose['value'], link, replace=True)
                print(f'{args.purpose}: {matching} matching of {total} messages; newest received at {utc(when)}; '
                      f'link written to {purpose["value"]}', flush=True)
                return 0
            last = f'{matching} matching of {total} messages' + (
                f'; the newest, received at {utc(when)}, holds no invitation link' if when else '')
        except ssl.SSLCertVerificationError:
            raise GdError('TLS certificate verification failed for the IMAP server', 2) from None
        except LoginRefused:
            raise GdError('the IMAP server refused the login', 2) from None
        except (OSError, socket.timeout, imaplib.IMAP4.abort, imaplib.IMAP4.error) as error:
            last = f'IMAP connection failed ({type(error).__name__})'
        if time.monotonic() + args.interval > deadline:
            print(f'gd-mailbox.py: no matching {args.purpose} message within {args.timeout:g} s ({last})',
                  file=sys.stderr, flush=True)
            return 3
        time.sleep(args.interval)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    commands = parser.add_subparsers(dest='command', required=True)
    fetch = commands.add_parser('fetch')
    fetch.add_argument('--purpose', required=True, choices=sorted(PURPOSES))
    fetch.add_argument('--recipient', required=True, choices=gdlib.USERS)
    fetch.add_argument('--since', required=True, help='UTC, for example 2026-12-17T10:15:00Z')
    fetch.add_argument('--timeout', type=float, default=300)
    fetch.add_argument('--interval', type=float, default=10)
    fetch.add_argument('--app-url', default=APP)
    fetch.set_defaults(run=cmd_fetch)
    args = parser.parse_args(argv)
    try:
        return args.run(args)
    except GdError as error:
        return gdlib.fail(str(error), error.code)


if __name__ == '__main__':
    sys.exit(main())
