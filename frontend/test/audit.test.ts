import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { auditFilterChoices, auditFirstPageHref, auditListView, auditProjectOptions, checkAuditQuery, parseAuditFilters } from '#lib/audit-filters.ts';
import { auditActionLabel, auditActorLabel, auditDetailsText, auditTargetLabel } from '#lib/labels.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { AUDIT_PAGE_LIMIT, listAuditEvents } from '#server/dal/audit.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

import { TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';
import { brand } from '#lib/brand.ts';

// The audit log (docs/FRONTEND_PLAN.md F.7 H; design E.19 and F.7): the request carries limit=50
// and the project filter, the answer is validated and bounded, the filter is checked before any
// request, and actors and actions are labelled as the design says.

const ORGANIZATION_ID = '5f0c3b9e-8d7a-4c1b-9e2f-1a2b3c4d5e6f';
const PROJECT_ID = '9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b';
const EVENT = {
  id: '7c4d2e10-8a3b-4f5c-9e61-0b2d4a6c8e1f',
  action: 'MEMBERSHIP_ROLE_CHANGED',
  targetType: 'MEMBERSHIP',
  targetId: '5d1c44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b',
  projectId: null,
  actor: { type: 'USER', userId: '0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d', email: 'ana@acme.example' },
  details: { from: 'admin', to: 'developer' },
  requestId: 'req-1234567890',
  createdAt: '2026-12-08T10:15:30.123456Z',
};

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let call: ConsoleCaller;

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
  const bff = testBff(oidc, { clock: new TestClock().now }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
  call = (request) => bff.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-audit-1' });
});

function answerWith(events: unknown[], nextCursor: string | null = null): void {
  consoleApi.answer = ({ method, url }) =>
    method === 'GET' && url.startsWith(`/v1/console/organizations/${ORGANIZATION_ID}/audit-events?`) ? { status: 200, json: { events, nextCursor } } : undefined;
}

// ==================== REQUEST TESTS ====================

describe('audit log requests', () => {
  test('givenFirstPage_whenListed_thenLimitFiftySentAndRowsMapped', async () => {
    // Given
    answerWith([EVENT], 'b3BhcXVl_Y3Vyc29y-2');

    // When
    const result = await listAuditEvents(call, ORGANIZATION_ID, { limit: AUDIT_PAGE_LIMIT });

    // Then
    assert.deepEqual(consoleApi.requests.map((request) => request.url), [`/v1/console/organizations/${ORGANIZATION_ID}/audit-events?limit=50`]);
    assert.deepEqual(result.ok ? result.value.events[0]?.details : null, [['from', 'admin'], ['to', 'developer']]);
    assert.equal(result.ok ? result.value.nextCursor : null, 'b3BhcXVl_Y3Vyc29y-2');
  });

  test('givenProjectFilterAndCursor_whenListed_thenCursorPassedUnchangedWithTheFilter', async () => {
    // Given
    answerWith([]);

    // When
    await listAuditEvents(call, ORGANIZATION_ID, { limit: 50, cursor: 'b3BhcXVl_Y3Vyc29y-2', projectId: PROJECT_ID.toUpperCase() });

    // Then
    assert.deepEqual(consoleApi.requests.map((request) => request.url), [
      `/v1/console/organizations/${ORGANIZATION_ID}/audit-events?limit=50&cursor=b3BhcXVl_Y3Vyc29y-2&projectId=${PROJECT_ID}`,
    ]);
  });

  test('givenProjectIdNotUuid_whenListed_thenRefusedBeforeAnyRequest', async () => {
    // When / Then
    await assert.rejects(listAuditEvents(call, ORGANIZATION_ID, { limit: 50, projectId: "x' OR 1=1" }), TypeError);
    assert.deepEqual(consoleApi.requests, []);
  });

  const outside: ReadonlyArray<readonly [label: string, event: unknown]> = [
    ['more than 16 details', { ...EVENT, details: Object.fromEntries(Array.from({ length: 17 }, (_, index) => [`k${index}`, 'v'])) }],
    ['a detail value over 200 characters', { ...EVENT, details: { reason: 'r'.repeat(201) } }],
    ['a detail that is not text', { ...EVENT, details: { count: 3 } }],
    ['an unknown actor type', { ...EVENT, actor: { ...EVENT.actor, type: 'ROBOT' } }],
  ];
  for (const [label, event] of outside) {
    test(`givenAnswerOutsideTheContract_whenListed_thenBackendError (${label})`, async () => {
      // Given
      answerWith([event]);

      // When / Then: the page shows the unexpected-error view instead of unbounded data
      await assert.rejects(listAuditEvents(call, ORGANIZATION_ID, { limit: 50 }), (error: unknown) => isBackendError(error) && error.failure === 'invalid_response');
    });
  }
});

// ==================== FILTER TESTS ====================

describe('audit log filter', () => {
  const invalid: ReadonlyArray<readonly [label: string, value: string | string[]]> = [
    ['not a UUID', 'checkout-api'],
    ['an injection attempt', "' OR 1=1 --"],
    ['repeated', [PROJECT_ID, PROJECT_ID]],
  ];
  for (const [label, value] of invalid) {
    test(`givenInvalidProjectFilter_whenValidated_thenFieldErrorAndNoRequest (${label})`, () => {
      // When
      const parsed = parseAuditFilters({ projectId: value });

      // Then
      assert.deepEqual(parsed, { ok: false, errors: { projectId: 'Choose a project from the list, or all projects.' } });
    });
  }

  test('givenEmptyOrNoFilter_whenValidated_thenEveryProject', () => {
    // When / Then
    assert.deepEqual(parseAuditFilters({}), { ok: true, value: {} });
    assert.deepEqual(parseAuditFilters({ projectId: '' }), { ok: true, value: {} });
    assert.deepEqual(parseAuditFilters({ projectId: PROJECT_ID.toUpperCase() }), { ok: true, value: { projectId: PROJECT_ID } });
  });
});

// ==================== PAGE QUERY TESTS ====================

describe('audit log page query', () => {
  const CURSOR = 'abc_DEF-123';

  const broken: ReadonlyArray<readonly [label: string, query: Record<string, string>]> = [
    ['a limit above 100', { limit: '500' }],
    ['a limit of 0', { limit: '0' }],
    ['a malformed cursor', { limit: '50', cursor: '%%%' }],
    ['a cursor of 129 characters', { limit: '50', cursor: 'a'.repeat(129) }],
  ];
  for (const [label, query] of broken) {
    test(`givenBrokenPageLink_whenQueryChecked_thenPageLinkInvalidAndNoFieldError (${label})`, () => {
      // When
      const checked = checkAuditQuery({ ...query, projectId: PROJECT_ID }, AUDIT_PAGE_LIMIT);

      // Then: no field holds the value, so the page offers the first page of the valid filter
      assert.deepEqual([checked.pageLinkInvalid, checked.fieldErrors, checked.limit, checked.filters], [true, {}, AUDIT_PAGE_LIMIT, { ok: true, value: { projectId: PROJECT_ID } }]);
    });
  }

  test('givenNextPageLink_whenQueryChecked_thenCursorLimitAndFilterKept', () => {
    // When
    const checked = checkAuditQuery({ limit: '50', cursor: CURSOR, projectId: PROJECT_ID }, AUDIT_PAGE_LIMIT);

    // Then
    assert.deepEqual([checked.pageLinkInvalid, checked.page, checked.filters], [false, { ok: true, value: { limit: 50, cursor: CURSOR } }, { ok: true, value: { projectId: PROJECT_ID } }]);
  });

  test('givenNoQuery_whenQueryChecked_thenFirstPageOfFifty', () => {
    // When / Then
    assert.deepEqual(checkAuditQuery({}, AUDIT_PAGE_LIMIT).page, { ok: true, value: { limit: 50 } });
  });

  test('givenInvalidFilterAndCursor_whenQueryChecked_thenFieldErrorAndPageLinkInvalid', () => {
    // When
    const checked = checkAuditQuery({ projectId: 'checkout-api', cursor: '%%%' }, AUDIT_PAGE_LIMIT);

    // Then
    assert.deepEqual([checked.pageLinkInvalid, checked.fieldErrors], [true, { projectId: 'Choose a project from the list, or all projects.' }]);
  });

  test('givenFilter_whenFirstPageLinked_thenLimitFilterAndListFragment', () => {
    // When / Then
    assert.equal(auditFirstPageHref('/organizations/o/audit', 50, { projectId: PROJECT_ID }), `/organizations/o/audit?limit=50&projectId=${PROJECT_ID}#audit-events`);
    assert.equal(auditFirstPageHref('/organizations/o/audit', 50, {}), '/organizations/o/audit?limit=50#audit-events');
  });
});

describe('audit log project choices', () => {
  const projects = [{ id: PROJECT_ID, label: 'checkout-api (Production)' }];

  test('givenListedProjectFiltered_whenOptionsBuilt_thenAllProjectsAndTheListOnly', () => {
    // When / Then
    assert.deepEqual(auditProjectOptions(projects, { projectId: PROJECT_ID }), [
      { value: '', label: 'All projects' },
      { value: PROJECT_ID, label: 'checkout-api (Production)' },
    ]);
  });

  test('givenUnlistedProjectFiltered_whenOptionsBuilt_thenItsIdIsAChoiceSoTheSelectShowsIt', () => {
    // Given: a valid project ID the list does not hold (deleted since, or a link from elsewhere)
    const other = '0d9e8f7a-6b5c-4d3e-8f1a-2b3c4d5e6f70';

    // When
    const options = auditProjectOptions(projects, { projectId: other });

    // Then
    assert.deepEqual(options.at(-1), { value: other, label: 'Project 0d9e8f7a…' });
    assert.equal(options.length, 3);
  });

  test('givenNoFilter_whenOptionsBuilt_thenNoExtraChoice', () => {
    // When / Then
    assert.equal(auditProjectOptions(projects, {}).length, 2);
  });
});

// ==================== PROJECT LIST AND EMPTY PAGE TESTS ====================

describe('audit log project list and empty pages', () => {
  test('givenProjectListUnavailable_whenFilterBuilt_thenProjectIdFieldWithTheRetryNote', () => {
    // When / Then: the ID field (null choices), flagged so the page offers to load the list again
    assert.deepEqual(auditFilterChoices(null), { choices: null, unavailable: true });
  });

  test('givenProjectsLoaded_whenFilterBuilt_thenChoicesOrTheIdFieldAbove100', () => {
    // Given
    const one = [{ id: PROJECT_ID, name: 'checkout-api', environment: 'production' as const }];
    const many = Array.from({ length: 101 }, (_, index) => ({ id: `${index}`, name: `p${index}`, environment: 'staging' as const }));

    // When / Then
    assert.deepEqual(auditFilterChoices(one), { choices: [{ id: PROJECT_ID, label: 'checkout-api (Production)' }], unavailable: false });
    assert.deepEqual(auditFilterChoices(many), { choices: null, unavailable: false });
  });

  const views: ReadonlyArray<readonly [label: string, page: { empty: boolean; cursor: string | undefined; filtered: boolean }, view: string]> = [
    ['an exhausted cursor with a filter', { empty: true, cursor: 'abc', filtered: true }, 'page-link-invalid'],
    ['an exhausted cursor without a filter', { empty: true, cursor: 'abc', filtered: false }, 'page-link-invalid'],
    ['an empty filtered first page', { empty: true, cursor: undefined, filtered: true }, 'filtered-empty'],
    ['an empty first page', { empty: true, cursor: undefined, filtered: false }, 'empty'],
    ['rows on a later filtered page', { empty: false, cursor: 'abc', filtered: true }, 'list'],
  ];
  for (const [label, page, view] of views) {
    test(`givenLoadedPage_whenViewChosen_thenFirstPageOfferedForAnExhaustedCursor (${label})`, () => {
      // When / Then
      assert.equal(auditListView(page), view);
    });
  }
});

// ==================== LABEL TESTS ====================

describe('audit log labels', () => {
  const actors: ReadonlyArray<readonly [label: string, type: string, email: string | null, expected: string]> = [
    ['a user', 'USER', 'ana@acme.example', 'ana@acme.example'],
    ['a deleted user', 'USER', null, 'Deleted user'],
    ['the system', 'SYSTEM', null, brand.productName],
    ['the operator', 'OPERATOR', null, 'Operator'],
  ];
  for (const [label, type, email, expected] of actors) {
    test(`givenActor_whenLabelled_thenDesignWording (${label})`, () => {
      // When / Then: docs/FRONTEND_PLAN.md F.7 H
      assert.equal(auditActorLabel({ type, email }), expected);
    });
  }

  test('givenKnownAndUnknownActions_whenLabelled_thenSectionF7LabelOrRawCode', () => {
    // When / Then
    assert.deepEqual(auditActionLabel('ORGANIZATION_DEACTIVATED'), { label: 'Deactivated the organization', recognised: true });
    assert.deepEqual(auditActionLabel('USER_DELETED'), { label: 'Deleted their account', recognised: true });
    assert.deepEqual(auditActionLabel('BILLING_PLAN_CHANGED'), { label: 'BILLING_PLAN_CHANGED', recognised: false });
    assert.deepEqual(auditActionLabel('__proto__'), { label: '__proto__', recognised: false });
    assert.equal(auditTargetLabel('MEMBERSHIP'), 'Member');
    assert.equal(auditTargetLabel('BILLING_ACCOUNT'), 'BILLING_ACCOUNT');
    assert.equal(auditDetailsText([['from', 'admin'], ['to', 'developer']]), 'from admin to developer');
  });
});
