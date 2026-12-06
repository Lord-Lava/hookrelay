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

    def test_givenDefaultRoleWithOfflineAccess_whenChecked_thenViolation(self):
        # Given
        realm = template()
        role = next(role for role in realm['roles']['realm'] if role['name'] == 'default-roles-hookrelay')
        role['composites']['realm'].append('offline_access')

        # When
        violations = check.check_realm(realm, 'deploy')

        # Then
        self.assertIn('default-roles', rules(violations))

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
