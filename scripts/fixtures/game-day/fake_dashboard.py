"""A local fake of the dashboard and Keycloak's sign-in for scripts/test_game_day_browser.py.

It answers as app.staging.hook-relay.dev and auth.staging.hook-relay.dev on an internal Docker
network (network aliases; the test configuration ignores its throw-away certificate), with only the
pages, roles, labels and texts that scripts/game-day/browser/gd-steps.spec.ts uses, taken from the
dashboard's end-to-end suite (frontend/e2e). State is in memory; /control holds the config
(config.json: users and organizations, synthetic sentinels), the emailed invitation link
(last-link) and the triggers `recreate` (ends every dashboard session, as deploy.sh
--recreate-frontend does) and `end-keycloak` (ends every Keycloak session). Python standard library.
"""
import html
import json
import os
import secrets
import ssl
import sys
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

APP, AUTH = 'https://app.staging.hook-relay.dev', 'https://auth.staging.hook-relay.dev'
AUTHORIZE = '/realms/hookrelay/protocol/openid-connect/auth'
CONTROL = '/control'
PERMISSION_DENIED = 'You do not have permission. Your role does not allow this action.'
CONFIG = json.load(open(f'{CONTROL}/config.json'))
USERS = CONFIG['users']  # address -> {password, name}
ORGS = {}  # id -> {name, deactivated, members {address: role}, projects [{id, name, keys [{name, secret, revoked}]}], audit []}
for organization in CONFIG['organizations']:
    ORGS[organization['id']] = dict(organization, deactivated=False, audit=[])
APP_SESSIONS, KC_SESSIONS, CODES, STASH, INVITATIONS = {}, {}, {}, {}, {}


def key():
    alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
    return 'hr_live_' + ''.join(secrets.choice(alphabet) for _ in range(12)) + '_' + ''.join(
        secrets.choice(alphabet + '_-') for _ in range(43))


def page(title, body, status_text=None):
    status = f'<div role="status">{html.escape(status_text)}</div>' if status_text else ''
    return (f'<!doctype html><html><head><meta charset="utf-8"><title>{html.escape(title)}</title></head>'
            f'<body><main>{status}{body}</main></body></html>')


def late(body):
    """`body` hidden until 1.5 s after the load event, as the dashboard's route shows its loading state
    first and reveals the streamed content afterwards (game day 3, R9.2-GD3-SA4-SCRIPT)."""
    return (f'<div id="late" hidden>{body}</div><script>addEventListener("load", () => setTimeout('
            '() => { document.getElementById("late").hidden = false; }, 1500));</script>')


def dialog(label, form):
    ident = 'd' + secrets.token_hex(4)
    return (f'<dialog id="{ident}" aria-label="{html.escape(label)}">{form}<button type="button" '
            f'onclick="this.closest(\'dialog\').close()">Cancel</button></dialog>', ident)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    # ---------- helpers ----------
    def host(self):
        return 'auth' if self.headers.get('Host', '').startswith('auth.') else 'app'

    def cookie(self, name):
        for part in self.headers.get('Cookie', '').split(';'):
            k, _, v = part.strip().partition('=')
            if k == name:
                return v
        return None

    def send(self, status, body='', headers=()):
        data = body.encode()
        self.send_response(status)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        for header in headers:
            self.send_header(*header)
        self.end_headers()
        self.wfile.write(data)

    def redirect(self, location, cookies=()):
        self.send(303 if self.command == 'POST' else 302, '', [('Location', location), *[('Set-Cookie', c) for c in cookies]])

    def form(self):
        length = int(self.headers.get('Content-Length') or 0)
        return {k: v[0] for k, v in urllib.parse.parse_qs(self.rfile.read(length).decode()).items()}

    def triggers(self):
        if os.path.exists(f'{CONTROL}/recreate'):
            os.unlink(f'{CONTROL}/recreate')
            APP_SESSIONS.clear()
        if os.path.exists(f'{CONTROL}/end-keycloak'):
            os.unlink(f'{CONTROL}/end-keycloak')
            KC_SESSIONS.clear()

    def user(self):
        return APP_SESSIONS.get(self.cookie('__Host-hr_session') or '')

    # ---------- routing ----------
    def do_GET(self):
        self.route('GET')

    def do_POST(self):
        self.route('POST')

    def route(self, method):
        self.triggers()
        url = urllib.parse.urlsplit(self.path)
        query = {k: v[0] for k, v in urllib.parse.parse_qs(url.query).items()}
        try:
            if self.host() == 'auth':
                return self.auth(method, url.path, query)
            return self.app(method, url.path, query)
        except Exception:  # a fake: a broken request is a 500, which the step under test must report
            self.send(500, page('Error', '<h1>Internal error</h1>'))

    # ---------- Keycloak ----------
    def auth(self, method, path, query):
        session = KC_SESSIONS.get(self.cookie('KEYCLOAK_SESSION') or '')
        if path == AUTHORIZE and method == 'GET':
            if session:
                return self.back(query, session)
            action = '/login-action?' + urllib.parse.urlencode(query)
            return self.send(200, page('Sign in to HookRelay', f'<form id="kc-form-login" method="post" action="{html.escape(action)}">'
                             '<label for="username">Email</label><input id="username" name="username">'
                             '<label for="password">Password</label><input id="password" name="password" type="password">'
                             '<input id="kc-login" type="submit" value="Sign In"></form>'))
        if path == '/login-action' and method == 'POST':
            data = self.form()
            user = USERS.get(data.get('username', ''))
            if not user or user['password'] != data.get('password'):
                return self.send(200, page('Sign in', '<p>Invalid username or password.</p>'))
            kid = secrets.token_urlsafe(24)
            KC_SESSIONS[kid] = data['username']
            return self.back(query, data['username'], [f'KEYCLOAK_SESSION={kid}; Path=/realms/hookrelay/; Secure; SameSite=None'])
        if path.startswith('/realms/hookrelay/account'):
            if not session:
                return self.redirect(f'{AUTH}{AUTHORIZE}?' + urllib.parse.urlencode({'redirect_uri': f'{AUTH}/realms/hookrelay/account/'}))
            return self.send(200, page('Account', '<h1>Personal info</h1>'))
        return self.send(404, page('Not found', '<h1>Not found</h1>'))

    def back(self, query, address, cookies=()):
        code = secrets.token_urlsafe(16)
        CODES[code] = address
        target = query.get('redirect_uri', '')
        if target.startswith(f'{AUTH}/realms/hookrelay/account'):
            return self.redirect(target, cookies)
        return self.redirect(f'{target}?' + urllib.parse.urlencode({'code': code, 'state': query.get('state', '/organizations')}), cookies)

    # ---------- dashboard ----------
    def app(self, method, path, query):
        if path == '/auth/login':
            return self.redirect(f'{AUTH}{AUTHORIZE}?' + urllib.parse.urlencode(
                {'redirect_uri': f'{APP}/auth/callback', 'state': query.get('returnTo', '/organizations')}))
        if path == '/auth/callback':
            address = CODES.pop(query.get('code', ''), None)
            if not address:
                return self.send(400, page('Error', '<h1>Sign-in failed</h1>'))
            sid = secrets.token_urlsafe(32)
            APP_SESSIONS[sid] = address
            return self.redirect(query.get('state', '/organizations'), [f'__Host-hr_session={sid}; Path=/; Secure; HttpOnly; SameSite=Lax'])
        if path == '/signed-out':
            return self.send(200, page('Signed out', '<h1>You are signed out</h1>'))
        if path == '/invitations/stash' and method == 'POST':
            stash = secrets.token_urlsafe(16)
            STASH[stash] = self.form().get('token', '')
            return self.send(204, '', [('Set-Cookie', f'gd_stash={stash}; Path=/; Secure; HttpOnly')])
        user = self.user()
        if user is None:
            if path == '/invitations/accept':
                return self.send(200, page('Invitation', '<p>Opening…</p><script>const t = new URLSearchParams(location.hash.slice(1)).get("token");'
                                 'fetch("/invitations/stash", {method: "POST", headers: {"Content-Type": "application/x-www-form-urlencoded"}, '
                                 'body: "token=" + encodeURIComponent(t)}).then(() => { location.replace("/auth/login?returnTo=/invitations/accept"); });</script>'))
            return self.redirect('/auth/login?' + urllib.parse.urlencode({'returnTo': path}))
        status = query.get('status')
        parts = path.strip('/').split('/')
        if path == '/organizations':
            mine = [o for o in ORGS.values() if user in o['members'] and not o['deactivated']]
            if not mine:
                return self.redirect('/onboarding')
            rows = ''.join(f'<tr><td><a href="/organizations/{o["id"]}">{html.escape(o["name"])}</a></td></tr>' for o in mine)
            return self.send(200, page('Organizations', f'<h1>Your organizations</h1><table aria-label="Your organizations"><tbody>{rows}</tbody></table>', status))
        if path == '/onboarding':
            return self.send(200, page('Onboarding', '<h1>Create your organization</h1>'))
        if path == '/account':
            if method == 'POST' and self.form().get('phrase') == 'delete my account':
                for sid in [s for s, a in APP_SESSIONS.items() if a == user]:
                    del APP_SESSIONS[sid]
                USERS.pop(user, None)
                return self.redirect('/signed-out')
            return self.send(200, page('Account', '<h1>Account</h1><form method="post"><label for="phrase">Type delete my account to confirm</label>'
                             '<input id="phrase" name="phrase"><button>Delete my account</button></form>'))
        if path == '/invitations/accept':
            token = STASH.get(self.cookie('gd_stash') or '')
            invitation = INVITATIONS.get(token)
            if not invitation or invitation[0] != user:
                return self.send(400, page('Invitation', '<h1>This invitation cannot be used</h1>'))
            if method == 'POST':
                organization = ORGS[invitation[2]]
                organization['members'][user] = invitation[1]
                organization['audit'].insert(0, 'Accepted an invitation')
                INVITATIONS.pop(token)
                return self.redirect(f'/organizations/{organization["id"]}?joined=1')
            return self.send(200, page('Join', '<h1>Join this organization?</h1><form method="post"><button>Accept invitation</button></form>'))
        if parts[0] == 'organizations' and len(parts) >= 2 and parts[1] in ORGS:
            return self.organization(method, ORGS[parts[1]], parts[2:], user, status)
        if parts[0] == 'projects' and len(parts) == 3 and parts[2] == 'api-keys':
            for organization in ORGS.values():
                for project in organization['projects']:
                    if project['id'] == parts[1] and user in organization['members'] and not organization['deactivated']:
                        return self.api_keys(method, organization, project, user, status)
        return self.send(404, page('Not found', '<h1>Page not found</h1>'))

    def organization(self, method, organization, rest, user, status):
        role = organization['members'].get(user)
        if role is None or organization['deactivated']:
            return self.send(404, page('Not found', late('<h1>Page not found</h1>')))
        base = f'/organizations/{organization["id"]}'
        name = organization['name']
        if not rest:
            rows = ''.join(f'<tr><td><a href="/projects/{p["id"]}">{html.escape(p["name"])}</a></td></tr>' for p in organization['projects'])
            return self.send(200, page(name, f'<h1>{html.escape(name)}</h1><table aria-label="Projects"><tbody>{rows}</tbody></table>', status))
        if rest == ['invitations']:
            if method == 'POST':
                data = self.form()
                token = 'hri_' + secrets.token_urlsafe(32)[:43]
                INVITATIONS[token] = (data['email'], data['role'].lower(), organization['id'])
                with open(f'{CONTROL}/last-link', 'w') as handle:
                    handle.write(f'{APP}/invitations/accept#token={token}')
                return self.redirect(f'{base}/invitations?' + urllib.parse.urlencode({'status': f'Invitation sent to {data["email"]}'}))
            options = ''.join(f'<option>{r}</option>' for r in ('Owner', 'Admin', 'Developer', 'Viewer'))
            return self.send(200, page('Invitations', '<h1>Invitations</h1><form method="post"><label for="email">Email address</label>'
                             f'<input id="email" name="email"><label for="role">Role</label><select id="role" name="role">{options}</select>'
                             '<button>Create invitation</button></form>', status))
        if rest == ['members']:
            if method == 'POST':
                data = self.form()
                member = data['member']
                display = USERS.get(member, {}).get('name', member)
                if data['action'] == 'role':
                    organization['members'][member] = data['role']
                    organization['audit'].insert(0, "Changed a member's role")
                    return self.redirect(f'{base}/members?' + urllib.parse.urlencode({'status': f'{display} is now {data["role"].title()}.'}))
                organization['members'].pop(member, None)
                organization['audit'].insert(0, 'Removed a member')
                return self.redirect(f'{base}/members?' + urllib.parse.urlencode({'status': f'{display} was removed.'}))
            rows, dialogs = '', ''
            for index, (address, member_role) in enumerate(organization['members'].items()):
                display = html.escape(USERS.get(address, {}).get('name', address))
                if member_role == 'owner':
                    rows += f'<tr><th>{display}<br><span>{html.escape(address)}</span></th><td>Owner</td></tr>'
                    continue
                change, change_id = dialog(f"Change {USERS.get(address, {}).get('name', address)}'s role to Viewer?",
                                           f'<form method="post"><input type="hidden" name="action" value="role"><input type="hidden" name="member" value="{html.escape(address)}">'
                                           f'<input type="hidden" name="role" value="viewer"><button>Change role</button></form>')
                remove, remove_id = dialog(f"Remove {USERS.get(address, {}).get('name', address)} from {name}?",
                                           f'<form method="post"><input type="hidden" name="action" value="remove"><input type="hidden" name="member" value="{html.escape(address)}">'
                                           '<button>Remove member</button></form>')
                dialogs += change + remove
                options = ''.join(f'<option value="{r}"{" selected" if r == member_role else ""}>{r.title()}</option>' for r in ('admin', 'developer', 'viewer'))
                rows += (f'<tr><th>{display}<br><span>{html.escape(address)}</span></th><td><label for="r{index}">Role of {display}</label>'
                         f'<select id="r{index}">{options}</select><button type="button" onclick="document.getElementById(\'{change_id}\').showModal()">Save (Role of {display})</button>'
                         f'<button type="button" onclick="document.getElementById(\'{remove_id}\').showModal()">Remove {display}</button></td></tr>')
            return self.send(200, page('Members', f'<h1>Members</h1><table aria-label="Members"><tbody>{rows}</tbody></table>{dialogs}', status))
        if rest == ['audit']:
            rows = ''.join(f'<tr><td>{html.escape(entry)}</td></tr>' for entry in organization['audit'])
            return self.send(200, page('Audit log', late(f'<h1>Audit log</h1><table aria-label="Changes, newest first"><tbody>{rows}</tbody></table>')))
        if rest == ['settings']:
            if method == 'POST' and self.form().get('confirm') == name and role == 'owner':
                organization['deactivated'] = True
                keys = sum(1 for p in organization['projects'] for k in p['keys'] if not k['revoked'])
                for project in organization['projects']:
                    for item in project['keys']:
                        item['revoked'] = True
                text = f'{name} is deactivated. {keys} API key{"" if keys == 1 else "s"} and 0 invitations were revoked. Deliveries already queued still complete.'
                return self.send(200, page('Settings', '<h1>Settings</h1>', text))
            return self.send(200, page('Settings', f'<h1>Settings</h1><form method="post"><label for="confirm">Type the organization name, {html.escape(name)}, to confirm</label>'
                             '<input id="confirm" name="confirm"><button>Deactivate organization</button></form>'))
        return self.send(404, page('Not found', '<h1>Page not found</h1>'))

    def api_keys(self, method, organization, project, user, status):
        role = organization['members'][user]
        shown = ''
        if method == 'POST':
            data = self.form()
            if role not in ('owner', 'admin', 'developer'):
                status = PERMISSION_DENIED
            elif data.get('action') == 'revoke':
                for item in project['keys']:
                    if item['name'] == data['name'] and not item['revoked']:
                        item['revoked'] = True
                return self.redirect(f'/projects/{project["id"]}/api-keys?' + urllib.parse.urlencode({'status': f'API key "{data["name"]}" revoked.'}))
            else:
                secret = key()
                project['keys'].append({'name': data['name'], 'secret': secret, 'revoked': False})
                status = f'API key "{data["name"]}" created.'
                shown = f'<section aria-label="Your new key"><code>{secret}</code><button type="button" onclick="location.href=location.pathname">Done</button></section>'
        rows, dialogs = '', ''
        for item in project['keys']:
            if item['revoked']:
                continue
            box, ident = dialog(f'Revoke API key "{item["name"]}"?', '<form method="post"><input type="hidden" name="action" value="revoke">'
                                f'<input type="hidden" name="name" value="{html.escape(item["name"])}"><button>Revoke key</button></form>')
            dialogs += box
            rows += (f'<tr><td>{html.escape(item["name"])}</td><td><button type="button" onclick="document.getElementById(\'{ident}\').showModal()">'
                     f'Revoke {html.escape(item["name"])}</button></td></tr>')
        toggle = ('<button type="button" aria-controls="create-api-key" aria-expanded="false" onclick="const s = document.getElementById(\'create-api-key\');'
                  ' s.hidden = false; this.setAttribute(\'aria-expanded\', \'true\');">Create key</button>')
        form = ('<section id="create-api-key" aria-label="Create an API key" hidden><form method="post"><input type="hidden" name="action" value="create">'
                '<label for="key-name">Key name</label><input id="key-name" name="name"><button>Create key</button></form></section>')
        return self.send(200, page('API keys', f'<h1>API keys</h1>{toggle}{form}{shown}<table aria-label="API keys"><tbody>{rows}</tbody></table>{dialogs}', status))


def main():
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(f'{CONTROL}/tls/leaf.crt', f'{CONTROL}/tls/leaf.key')
    server = ThreadingHTTPServer(('0.0.0.0', 443), Handler)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    print('fake dashboard ready', flush=True)
    server.serve_forever()


if __name__ == '__main__':
    sys.exit(main())
