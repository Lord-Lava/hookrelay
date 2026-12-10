import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { deactivationSentence } from '#lib/offboarding-form-state.ts';
import { deactivateFromForm } from '#server/dal/organization-actions.ts';
import type { DeactivationActionContext } from '#server/dal/organization-actions.ts';
import { actionEntry } from '#server/log.ts';

import { TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeAnswer, FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// Organization deactivation (docs/FRONTEND_PLAN.md F.7 H and I; design E.5), run with the BFF's
// real logger and backend client against a fake console API: the typed name is compared with the
// organization's current name before any deactivation call, the backend's own refusals (a name
// changed meanwhile, an admin's crafted call) are shown, and success reports what was revoked.

const ORGANIZATION_ID = '5f0c3b9e-8d7a-4c1b-9e2f-1a2b3c4d5e6f';
const ORGANIZATION = { id: ORGANIZATION_ID, name: 'Acme Payments', role: 'owner', createdAt: '2026-12-08T10:15:30.123456Z' };
const PATH = `/v1/console/organizations/${ORGANIZATION_ID}`;

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let lines: string[];

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

beforeEach(() => {
  consoleApi.requests.length = 0;
  lines = [];
});

function context(): DeactivationActionContext {
  const bff = testBff(oidc, { clock: new TestClock().now, write: (line) => lines.push(line) }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
  return {
    call: (request) => bff.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-deactivate-1' }),
    requestId: 'req-deactivate-1',
    log: (outcome, status) => bff.log.request(actionEntry(outcome, status, 'req-deactivate-1', 0)),
  };
}

function form(confirmation: string): FormData {
  const data = new FormData();
  data.set('confirmation', confirmation);
  return data;
}

/** The organization (named `name`) answers GET; `deactivate` answers the POST. */
function routes(deactivate: FakeAnswer, name = ORGANIZATION.name): void {
  consoleApi.answer = ({ method, url }) => {
    if (method === 'GET' && url === PATH) {
      return { status: 200, json: { ...ORGANIZATION, name } };
    }
    return method === 'POST' && url === `${PATH}/deactivate` ? deactivate : undefined;
  };
}

function posts(): string[] {
  return consoleApi.requests.filter((request) => request.method === 'POST').map((request) => request.body);
}

// ==================== TYPED NAME TESTS ====================

describe('deactivation confirmation', () => {
  const wrong: ReadonlyArray<readonly [label: string, typed: string]> = [
    ['empty', ''],
    ['another name', 'Acme Payment'],
    ['other case', 'acme payments'],
    ['the ID', ORGANIZATION_ID],
  ];
  for (const [label, typed] of wrong) {
    test(`givenOwner_whenDeactivatingWithWrongName_thenFieldErrorAndNoDeactivationCall (${label})`, async () => {
      // Given
      routes({ status: 200, json: { deactivatedAt: '2026-12-09T10:00:00Z', revokedApiKeys: 1, revokedInvitations: 0 } });

      // When
      const state = await deactivateFromForm(context(), ORGANIZATION_ID, form(typed));

      // Then: the field error, the typed text kept, and no POST
      assert.deepEqual(state, { status: 'error', fieldErrors: { confirmation: 'Type the text exactly as shown.' }, values: { confirmation: typed } });
      assert.deepEqual(posts(), []);
    });
  }

  // The backend compares `confirmName.strip()` (Java) with the stored name exactly; Java's strip()
  // keeps the no-break spaces U+00A0, U+2007 and U+202F, which JavaScript's trim() removes.
  const NO_BREAK_SPACES: ReadonlyArray<readonly [label: string, space: string]> = [
    ['U+00A0', '\u00A0'],
    ['U+202F', '\u202F'],
    ['U+2007', '\u2007'],
  ];
  for (const [label, space] of NO_BREAK_SPACES) {
    test(`givenStoredNameEndingInNoBreakSpace_whenTypedExactly_thenDeactivatedWithTheNameAsTyped (${label})`, async () => {
      // Given
      const name = `Acme Payments${space}`;
      routes({ status: 200, json: { deactivatedAt: '2026-12-09T10:00:00Z', revokedApiKeys: 0, revokedInvitations: 0 } }, name);

      // When: the name with surrounding ASCII spaces, which both sides strip
      const state = await deactivateFromForm(context(), ORGANIZATION_ID, form(` ${name} `));

      // Then
      assert.equal(state.status, 'success');
      assert.deepEqual(posts().map((body) => JSON.parse(body) as unknown), [{ confirmName: ` ${name} ` }]);
    });

    test(`givenStoredNameEndingInNoBreakSpace_whenTypedWithoutIt_thenFieldErrorAndNoDeactivationCall (${label})`, async () => {
      // Given
      routes({ status: 200, json: { deactivatedAt: '2026-12-09T10:00:00Z', revokedApiKeys: 0, revokedInvitations: 0 } }, `Acme Payments${space}`);

      // When
      const state = await deactivateFromForm(context(), ORGANIZATION_ID, form('Acme Payments'));

      // Then
      assert.deepEqual(state.fieldErrors, { confirmation: 'Type the text exactly as shown.' });
      assert.deepEqual(posts(), []);
    });

    test(`givenNameTypedWithTrailingNoBreakSpace_whenDeactivating_thenFieldErrorAsTheBackendWouldRefuse (${label})`, async () => {
      // Given
      routes({ status: 200, json: { deactivatedAt: '2026-12-09T10:00:00Z', revokedApiKeys: 0, revokedInvitations: 0 } });

      // When
      const state = await deactivateFromForm(context(), ORGANIZATION_ID, form(`Acme Payments${space}`));

      // Then
      assert.deepEqual(state.fieldErrors, { confirmation: 'Type the text exactly as shown.' });
      assert.deepEqual(posts(), []);
    });
  }

  test('givenNameTypedWithTrailingInformationSeparator_whenDeactivating_thenAcceptedAsJavaStripsIt', async () => {
    // Given: U+001F is white space to Java's strip() and not to JavaScript's trim()
    routes({ status: 200, json: { deactivatedAt: '2026-12-09T10:00:00Z', revokedApiKeys: 0, revokedInvitations: 0 } });

    // When
    const state = await deactivateFromForm(context(), ORGANIZATION_ID, form('Acme Payments\u001F'));

    // Then
    assert.equal(state.status, 'success');
    assert.deepEqual(posts().map((body) => JSON.parse(body) as unknown), [{ confirmName: 'Acme Payments\u001F' }]);
  });

  test('givenNoOrganizationInPath_whenDeactivating_thenRefusedWithoutBackendCall', async () => {
    // When
    const state = await deactivateFromForm(context(), null, form('Acme Payments'));

    // Then
    assert.equal(state.status, 'error');
    assert.deepEqual(consoleApi.requests, []);
  });
});

// ==================== DEACTIVATION TESTS ====================

describe('deactivation', () => {
  test('givenOwnerAndExactName_whenDeactivating_thenConfirmNameSentAndRevocationsReported', async () => {
    // Given
    routes({ status: 200, json: { deactivatedAt: '2026-12-09T10:00:00Z', revokedApiKeys: 3, revokedInvitations: 1 } });

    // When
    const state = await deactivateFromForm(context(), ORGANIZATION_ID, form(' Acme Payments '));

    // Then: the name as typed; the backend strips it as the pre-check did
    assert.deepEqual(posts().map((body) => JSON.parse(body) as unknown), [{ confirmName: ' Acme Payments ' }]);
    assert.deepEqual(state, { status: 'success', deactivated: { organizationName: 'Acme Payments', revokedApiKeys: 3, revokedInvitations: 1 } });
    assert.equal(
      deactivationSentence({ organizationName: 'Acme Payments', revokedApiKeys: 3, revokedInvitations: 1 }),
      'Acme Payments is deactivated. 3 API keys and 1 invitation were revoked. Deliveries already queued still complete.',
    );
  });

  test('givenAdminCraftedCall_whenDeactivating_thenBackend403Shown', async () => {
    // Given: the BFF does not decide the role; the backend refuses ORG_DEACTIVATE to an admin
    routes({ status: 403, problem: { type: 'urn:hookrelay:problem:insufficient-role', detail: 'Insufficient role' } });

    // When
    const state = await deactivateFromForm(context(), ORGANIZATION_ID, form('Acme Payments'));

    // Then
    assert.equal(posts().length, 1);
    assert.equal(state.message, 'You do not have permission. Your role does not allow this action.');
  });

  test('givenNameChangedMeanwhile_whenBackendRefuses_thenFieldError', async () => {
    // Given: the backend compares confirmName again under the organization's lock
    routes({ status: 400, problem: { detail: 'The confirmation does not match the organization name' } });

    // When
    const state = await deactivateFromForm(context(), ORGANIZATION_ID, form('Acme Payments'));

    // Then
    assert.deepEqual(state.fieldErrors, { confirmation: 'Type the text exactly as shown.' });
  });

  test('givenDeactivationQuotaUsed_whenDeactivating_thenWaitMessage', async () => {
    // Given
    routes({ status: 429, problem: {}, retryAfter: '1' });

    // When
    const state = await deactivateFromForm(context(), ORGANIZATION_ID, form('Acme Payments'));

    // Then: the shared tryAgainIn wording, in the singular
    assert.equal(state.message, 'Too many requests. Try again in 1 second.');
  });

  test('givenCounts_whenSentenceWritten_thenSingularAndPluralForms', () => {
    // Given / When / Then: design F.4 ("1 delivery" / "2 deliveries")
    assert.equal(
      deactivationSentence({ organizationName: 'Globex', revokedApiKeys: 1, revokedInvitations: 0 }),
      'Globex is deactivated. 1 API key and 0 invitations were revoked. Deliveries already queued still complete.',
    );
  });
});
