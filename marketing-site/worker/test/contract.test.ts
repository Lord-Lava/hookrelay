// The contract test (plan 11.4, AGENTS.md section 11): worker/openapi.yaml and the handlers agree.
// The documented paths and methods are exactly the route table's; for every operation, the statuses
// and problem codes that fixtures provoke are exactly the documented ones; success bodies have the
// documented fields only; every problem has the documented shape.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { ROUTES } from '../src/app.ts';
import { randomBytes } from '../src/crypto.ts';
import { TEST_TIME_HEADER } from '../src/end.ts';
import { MAX_EVENT_BYTES } from '../src/handlers/provider-events.ts';
import { Harness, ORIGIN } from './harness.ts';
import { signedEvent } from './provider.ts';
import { parseYaml, type Yaml } from './yaml.ts';

type Map = Record<string, Yaml>;
const spec = parseYaml(readFileSync(path.resolve(import.meta.dirname, '..', 'openapi.yaml'), 'utf8')) as Map;
const paths = spec.paths as Record<string, Map>;
const schemas = (spec.components as Map).schemas as Record<string, Map>;

function routePattern(template: string): RegExp {
  return new RegExp(`^${template.replace(/\{[^}]+\}/g, 'TOKEN')}$`);
}

test('givenContract_whenComparedWithRouteTable_thenSamePathsAndMethods', () => {
  const documented = Object.entries(paths).flatMap(([template, methods]) => Object.keys(methods).map((method) => `${method.toUpperCase()} ${template}`)).sort();
  const sample = (route: (typeof ROUTES)[number]) => Object.keys(paths).find((template) => route.pattern.test(template.replace('{oneClickToken}', 'u1.1.x.1.y')));
  const implemented = ROUTES.map((route) => `${route.method} ${sample(route)}`).sort();
  assert.deepEqual(implemented, documented);
  for (const template of Object.keys(paths)) assert.ok(routePattern(template), template);
});

type Fixture = () => Promise<Response>;

interface Operation {
  path: string;
  method: 'post' | 'get';
  fixtures: (h: Harness) => Promise<Fixture[]>;
  /** Builds a valid request with the given headers (for the guard fixtures). */
  valid?: (h: Harness) => Promise<{ path: string; body: string }>;
  /** The harness configuration the operation needs. */
  env?: Record<string, unknown>;
}

const json = (h: Harness, route: string, body: unknown, headers: Record<string, string> = {}) => () => h.post(route, body, headers);
const raw = (h: Harness, route: string, body: string, headers: Record<string, string>) => () => h.fetch(h.request(route, { body, headers }));

async function confirmed(h: Harness): Promise<{ followUpToken: string; confirmToken: string }> {
  await h.submit('contract@mail.example');
  const confirmToken = await h.latestConfirmToken();
  const body = await h.confirmLatest();
  return { followUpToken: String(body.followUpToken), confirmToken };
}

/** A Worker with the mail provider (a fake one that no test here reaches), which the events route needs. */
const EVENTS_KEY = `whsec_${Buffer.from(randomBytes(24)).toString('base64')}`;
const PROVIDER = { MAIL_TRANSPORT: 'resend', RESEND_API_KEY: `re_test_${'k'.repeat(24)}`, RESEND_BASE_URL: 'http://127.0.0.1:9', PROVIDER_EVENTS_KEY: EVENTS_KEY };
const signed = (h: Harness, body: unknown) => {
  const request = signedEvent(EVENTS_KEY, body, h.clock.now);
  return raw(h, '/api/v1/provider-events', request.body, request.headers);
};

const OPERATIONS: Operation[] = [
  {
    path: '/api/v1/waitlist', method: 'post',
    valid: async (h) => ({ path: '/api/v1/waitlist', body: JSON.stringify(h.submission('guard@mail.example')) }),
    fixtures: async (h) => {
      const key = crypto.randomUUID();
      return [
        () => h.submit('ok@mail.example', { key }),
        () => h.submit('other@mail.example', { key }),
        () => h.submit('not-an-address'),
        () => h.submit('n@mail.example', { extra: { noticeVersion: 'n9' } }),
        () => h.submit('c@mail.example', { extra: { challengeToken: 'not-a-pass' } }),
        () => h.submit('b@mail.example', { extra: { ageAndCountryConfirmed: false } }),
        () => h.submit('d@mail.example', { country: 'AQ' }),
        () => h.submit('e@mail.example', { country: null }),
        () => h.post('/api/v1/waitlist', h.submission('f@mail.example'), { 'Idempotency-Key': crypto.randomUUID(), [TEST_TIME_HEADER]: '9999-01-01T00:00:00Z' }),
      ];
    },
  },
  {
    path: '/api/v1/waitlist/confirmations', method: 'post',
    valid: async () => ({ path: '/api/v1/waitlist/confirmations', body: JSON.stringify({ token: 'A'.repeat(43) }) }),
    fixtures: async (h) => {
      const { confirmToken } = await confirmed(h);
      return [
        json(h, '/api/v1/waitlist/confirmations', { token: confirmToken }),
        json(h, '/api/v1/waitlist/confirmations', { token: 'bad' }),
        json(h, '/api/v1/waitlist/confirmations', { token: 'A'.repeat(43) }),
      ];
    },
  },
  {
    path: '/api/v1/waitlist/follow-up', method: 'post',
    valid: async () => ({ path: '/api/v1/waitlist/follow-up', body: JSON.stringify({ followUpToken: 'A'.repeat(43), formVersion: 'f1' }) }),
    fixtures: async (h) => {
      const { followUpToken } = await confirmed(h);
      return [
        json(h, '/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1', useCase: 'exploring' }),
        json(h, '/api/v1/waitlist/follow-up', { followUpToken, formVersion: 'f1' }),
        json(h, '/api/v1/waitlist/follow-up', { followUpToken: 'bad', formVersion: 'f1' }),
      ];
    },
  },
  {
    path: '/api/v1/waitlist/unsubscribe', method: 'post',
    valid: async () => ({ path: '/api/v1/waitlist/unsubscribe', body: JSON.stringify({ manageToken: 'm1.1.x' }) }),
    fixtures: async (h) => {
      await confirmed(h);
      return [json(h, '/api/v1/waitlist/unsubscribe', { manageToken: await h.link('manage') }), json(h, '/api/v1/waitlist/unsubscribe', { manageToken: 'm1.1.x' })];
    },
  },
  {
    path: '/api/v1/waitlist/unsubscribe/{oneClickToken}', method: 'post',
    valid: async (h) => {
      await confirmed(h);
      return { path: `/api/v1/waitlist/unsubscribe/${await h.link('unsubscribe')}`, body: 'List-Unsubscribe=One-Click' };
    },
    fixtures: async (h) => {
      await confirmed(h);
      const form = { 'Content-Type': 'application/x-www-form-urlencoded' };
      const token = await h.link('unsubscribe');
      return [
        raw(h, `/api/v1/waitlist/unsubscribe/${token}`, 'List-Unsubscribe=One-Click', form),
        raw(h, `/api/v1/waitlist/unsubscribe/${token}`, 'other=1', form),
        raw(h, '/api/v1/waitlist/unsubscribe/u1.1.x', 'List-Unsubscribe=One-Click', form),
      ];
    },
  },
  {
    path: '/api/v1/waitlist/design-partner-withdrawal', method: 'post',
    valid: async () => ({ path: '/api/v1/waitlist/design-partner-withdrawal', body: JSON.stringify({ manageToken: 'm1.1.x' }) }),
    fixtures: async (h) => {
      await confirmed(h);
      return [json(h, '/api/v1/waitlist/design-partner-withdrawal', { manageToken: await h.link('manage') }), json(h, '/api/v1/waitlist/design-partner-withdrawal', { manageToken: 'u1.1.x' })];
    },
  },
  {
    path: '/api/v1/waitlist/erasure', method: 'post',
    valid: async () => ({ path: '/api/v1/waitlist/erasure', body: JSON.stringify({ manageToken: 'm1.1.x' }) }),
    fixtures: async (h) => {
      await confirmed(h);
      return [json(h, '/api/v1/waitlist/erasure', { manageToken: await h.link('manage') }), json(h, '/api/v1/waitlist/erasure', { manageToken: 'u1.1.x' })];
    },
  },
  {
    path: '/api/v1/provider-events', method: 'post', env: PROVIDER,
    valid: async () => ({ path: '/api/v1/provider-events', body: '{}' }),
    fixtures: async (h) => [
      signed(h, { type: 'email.delivered', data: {} }),
      // Signed, but nested deeper than any event: refused as malformed.
      signed(h, { type: [[[[[[[[1]]]]]]]] }),
      () => {
        const preview = new Harness();
        return preview.fetch(preview.request('/api/v1/provider-events', { body: '{}', headers: { 'Content-Type': 'application/json' } }));
      },
    ],
  },
  {
    path: '/api/v1/health', method: 'get',
    fixtures: async (h) => [() => h.fetch(h.request('/api/v1/health', { method: 'GET' }))],
  },
];

/** Fixtures every mutating operation shares: malformed JSON, the guards, the cap and maintenance. */
async function guardFixtures(operation: Operation): Promise<Response[]> {
  const out: Response[] = [];
  const oneClick = operation.path.includes('{oneClickToken}');
  const env = operation.env ?? {};
  const events = operation.env !== undefined;
  const type = oneClick ? 'application/x-www-form-urlencoded' : 'application/json';
  const headers = (extra: Record<string, string> = {}) => ({ 'Content-Type': type, 'Idempotency-Key': crypto.randomUUID(), ...(oneClick || events ? {} : { Origin: ORIGIN }), ...extra });
  const h = new Harness({ env });
  const valid = await operation.valid!(h);
  if (!oneClick) out.push(await h.fetch(h.request(valid.path, { body: '{"unknown":', headers: headers() })));
  if (!oneClick) out.push(await h.fetch(h.request(valid.path, { body: valid.body, headers: { 'Content-Type': type, 'Idempotency-Key': crypto.randomUUID() } })));
  out.push(await h.fetch(h.request(valid.path, { body: valid.body, headers: headers({ 'Content-Type': 'text/plain' }) })));
  out.push(await h.fetch(h.request(valid.path, { body: 'x'.repeat(events ? MAX_EVENT_BYTES + 1 : 5000), headers: headers() })));
  const route = ROUTES.find((candidate) => candidate.pattern.test(valid.path))!;
  const limited = new Harness({ env, limits: { [route.limiter!]: 0 } });
  const limitedValid = await operation.valid!(limited);
  out.push(await limited.fetch(limited.request(limitedValid.path, { body: limitedValid.body, headers: headers() })));
  const maintained = new Harness({ env: { ...env, MAINTENANCE_MODE: 'on' } });
  out.push(await maintained.fetch(maintained.request(valid.path, { body: valid.body, headers: headers() })));
  return out;
}

function checkBody(name: string, schemaRef: string, body: Record<string, unknown>): void {
  const schema = schemas[schemaRef.replace('#/components/schemas/', '')]!;
  const properties = Object.keys(schema.properties as Map);
  for (const key of Object.keys(body)) assert.ok(properties.includes(key), `${name}: undocumented field ${key}`);
  for (const key of (schema.required as string[] | undefined) ?? []) assert.ok(key in body, `${name}: missing ${key}`);
}

for (const operation of OPERATIONS) {
  test(`givenFixtures_whenCalled_thenStatusesAndCodesEqualContract (${operation.method.toUpperCase()} ${operation.path})`, async () => {
    const documented = (paths[operation.path]![operation.method] as Map).responses as Record<string, Map>;
    const expected = new Set(Object.entries(documented).flatMap(([status, response]) => {
      const codes = response['x-codes'] as string[] | undefined;
      return codes === undefined ? [status] : codes.map((code) => `${status} ${code}`);
    }));
    const h = new Harness({ env: operation.env ?? {} });
    const responses: Response[] = [];
    for (const fixture of await operation.fixtures(h)) responses.push(await fixture());
    if (operation.valid !== undefined) responses.push(...(await guardFixtures(operation)));
    if (operation.method === 'get') {
      const maintained = new Harness({ env: { MAINTENANCE_MODE: 'on' } });
      responses.push(await maintained.fetch(maintained.request(operation.path, { method: 'GET' })));
    }
    const seen = new Set<string>();
    for (const response of responses) {
      const status = String(response.status);
      const text = await response.text();
      assert.equal(response.headers.get('Set-Cookie'), null);
      if (response.headers.get('Content-Type') === 'application/problem+json') {
        const problem = JSON.parse(text) as Record<string, unknown>;
        checkBody(`${operation.path} ${status}`, '#/components/schemas/Problem', problem);
        assert.equal(problem.type, 'about:blank');
        seen.add(`${status} ${String(problem.code)}`);
      } else {
        seen.add(status);
        const content = documented[status]?.content as Record<string, Map> | undefined;
        const ref = (content?.['application/json']?.schema as Map | undefined)?.$ref as string | undefined;
        if (ref !== undefined) checkBody(`${operation.path} ${status}`, ref, JSON.parse(text) as Record<string, unknown>);
        else assert.equal(text, '', `${operation.path} ${status}: no body documented`);
      }
    }
    assert.deepEqual([...seen].sort(), [...expected].sort());
  });
}
