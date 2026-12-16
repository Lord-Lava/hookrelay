"""Unit tests for scripts/check-keycloak-realm.py (step A.1 of docs/AUTH_PLAN.md, J).

Each violation fixture is the committed beta template with one setting changed, so a test fails
only for the rule it names; the last tests check both committed realm files as they are."""
import copy
import importlib.util
import json
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'check_keycloak_realm', Path(__file__).with_name('check-keycloak-realm.py'))
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)

TEMPLATE = json.loads(check.TEMPLATE.read_text(encoding='utf-8'))
LOCAL = json.loads(check.LOCAL.read_text(encoding='utf-8'))


def template():
    return copy.deepcopy(TEMPLATE)


def client(realm, client_id):
    return next(item for item in realm['clients'] if item['clientId'] == client_id)


def rules(violations):
    return {violation.rule for violation in violations}


class CheckKeycloakRealmTest(unittest.TestCase):

    # ==================== GRANT TYPES AND PKCE ====================

    def test_givenRealmWithImplicitFlow_whenChecked_thenViolation(self):
        # Given
        realm = template()
        client(realm, 'hookrelay-dashboard')['implicitFlowEnabled'] = True

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('grant-types', rules(violations))
        self.assertIn('dashboard-client', rules(violations))

    def test_givenRealmWithoutPkceS256_whenChecked_thenViolation(self):
        for value in (None, '', 'plain'):
            with self.subTest(value=value):
                # Given
                realm = template()
                attributes = client(realm, 'hookrelay-dashboard')['attributes']
                if value is None:
                    attributes.pop('pkce.code.challenge.method')
                else:
                    attributes['pkce.code.challenge.method'] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn(check.Violation('dashboard-client', 'pkce.code.challenge.method is not S256'), violations)

    def test_givenAdminCliWithDirectAccessGrants_whenChecked_thenViolation(self):
        mutations = {
            'password grant on': lambda realm: client(realm, 'admin-cli').update(directAccessGrantsEnabled=True),
            'admin-cli left to the defaults': lambda realm: realm['clients'].remove(client(realm, 'admin-cli')),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('admin-cli', rules(violations))

    # ==================== REDIRECT URIS ====================

    def test_givenRealmWithWildcardRedirect_whenChecked_thenViolation(self):
        # Given
        realm = template()
        client(realm, 'hookrelay-dashboard')['redirectUris'] = ['@HOOKRELAY_DASHBOARD_ORIGIN@/*']

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('redirect-uris', rules(violations))
        self.assertIn('dashboard-client', rules(violations))

    def test_givenPostLogoutRedirectOtherThanSignedOut_whenChecked_thenViolation(self):
        for value in ('@HOOKRELAY_DASHBOARD_ORIGIN@/', '@HOOKRELAY_DASHBOARD_ORIGIN@/signed-out##https://evil.example/',
                      '+', 'https://app.example.com/signed-out', ''):
            with self.subTest(value=value):
                # Given
                realm = template()
                client(realm, 'hookrelay-dashboard')['attributes']['post.logout.redirect.uris'] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('dashboard-client', rules(violations))

    # ==================== DASHBOARD CLIENT ====================

    def test_givenDashboardClientWithoutBasicScope_whenChecked_thenViolation(self):
        # Given: without basic, Keycloak 25+ access tokens carry no sub claim
        realm = template()
        client(realm, 'hookrelay-dashboard')['defaultClientScopes'] = ['profile', 'email']

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('dashboard-client', rules(violations))

    def test_givenDashboardClientNotClientSecret_whenChecked_thenViolation(self):
        mutations = {
            'signed JWT authentication': lambda dashboard: dashboard.update(clientAuthenticatorType='client-jwt'),
            'public client': lambda dashboard: dashboard.update(publicClient=True),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(client(realm, 'hookrelay-dashboard'))

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('dashboard-client', rules(violations))

    def test_givenDashboardClientWithOfflineAccessScope_whenChecked_thenViolation(self):
        # Given
        realm = template()
        client(realm, 'hookrelay-dashboard')['optionalClientScopes'] = ['offline_access']

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('dashboard-client', rules(violations))

    def test_givenBackendAdminWithBroaderScope_whenChecked_thenViolation(self):
        mutations = {
            'full scope': lambda realm: client(realm, 'hookrelay-backend-admin').update(fullScopeAllowed=True),
            'realm admin role in scope': lambda realm: realm['clientScopeMappings']['realm-management'][0][
                'roles'].append('realm-admin'),
            'no Admin API audience': lambda realm: client(realm, 'hookrelay-backend-admin').update(
                defaultClientScopes=['basic']),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('backend-admin', rules(violations))

    # ==================== SECRETS ====================

    def test_givenRealmWithClientSecretValue_whenChecked_thenViolation(self):
        mutations = {
            'client secret': lambda realm: client(realm, 'hookrelay-dashboard').update(secret='not-a-real-secret'),
            'SMTP password': lambda realm: realm.update(smtpServer={'host': 'smtp.example.com', 'password': 'x'}),
            'user with credentials': lambda realm: realm.update(
                users=[{'username': 'a', 'credentials': [{'type': 'password', 'value': 'x'}]}]),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('no-secrets', rules(violations))

    # ==================== BRUTE FORCE AND LIFETIMES ====================

    def test_givenRealmWithoutBruteForceProtection_whenChecked_thenViolation(self):
        for key, value in (('bruteForceProtected', False), ('permanentLockout', True), ('failureFactor', 30)):
            with self.subTest(key=key):
                # Given
                realm = template()
                realm[key] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('brute-force', rules(violations))

    def test_givenRealmWithAccessTokenLifespanAbove300_whenChecked_thenViolation(self):
        mutations = {
            'realm lifespan': lambda realm: realm.update(accessTokenLifespan=301),
            'client override': lambda realm: client(realm, 'hookrelay-dashboard')['attributes'].update(
                {'access.token.lifespan': '3600'}),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('token-lifetimes', rules(violations))

    # ==================== EMAIL VERIFICATION AND REQUIRED ACTIONS ====================

    def test_givenBetaRealmWithoutEmailVerification_whenChecked_thenViolation(self):
        # Given
        realm = template()
        realm['verifyEmail'] = False

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn(check.Violation('realm-settings', 'verifyEmail is False, expected True'), violations)

    def test_givenRequiredActionChanged_whenChecked_thenViolation(self):
        for alias, key, value in (('UPDATE_EMAIL', 'enabled', False), ('VERIFY_EMAIL', 'enabled', False),
                                  ('CONFIGURE_TOTP', 'defaultAction', True), ('delete_account', 'enabled', True)):
            with self.subTest(alias=alias):
                # Given
                realm = template()
                next(action for action in realm['requiredActions'] if action['alias'] == alias)[key] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('required-actions', rules(violations))

    def test_givenEmailResendCooldownChanged_whenChecked_thenViolation(self):
        # Keycloak's default is 30 s; the realm raises it to 120 s for Verify Email and Update Email
        for alias, value in (('VERIFY_EMAIL', None), ('VERIFY_EMAIL', '30'), ('UPDATE_EMAIL', None),
                             ('UPDATE_EMAIL', '0'), ('UPDATE_EMAIL', 120)):
            with self.subTest(alias=alias, value=value):
                # Given
                realm = template()
                config = next(action for action in realm['requiredActions'] if action['alias'] == alias)['config']
                if value is None:
                    config.pop('emailResendCooldownSeconds')
                else:
                    config['emailResendCooldownSeconds'] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('required-actions', rules(violations))
                self.assertTrue([v for v in violations if 'emailResendCooldownSeconds' in v.detail and alias in v.detail])

    def test_givenDefaultRoleWithOfflineAccess_whenChecked_thenViolation(self):
        # Given
        realm = template()
        role = next(role for role in realm['roles']['realm'] if role['name'] == 'default-roles-hookrelay')
        role['composites']['realm'].append('offline_access')

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('default-roles', rules(violations))

    def test_givenClientSessionLifetimeOverride_whenChecked_thenViolation(self):
        # Given: client-level session attributes override the realm's approved SSO lifetimes (Q-A10)
        overrides = {
            'idle 30 days': ('client.session.idle.timeout', '2592000'),
            'idle 1 s over': ('client.session.idle.timeout', '1801'),
            'maximum 1 s over': ('client.session.max.lifespan', '43201'),
            'not a number': ('client.session.idle.timeout', 'forever'),
            'offline idle': ('client.offline.session.idle.timeout', '1800'),
            'offline maximum': ('client.offline.session.max.lifespan', '43200'),
            'unknown session attribute': ('client.session.remember.me.idle.timeout', '60'),
        }
        for label, (key, value) in overrides.items():
            for client_id in ('hookrelay-dashboard', 'hookrelay-backend-admin'):
                with self.subTest(label, client=client_id):
                    realm = template()
                    client(realm, client_id)['attributes'][key] = value

                    # When
                    violations = check.check_realm(realm, 'deploy')

                    # Then
                    self.assertIn('token-lifetimes', rules(violations))

    def test_givenClientSessionLifetimeWithinApprovedValues_whenChecked_thenNoViolation(self):
        for key, value in (('client.session.idle.timeout', '1800'), ('client.session.idle.timeout', '900'),
                           ('client.session.max.lifespan', '43200'), ('client.session.max.lifespan', '')):
            with self.subTest(key=key, value=value):
                # Given: a shorter client session than the realm's is allowed; an empty value inherits it
                realm = template()
                client(realm, 'hookrelay-dashboard')['attributes'][key] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertEqual([], violations)

    # ==================== REALM SURFACE: KEYS, FLOWS, PROVIDERS AND SCOPES ====================

    def test_givenRealmWithIdentityProviderTrustingEmail_whenChecked_thenViolation(self):
        # Given: a broker login would mark the email verified without HookRelay's verification step
        realm = template()
        realm['identityProviders'] = [{'alias': 'oidc-broker', 'providerId': 'oidc', 'enabled': True,
                                       'trustEmail': True, 'config': {'issuer': 'https://idp.example.com'}}]

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn(check.Violation('realm-keys', 'identityProviders is refused: identity brokering, '
                                                    'authentication flows, components and client scopes '
                                                    'are not part of the A.1 realm'), violations)

    def test_givenRealmWithFlowBinding_whenChecked_thenViolation(self):
        mutations = {
            'browserFlow': lambda realm: realm.update(browserFlow='evil-flow'),
            'firstBrokerLoginFlow': lambda realm: realm.update(firstBrokerLoginFlow='evil-flow'),
            'directGrantFlow': lambda realm: realm.update(directGrantFlow='evil-flow'),
            'authenticationFlows': lambda realm: realm.update(authenticationFlows=[
                {'alias': 'evil-flow', 'providerId': 'basic-flow', 'topLevel': True, 'authenticationExecutions': []}]),
            'authenticatorConfig': lambda realm: realm.update(authenticatorConfig=[{'alias': 'x', 'config': {}}]),
            'client flow override': lambda realm: client(realm, 'hookrelay-dashboard').update(
                authenticationFlowBindingOverrides={'browser': 'evil-flow'}),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('realm-keys', rules(violations))

    def test_givenRealmRedefiningBasicClientScope_whenChecked_thenViolation(self):
        # Given: the backend trusts email_verified for invitations; a hard-coded claim would forge it
        realm = template()
        realm['clientScopes'] = [{'name': 'basic', 'protocol': 'openid-connect', 'protocolMappers': [{
            'name': 'email verified', 'protocol': 'openid-connect', 'protocolMapper': 'oidc-hardcoded-claim-mapper',
            'config': {'claim.name': 'email_verified', 'claim.value': 'true', 'jsonType.label': 'boolean',
                       'access.token.claim': 'true'}}]}]

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('realm-keys', rules(violations))

    def test_givenClientWithExtraProtocolMapper_whenChecked_thenViolation(self):
        hardcoded = {'name': 'email verified', 'protocol': 'openid-connect',
                     'protocolMapper': 'oidc-hardcoded-claim-mapper',
                     'config': {'claim.name': 'email_verified', 'claim.value': 'true', 'access.token.claim': 'true'}}
        mutations = {
            'dashboard': lambda realm: client(realm, 'hookrelay-dashboard')['protocolMappers'].append(hardcoded),
            'backend admin': lambda realm: client(realm, 'hookrelay-backend-admin').update(protocolMappers=[hardcoded]),
            'admin-cli': lambda realm: client(realm, 'admin-cli').update(protocolMappers=[hardcoded]),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('protocol-mappers', rules(violations))

    def test_givenRealmWithKeyOutsideAllowlist_whenChecked_thenViolation(self):
        additions = {
            'components': {'org.keycloak.storage.UserStorageProvider': [{'name': 'ldap', 'providerId': 'ldap'}]},
            'identityProviderMappers': [{'name': 'm', 'identityProviderAlias': 'oidc-broker'}],
            'offlineSessionIdleTimeout': 31536000,
            'scopeMappings': [{'client': 'hookrelay-dashboard', 'roles': ['offline_access']}],
            'defaultDefaultClientScopes': ['offline_access'],
        }
        for key, value in additions.items():
            with self.subTest(key=key):
                # Given
                realm = template()
                realm[key] = value

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('realm-keys', rules(violations))

    def test_givenClientWithKeyOutsideAllowlist_whenChecked_thenViolation(self):
        # Given
        realm = template()
        client(realm, 'hookrelay-dashboard')['defaultRoles'] = ['offline_access']

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('realm-keys', rules(violations))

    # ==================== CLIENT POLICIES (D-A15) ====================

    def test_givenOauth21ConfidentialProfileApplied_whenChecked_thenViolation(self):
        mutations = {
            'built-in profile in the policy': lambda realm: realm['clientPolicies']['policies'][0]['profiles'].append(
                'oauth-2-1-for-confidential-client'),
            'secure-client-authenticator executor': lambda realm: realm['clientProfiles']['profiles'][0][
                'executors'].append({'executor': 'secure-client-authenticator', 'configuration': {
                    'allowed-client-authenticators': ['client-jwt', 'client-x509'], 'auto-configure': 'false'}}),
            'second policy with the built-in profile': lambda realm: realm['clientPolicies']['policies'].append(
                {'name': 'oauth21', 'enabled': True, 'conditions': [], 'profiles': ['oauth-2-1-for-confidential-client']}),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                # Given
                realm = template()
                mutate(realm)

                # When
                violations = check.check_realm(realm, 'deploy')

                # Then
                self.assertIn('client-policies', rules(violations))

    def test_givenPolicyMarkerOnAnotherClient_whenChecked_thenViolation(self):
        # Given
        realm = template()
        client(realm, 'hookrelay-backend-admin')['attributes']['hookrelay.client-policy'] = 'dashboard'

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('client-policies', rules(violations))

    def test_givenExecutorWithoutAutoConfigure_whenChecked_thenViolation(self):
        # Given: Keycloak 26.8.2 throws a NullPointerException on every client update when an executor
        # of an applied profile has no auto-configure value (seen with reject-ropc-grant)
        realm = template()
        realm['clientProfiles']['profiles'][0]['executors'][2]['configuration'] = {}

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('client-policies', rules(violations))

    # ==================== BRAND NAMES ====================

    def test_givenTemplateWithLiteralDisplayName_whenChecked_thenBrandNamesViolation(self):
        # Given: the template must take the name from the registry (render-realm.py's token)
        realm = template()
        realm['displayName'] = 'Literal Name'

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('brand-names', rules(violations))

    def test_givenClientNameWithoutBrandToken_whenChecked_thenBrandNamesViolation(self):
        # Given
        realm = template()
        client(realm, 'hookrelay-dashboard')['name'] = 'Literal dashboard'

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('brand-names', rules(violations))

    def test_givenLocalDisplayNameOtherThanTheRegistry_whenChecked_thenBrandNamesViolation(self):
        # Given
        local = copy.deepcopy(LOCAL)
        local['displayName'] = 'Other Name'

        # When
        violations = check.check_realm(local, 'local')

        # Then
        self.assertIn('brand-names', rules(violations))

    # ==================== REPOSITORY FILES ====================

    def test_givenRepositoryRealmFiles_whenChecked_thenNoViolation(self):
        # When
        violations = (check.check_realm(TEMPLATE, 'deploy') + check.check_realm(LOCAL, 'local')
                      + check.check_local_drift(TEMPLATE, LOCAL))

        # Then: the local file passes with its exemptions (verifyEmail false, http://localhost:3001)
        self.assertEqual([], violations)
        self.assertEqual(0, check.main([]))

    def test_givenLocalFileDiffersFromTemplate_whenChecked_thenDriftViolation(self):
        # Given
        local = copy.deepcopy(LOCAL)
        local['accessTokenLifespan'] = 120

        # When
        violations = check.check_local_drift(TEMPLATE, local)

        # Then
        self.assertIn('local-drift', rules(violations))


if __name__ == '__main__':
    unittest.main()
