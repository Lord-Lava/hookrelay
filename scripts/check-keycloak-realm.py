#!/usr/bin/env python3
"""Check the committed Keycloak realm files against the realm policy of step A.1 (docs/AUTH_PLAN.md
A.1 H.2, decision D-A15, ADR-028).

Files:
  deploy/keycloak/realm/hookrelay-realm.json   the beta template (tokens replaced by render-realm.py)
  config/keycloak/hookrelay-realm.local.json   the local realm of docker-compose.yml and the E2E test

Rules (each prints "<file>: <rule>: <detail>"):
  realm-settings      realm hookrelay, enabled, sslRequired external, self-registration with the
                      email as user name, no duplicate emails, email verification (the local file
                      alone has verifyEmail false), password reset, no "remember me", no user-name
                      edit, Keycloak Organizations off (D-A02), RS256 signatures
  brute-force         protection on, temporary lockout only, 10 failures, 60 s increments up to 900 s,
                      failure counts reset after 12 h
  password-policy     length(12) and maxLength(128) and notUsername and notEmail and passwordHistory(3)
  realm-keys          the realm uses only the approved top-level keys and each client only the approved
                      client keys; identityProviders, identityProviderMappers, components,
                      authenticationFlows, authenticatorConfig, clientScopes, every *Flow binding and a
                      client's authenticationFlowBindingOverrides are refused by name (none is part of
                      the A.1 realm: Keycloak's built-in flows, components and client scopes apply)
  token-lifetimes     access tokens at most 300 s (realm and every client), SSO idle 1,800 s and maximum
                      43,200 s, refresh tokens revoked on use with no reuse; a client's
                      client.session.idle.timeout and client.session.max.lifespan, when set, at most the
                      realm's 1,800 s and 43,200 s (Q-A10), no other client.session.* attribute, and no
                      client.offline.session.* value (no client is granted offline access)
  default-roles       the default role grants no offline_access
  required-actions    VERIFY_EMAIL, UPDATE_PASSWORD, UPDATE_EMAIL and CONFIGURE_TOTP enabled, none of them
                      a default action; delete_account disabled
  dashboard-client    hookrelay-dashboard: confidential with client-secret authentication (sent as
                      client_secret_basic), code flow only, PKCE S256 attribute, the client-policy marker,
                      exactly the callback redirect URI and the /signed-out post-logout URI of the
                      dashboard origin, no web origins, no front-channel logout, no full scope, default
                      client scopes exactly basic, profile and email, no optional scope, and the
                      hookrelay-api audience mapper on access tokens only
  backend-admin       hookrelay-backend-admin: confidential service account only, no redirect URI, no
                      full scope, default client scopes basic and kc-admin-api (Keycloak 26.8.2's Admin
                      REST API audience), and role scope exactly realm-management/manage-users and
                      realm-management/view-users
  admin-cli           realm hookrelay's admin-cli exists, public, without direct access grants
  grant-types         no client of the file enables the implicit flow; no client but admin-cli is public
  redirect-uris       no redirect or post-logout URI contains a wildcard
  protocol-mappers    hookrelay-dashboard's only protocol mapper is hookrelay-api-audience; no other client
                      has one (a hard-coded claim such as email_verified would forge the token)
  client-policies     exactly the profile hookrelay-dashboard-profile (pkce-enforcer, reject-implicit-grant,
                      reject-ropc-grant, each with auto-configure false) and exactly the policy
                      hookrelay-dashboard-policy applying it through the client-attributes condition
                      hookrelay.client-policy=dashboard, which only hookrelay-dashboard carries; no
                      oauth-2-1-* or other built-in profile and no secure-client-authenticator or
                      holder-of-key-enforcer executor (D-A15)
  no-secrets          no key named secret, password, credentials or ending in secret or password has a
                      value, and the file defines no users
  brand-names         the realm's displayName and the client names of hookrelay-dashboard ("<name>
                      dashboard") and hookrelay-backend-admin ("<name> backend user administration")
                      take the name from the brand registry: the token @BRAND_PRODUCT_NAME@ in the
                      template (render-realm.py replaces it), productName of brand/brand.json in the
                      local file (scripts/build-brand.py writes it)
  local-drift         the local file equals the template, with the registry's product name for its
                      token, except for the dashboard origin (http://localhost:3001) and verifyEmail
                      false

Usage: scripts/check-keycloak-realm.py [--file FILE --profile deploy|local]. Exit status 1 on any
violation. Standard library only.
"""
import argparse
import json
import sys
from collections import namedtuple
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import brand_registry  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
TEMPLATE = ROOT / 'deploy' / 'keycloak' / 'realm' / 'hookrelay-realm.json'
LOCAL = ROOT / 'config' / 'keycloak' / 'hookrelay-realm.local.json'
DASHBOARD_ORIGINS = {'deploy': '@HOOKRELAY_DASHBOARD_ORIGIN@', 'local': 'http://localhost:3001'}
VERIFY_EMAIL = {'deploy': True, 'local': False}
BRAND_TOKEN = '@BRAND_PRODUCT_NAME@'
CLIENT_NAMES = {'hookrelay-dashboard': '{name} dashboard', 'hookrelay-backend-admin': '{name} backend user administration'}

Violation = namedtuple('Violation', 'rule detail')

REALM_SETTINGS = {
    'realm': 'hookrelay', 'enabled': True, 'sslRequired': 'external', 'registrationAllowed': True,
    'registrationEmailAsUsername': True, 'loginWithEmailAllowed': True, 'duplicateEmailsAllowed': False,
    'resetPasswordAllowed': True, 'rememberMe': False, 'editUsernameAllowed': False,
    'organizationsEnabled': False, 'defaultSignatureAlgorithm': 'RS256'}
BRUTE_FORCE = {'bruteForceProtected': True, 'permanentLockout': False, 'failureFactor': 10,
               'waitIncrementSeconds': 60, 'maxFailureWaitSeconds': 900, 'maxDeltaTimeSeconds': 43200}
PASSWORD_POLICY = 'length(12) and maxLength(128) and notUsername and notEmail and passwordHistory(3)'
MAX_ACCESS_TOKEN_SECONDS = 300
SESSIONS = {'ssoSessionIdleTimeout': 1800, 'ssoSessionMaxLifespan': 43200, 'revokeRefreshToken': True,
            'refreshTokenMaxReuse': 0}
ENABLED_ACTIONS = ('VERIFY_EMAIL', 'UPDATE_PASSWORD', 'UPDATE_EMAIL', 'CONFIGURE_TOTP')
DISABLED_ACTIONS = ('delete_account',)
# Keycloak 26.8.2 limits how often the Verify Email and Update Email required actions resend a message
# per user (config key emailResendCooldownSeconds, default 30; AUTH_PLAN D-A19: raised to 120 seconds).
COOLDOWN_ACTIONS = ('VERIFY_EMAIL', 'UPDATE_EMAIL')
COOLDOWN_KEY = 'emailResendCooldownSeconds'
COOLDOWN_SECONDS = '120'
POLICY_MARKER = ('hookrelay.client-policy', 'dashboard')
PROFILE = 'hookrelay-dashboard-profile'
POLICY = 'hookrelay-dashboard-policy'
PROFILE_EXECUTORS = ('pkce-enforcer', 'reject-implicit-grant', 'reject-ropc-grant')
FORBIDDEN_EXECUTORS = ('secure-client-authenticator', 'holder-of-key-enforcer')
SECRET_KEYS = ('secret', 'password', 'credentials')
CLIENT_SESSION_LIMITS = {'client.session.idle.timeout': SESSIONS['ssoSessionIdleTimeout'],
                         'client.session.max.lifespan': SESSIONS['ssoSessionMaxLifespan']}
REALM_KEYS = frozenset((
    'accessTokenLifespan', 'bruteForceProtected', 'clientPolicies', 'clientProfiles', 'clientScopeMappings',
    'clients', 'defaultRole', 'defaultSignatureAlgorithm', 'displayName', 'duplicateEmailsAllowed',
    'editUsernameAllowed', 'enabled', 'failureFactor', 'loginWithEmailAllowed', 'maxDeltaTimeSeconds',
    'maxFailureWaitSeconds', 'organizationsEnabled', 'passwordPolicy', 'permanentLockout', 'realm',
    'refreshTokenMaxReuse', 'registrationAllowed', 'registrationEmailAsUsername', 'rememberMe',
    'requiredActions', 'resetPasswordAllowed', 'revokeRefreshToken', 'roles', 'sslRequired',
    'ssoSessionIdleTimeout', 'ssoSessionMaxLifespan', 'verifyEmail', 'waitIncrementSeconds'))
CLIENT_KEYS = frozenset((
    'attributes', 'bearerOnly', 'clientAuthenticatorType', 'clientId', 'consentRequired', 'defaultClientScopes',
    'directAccessGrantsEnabled', 'enabled', 'frontchannelLogout', 'fullScopeAllowed', 'implicitFlowEnabled',
    'name', 'optionalClientScopes', 'protocol', 'protocolMappers', 'publicClient', 'redirectUris',
    'serviceAccountsEnabled', 'standardFlowEnabled', 'webOrigins'))
REFUSED_KEYS = ('identityProviders', 'identityProviderMappers', 'components', 'authenticationFlows',
                'authenticatorConfig', 'clientScopes')
PROTOCOL_MAPPERS = {'hookrelay-dashboard': ['hookrelay-api-audience']}


def clients(realm):
    return {client.get('clientId'): client for client in realm.get('clients') or []}


def check_settings(realm, profile):
    found = []
    expected = dict(REALM_SETTINGS, verifyEmail=VERIFY_EMAIL[profile])
    for key, value in expected.items():
        if realm.get(key) != value:
            found.append(Violation('realm-settings', f'{key} is {realm.get(key)!r}, expected {value!r}'))
    for key, value in BRUTE_FORCE.items():
        if realm.get(key) != value:
            found.append(Violation('brute-force', f'{key} is {realm.get(key)!r}, expected {value!r}'))
    if realm.get('passwordPolicy') != PASSWORD_POLICY:
        found.append(Violation('password-policy', f'passwordPolicy is {realm.get("passwordPolicy")!r}'))
    lifespan = realm.get('accessTokenLifespan')
    if not isinstance(lifespan, int) or not 0 < lifespan <= MAX_ACCESS_TOKEN_SECONDS:
        found.append(Violation('token-lifetimes', f'accessTokenLifespan is {lifespan!r}, expected 1 to {MAX_ACCESS_TOKEN_SECONDS}'))
    for key, value in SESSIONS.items():
        if realm.get(key) != value:
            found.append(Violation('token-lifetimes', f'{key} is {realm.get(key)!r}, expected {value!r}'))
    for client_id, client in clients(realm).items():
        attributes = client.get('attributes') or {}
        override = attributes.get('access.token.lifespan')
        if override not in (None, '') and (not str(override).isdigit() or int(override) > MAX_ACCESS_TOKEN_SECONDS):
            found.append(Violation('token-lifetimes', f'{client_id} access.token.lifespan is {override!r}'))
        found += client_session_violations(client_id, attributes)
    return found


def client_session_violations(client_id, attributes):
    """Client-level session overrides: never longer than the realm's approved lifetimes, never offline."""
    found = []
    for key, value in attributes.items():
        if not key.startswith(('client.session.', 'client.offline.session.')):
            continue
        limit = CLIENT_SESSION_LIMITS.get(key)
        if key.startswith('client.offline.session.'):
            if value not in (None, ''):
                found.append(Violation('token-lifetimes', f'{client_id} {key} is {value!r}; no client is '
                                                          'granted offline access'))
        elif limit is None:
            found.append(Violation('token-lifetimes', f'{client_id} {key} is not an approved session attribute'))
        elif value not in (None, '') and (not str(value).isdigit() or not 0 < int(value) <= limit):
            found.append(Violation('token-lifetimes', f'{client_id} {key} is {value!r}, expected 1 to {limit} '
                                                      '(or empty to inherit the realm value)'))
    return found


def check_keys(realm):
    """Only the approved realm and client keys: anything else could add a login path or a claim."""
    found = []
    for key in realm:
        if key in REFUSED_KEYS or key.endswith('Flow'):
            found.append(Violation('realm-keys', f'{key} is refused: identity brokering, authentication flows, '
                                                 'components and client scopes are not part of the A.1 realm'))
        elif key not in REALM_KEYS:
            found.append(Violation('realm-keys', f'{key} is not an approved realm key'))
    for client_id, client in clients(realm).items():
        for key in client:
            if key == 'authenticationFlowBindingOverrides':
                found.append(Violation('realm-keys', f'{client_id} {key} is refused: the client must use the '
                                                     "realm's built-in flows"))
            elif key not in CLIENT_KEYS:
                found.append(Violation('realm-keys', f'{client_id} {key} is not an approved client key'))
    return found


def check_default_roles(realm):
    name = (realm.get('defaultRole') or {}).get('name')
    roles = {role.get('name'): role for role in (realm.get('roles') or {}).get('realm') or []}
    role = roles.get(name)
    if name != f'default-roles-{realm.get("realm")}' or role is None:
        return [Violation('default-roles', f'default role {name!r} is not defined in roles.realm')]
    if 'offline_access' in ((role.get('composites') or {}).get('realm') or []):
        return [Violation('default-roles', f'{name} grants offline_access')]
    return []


def check_required_actions(realm):
    found = []
    actions = {action.get('alias'): action for action in realm.get('requiredActions') or []}
    for alias in ENABLED_ACTIONS:
        action = actions.get(alias)
        if not action or action.get('enabled') is not True or action.get('defaultAction') is not False:
            found.append(Violation('required-actions', f'{alias} must be enabled and not a default action'))
    for alias in COOLDOWN_ACTIONS:
        value = ((actions.get(alias) or {}).get('config') or {}).get(COOLDOWN_KEY)
        if value != COOLDOWN_SECONDS:
            found.append(Violation('required-actions',
                                   f'{alias} config {COOLDOWN_KEY} is {value!r}, expected {COOLDOWN_SECONDS!r}'))
    for alias in DISABLED_ACTIONS:
        action = actions.get(alias)
        if not action or action.get('enabled') is not False:
            found.append(Violation('required-actions', f'{alias} must be present and disabled'))
    return found


def check_dashboard(realm, profile):
    found = []

    def require(condition, detail):
        if not condition:
            found.append(Violation('dashboard-client', detail))

    client = clients(realm).get('hookrelay-dashboard')
    if client is None:
        return [Violation('dashboard-client', 'client hookrelay-dashboard is missing')]
    origin = DASHBOARD_ORIGINS[profile]
    attributes = client.get('attributes') or {}
    require(client.get('publicClient') is False and client.get('bearerOnly') is not True,
            'hookrelay-dashboard must be a confidential client')
    require(client.get('clientAuthenticatorType') == 'client-secret',
            f'clientAuthenticatorType is {client.get("clientAuthenticatorType")!r}, expected client-secret (D-A15)')
    for key, value in (('standardFlowEnabled', True), ('implicitFlowEnabled', False),
                       ('directAccessGrantsEnabled', False), ('serviceAccountsEnabled', False),
                       ('frontchannelLogout', False), ('fullScopeAllowed', False), ('enabled', True)):
        require(client.get(key) is value, f'{key} is {client.get(key)!r}, expected {value!r}')
    require(attributes.get('pkce.code.challenge.method') == 'S256', 'pkce.code.challenge.method is not S256')
    require(attributes.get(POLICY_MARKER[0]) == POLICY_MARKER[1],
            f'the client-policy marker {POLICY_MARKER[0]}={POLICY_MARKER[1]} is missing')
    require(client.get('redirectUris') == [f'{origin}/auth/callback'],
            f'redirectUris {client.get("redirectUris")!r}, expected exactly [{origin}/auth/callback]')
    require(attributes.get('post.logout.redirect.uris') == f'{origin}/signed-out',
            f'post.logout.redirect.uris {attributes.get("post.logout.redirect.uris")!r}, expected exactly {origin}/signed-out')
    require(client.get('webOrigins') == [], f'webOrigins {client.get("webOrigins")!r}, expected []')
    require(client.get('defaultClientScopes') == ['basic', 'profile', 'email'],
            f'defaultClientScopes {client.get("defaultClientScopes")!r}, expected [basic, profile, email] '
            '(basic carries the sub claim of access tokens)')
    require(client.get('optionalClientScopes') == [],
            f'optionalClientScopes {client.get("optionalClientScopes")!r}, expected [] (no offline_access)')
    audience = [mapper for mapper in client.get('protocolMappers') or []
                if mapper.get('name') == 'hookrelay-api-audience']
    config = (audience[0].get('config') or {}) if audience else {}
    require(len(audience) == 1 and audience[0].get('protocolMapper') == 'oidc-audience-mapper'
            and config.get('included.custom.audience') == 'hookrelay-api'
            and config.get('access.token.claim') == 'true' and config.get('id.token.claim') == 'false',
            'no oidc-audience-mapper hookrelay-api-audience adding hookrelay-api to access tokens only')
    return found


def check_backend_admin(realm):
    found = []
    client = clients(realm).get('hookrelay-backend-admin')
    if client is None:
        return [Violation('backend-admin', 'client hookrelay-backend-admin is missing')]
    for key, value in (('publicClient', False), ('serviceAccountsEnabled', True), ('standardFlowEnabled', False),
                       ('directAccessGrantsEnabled', False), ('implicitFlowEnabled', False)):
        if client.get(key) is not value:
            found.append(Violation('backend-admin', f'{key} is {client.get(key)!r}, expected {value!r}'))
    if client.get('clientAuthenticatorType') != 'client-secret':
        found.append(Violation('backend-admin', 'clientAuthenticatorType is not client-secret'))
    if client.get('redirectUris'):
        found.append(Violation('backend-admin', f'redirectUris {client.get("redirectUris")!r}, expected none'))
    if client.get('fullScopeAllowed') is not False:
        found.append(Violation('backend-admin', 'fullScopeAllowed must be false: the token carries only the mapped roles'))
    if client.get('defaultClientScopes') != ['basic', 'kc-admin-api']:
        found.append(Violation('backend-admin', f'defaultClientScopes {client.get("defaultClientScopes")!r}, '
                                                'expected [basic, kc-admin-api]'))
    mappings = (realm.get('clientScopeMappings') or {}).get('realm-management') or []
    scoped = [mapping for mapping in mappings if mapping.get('client') == 'hookrelay-backend-admin']
    if len(scoped) != 1 or sorted(scoped[0].get('roles') or []) != ['manage-users', 'view-users']:
        found.append(Violation('backend-admin', 'role scope must be exactly realm-management/manage-users and view-users'))
    others = [mapping.get('client') for mapping in mappings if mapping.get('client') != 'hookrelay-backend-admin']
    if others or set(realm.get('clientScopeMappings') or {}) - {'realm-management'}:
        found.append(Violation('backend-admin', f'unexpected client scope mappings: {others or sorted(realm["clientScopeMappings"])}'))
    return found


def check_clients(realm):
    found = []
    admin_cli = clients(realm).get('admin-cli')
    if admin_cli is None:
        found.append(Violation('admin-cli', 'admin-cli is missing: a new realm would allow its password grant'))
    elif admin_cli.get('directAccessGrantsEnabled') is not False or admin_cli.get('publicClient') is not True:
        found.append(Violation('admin-cli', 'admin-cli must be public with directAccessGrantsEnabled false'))
    for client_id, client in clients(realm).items():
        if client.get('implicitFlowEnabled') is not False:
            found.append(Violation('grant-types', f'{client_id} enables (or does not disable) the implicit flow'))
        if client.get('publicClient') is not False and client_id != 'admin-cli':
            found.append(Violation('grant-types', f'{client_id} is a public client'))
        uris = list(client.get('redirectUris') or [])
        uris += [uri for uri in str((client.get('attributes') or {}).get('post.logout.redirect.uris') or '').split('##') if uri]
        for uri in uris:
            if '*' in uri or uri == '+':
                found.append(Violation('redirect-uris', f'{client_id} redirect URI {uri!r} is a wildcard'))
        marked = (client.get('attributes') or {}).get(POLICY_MARKER[0])
        if marked is not None and client_id != 'hookrelay-dashboard':
            found.append(Violation('client-policies', f'{client_id} carries the dashboard policy marker'))
        mappers = [mapper.get('name') for mapper in client.get('protocolMappers') or []]
        expected = PROTOCOL_MAPPERS.get(client_id, [])
        if mappers != expected:
            found.append(Violation('protocol-mappers', f'{client_id} protocol mappers {mappers}, expected {expected}'))
    return found


def check_client_policies(realm):
    found = []

    def problem(detail):
        found.append(Violation('client-policies', detail))

    profiles = (realm.get('clientProfiles') or {}).get('profiles') or []
    policies = (realm.get('clientPolicies') or {}).get('policies') or []
    if [profile.get('name') for profile in profiles] != [PROFILE]:
        problem(f'profiles {[profile.get("name") for profile in profiles]}, expected exactly [{PROFILE}]')
    for profile in profiles:
        executors = [executor.get('executor') for executor in profile.get('executors') or []]
        if profile.get('name') == PROFILE and sorted(executors) != sorted(PROFILE_EXECUTORS):
            problem(f'{PROFILE} executors {executors}, expected {list(PROFILE_EXECUTORS)}')
        for executor in profile.get('executors') or []:
            if executor.get('executor') in FORBIDDEN_EXECUTORS:
                problem(f'executor {executor.get("executor")} would reject the client secret or require mTLS (D-A15)')
            if (executor.get('configuration') or {}).get('auto-configure') != 'false':
                problem(f'executor {executor.get("executor")} needs configuration auto-configure "false"')
    if [policy.get('name') for policy in policies] != [POLICY]:
        problem(f'policies {[policy.get("name") for policy in policies]}, expected exactly [{POLICY}]')
    for policy in policies:
        referenced = policy.get('profiles') or []
        if any(name.startswith(('oauth-2-1', 'fapi')) for name in referenced):
            problem(f'policy {policy.get("name")} applies a built-in profile {referenced} (D-A15)')
        if policy.get('name') != POLICY:
            continue
        if policy.get('enabled') is not True or referenced != [PROFILE]:
            problem(f'{POLICY} must be enabled and apply exactly [{PROFILE}]')
        conditions = policy.get('conditions') or []
        configuration = (conditions[0].get('configuration') or {}) if len(conditions) == 1 else {}
        try:
            attributes = json.loads(configuration.get('attributes') or '[]')
        except ValueError:
            attributes = None
        if (len(conditions) != 1 or conditions[0].get('condition') != 'client-attributes'
                or configuration.get('is-negative-logic') is not False
                or attributes != [{'key': POLICY_MARKER[0], 'value': POLICY_MARKER[1]}]):
            problem(f'{POLICY} must have exactly one client-attributes condition matching '
                    f'{POLICY_MARKER[0]}={POLICY_MARKER[1]}')
    return found


def secret_values(node, path=''):
    """Paths of every key that names a secret and carries a value."""
    found = []
    if isinstance(node, dict):
        for key, value in node.items():
            where = f'{path}.{key}' if path else key
            name = str(key).lower()
            if (name in SECRET_KEYS or name.endswith(('secret', 'password'))) and value not in (None, '', [], {}):
                found.append(where)
            found.extend(secret_values(value, where))
    elif isinstance(node, list):
        for index, item in enumerate(node):
            found.extend(secret_values(item, f'{path}[{index}]'))
    return found


def check_secrets(realm):
    found = [Violation('no-secrets', f'{where} has a value; secrets are set by configure-realm.sh')
             for where in secret_values(realm)]
    if realm.get('users'):
        found.append(Violation('no-secrets', 'the realm file defines users'))
    return found


def display_name(profile):
    """The name a realm file must carry: the render token in the template, the registry's in the local file."""
    return BRAND_TOKEN if profile == 'deploy' else brand_registry.load_brand()['productName']


def check_brand_names(realm, profile):
    name = display_name(profile)
    problems = []
    if realm.get('displayName') != name:
        problems.append(Violation('brand-names', f'displayName must be {name!r}'))
    for client_id, pattern in CLIENT_NAMES.items():
        found = clients(realm).get(client_id)
        if found is not None and found.get('name') != pattern.format(name=name):
            problems.append(Violation('brand-names', f'{client_id}: name must be {pattern.format(name=name)!r}'))
    return problems


def check_realm(realm, profile):
    """Every rule for one parsed realm file; profile is deploy or local."""
    if not isinstance(realm, dict):
        return [Violation('realm-settings', 'the file is not a JSON object')]
    return (check_keys(realm) + check_settings(realm, profile) + check_default_roles(realm) + check_required_actions(realm)
            + check_dashboard(realm, profile) + check_backend_admin(realm) + check_clients(realm)
            + check_client_policies(realm) + check_secrets(realm) + check_brand_names(realm, profile))


def check_local_drift(template, local):
    """The local file must equal the template apart from its two local exemptions."""
    name = display_name('local')
    template = json.loads(json.dumps(template).replace(BRAND_TOKEN, json.dumps(name)[1:-1]))
    normalised = json.loads(json.dumps(local).replace(DASHBOARD_ORIGINS['local'], DASHBOARD_ORIGINS['deploy']))
    normalised['verifyEmail'] = template.get('verifyEmail')
    if normalised != template:
        return [Violation('local-drift', 'differs from the template beyond the dashboard origin and verifyEmail')]
    return []


def load(path):
    return json.loads(path.read_text(encoding='utf-8'))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--file', type=Path, help='check one file instead of the repository realm files')
    parser.add_argument('--profile', choices=sorted(DASHBOARD_ORIGINS), default='deploy')
    args = parser.parse_args(argv)
    targets = [(args.file, args.profile)] if args.file else [(TEMPLATE, 'deploy'), (LOCAL, 'local')]
    problems = []
    for path, profile in targets:
        try:
            problems += [(path, violation) for violation in check_realm(load(path), profile)]
        except (OSError, ValueError) as error:
            problems.append((path, Violation('realm-settings', f'cannot read the file: {error}')))
    if not args.file:
        try:
            problems += [(LOCAL, violation) for violation in check_local_drift(load(TEMPLATE), load(LOCAL))]
        except (OSError, ValueError):
            pass
    for path, violation in problems:
        print(f'{path.relative_to(ROOT) if path.is_relative_to(ROOT) else path}: {violation.rule}: {violation.detail}')
    if problems:
        return 1
    print(f'check-keycloak-realm: {len(targets)} realm file(s) comply with the A.1 realm policy')
    return 0


if __name__ == '__main__':
    sys.exit(main())
