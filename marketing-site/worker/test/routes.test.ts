// The API's guards and error contract (plan 11.4, 11.5 step 1 and 2; SEC-4, SEC-7, SEC-8, SEC-21,
// MW-D09): the exact route table, content types, the Origin and Sec-Fetch-Site checks, the streamed
// 4 KiB cap, the strict JSON reader, maintenance mode and the schema-version gate.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { parseStrictJson } from '../src/http.ts';
import { Harness, ORIGIN, bodyOf } from './harness.ts';

const JSON_ROUTES = ['/api/v1/waitlist', '/api/v1/waitlist/confirmations', '/api/v1/waitlist/follow-up', '/api/v1/waitlist/unsubscribe', '/api/v1/waitlist/erasure'];

describe('route table', () => {
  test('givenUnknownApiPath_whenRequested_thenNotFoundProblem', async () => {
    const h = new Harness();
    for (const path of ['/api/v1/waitlists', '/api/v1/waitlist/', '/api/v2/waitlist', '/api/v1/provider-events', '/api/v1/health/', '/api/']) {
      const response = await h.post(path, {});
      assert.equal(response.status, 404, path);
      assert.equal(response.headers.get('Content-Type'), 'application/problem+json');
      assert.deepEqual(Object.keys(await bodyOf(response)).sort(), ['code', 'requestId', 'status', 'title', 'type']);
    }
  });

  test('givenKnownPathWithAnotherMethod_whenRequested_thenMethodNotAllowedWithAllow', async () => {
    const h = new Harness();
    for (const [path, method, allow] of [['/api/v1/waitlist', 'GET', 'POST'], ['/api/v1/waitlist/erasure', 'DELETE', 'POST'], ['/api/v1/health', 'POST', 'GET'],
      ['/api/v1/waitlist/unsubscribe/u1.1.x.1.y', 'GET', 'POST'], ['/api/v1/waitlist/confirmations', 'HEAD', 'POST']] as const) {
      const response = await h.fetch(h.request(path, { method }));
      assert.equal(response.status, 405, `${method} ${path}`);
      assert.equal(response.headers.get('Allow'), allow);
    }
  });

  test('givenProblem_whenReturned_thenAboutBlankTypeAndStableCodeWithoutBrand', async () => {
    const h = new Harness();
    const body = await bodyOf(await h.post('/api/v1/waitlist', {}, { 'Idempotency-Key': crypto.randomUUID() }));
    assert.equal(body.type, 'about:blank');
    assert.equal(body.code, 'invalid-request');
    assert.equal(body.status, 400);
    assert.equal(typeof body.requestId, 'string');
  });

  test('givenCfRayHeader_whenProblemReturned_thenRequestIdIsTheRay', async () => {
    const h = new Harness();
    const body = await bodyOf(await h.post('/api/v1/nothing', {}, { 'cf-ray': '0123456789abcdef-BOM' }));
    assert.equal(body.requestId, '0123456789abcdef-BOM');
  });

  test('givenAnyRoute_whenResponding_thenNoSetCookie', async () => {
    const h = new Harness();
    const responses = [
      await h.submit('cookie@mail.example'),
      await h.post('/api/v1/waitlist/confirmations', { token: 'A'.repeat(43) }),
      await h.post('/api/v1/waitlist/follow-up', { followUpToken: 'A'.repeat(43), formVersion: 'f1' }),
      await h.post('/api/v1/waitlist/unsubscribe', { manageToken: 'm1.1.x' }),
      await h.post('/api/v1/waitlist/erasure', { manageToken: 'm1.1.x' }),
      await h.fetch(h.request('/api/v1/waitlist/unsubscribe/u1.1.x', { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } })),
      await h.fetch(h.request('/api/v1/health', { method: 'GET' })),
      await h.post('/api/v1/unknown', {}),
      await h.fetch(h.request('/api/v1/waitlist', { method: 'GET' })),
    ];
    for (const response of responses) {
      assert.equal(response.headers.get('Set-Cookie'), null);
      assert.equal(response.headers.get('Cache-Control'), 'no-store');
      assert.equal(response.headers.get('X-Robots-Tag'), 'noindex, nofollow');
    }
  });
});

describe('content type, origin and body', () => {
  test('givenFormEncodedBodyOnJsonRoute_whenPosting_thenUnsupportedMediaType', async () => {
    const h = new Harness();
    for (const path of JSON_ROUTES) {
      const response = await h.fetch(h.request(path, { body: 'email=a%40example.com', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Origin: ORIGIN } }));
      assert.equal(response.status, 415, path);
      assert.equal((await bodyOf(response)).code, 'unsupported-media-type');
    }
  });

  test('givenMissingOrigin_whenPostingJson_thenForbidden', async () => {
    const h = new Harness();
    for (const path of JSON_ROUTES) {
      const response = await h.fetch(h.request(path, { body: '{}', headers: { 'Content-Type': 'application/json' } }));
      assert.equal(response.status, 403, path);
      assert.equal((await bodyOf(response)).code, 'origin-rejected');
    }
  });

  test('givenForeignOriginOrCrossSiteFetch_whenPostingJson_thenForbidden', async () => {
    const h = new Harness();
    for (const headers of [{ Origin: 'https://attacker.example' }, { Origin: 'null' }, { Origin: ORIGIN, 'Sec-Fetch-Site': 'cross-site' }, { Origin: ORIGIN, 'Sec-Fetch-Site': 'same-site' }] as Record<string, string>[]) {
      const response = await h.post('/api/v1/waitlist', h.submission('origin@mail.example'), { ...headers, 'Idempotency-Key': crypto.randomUUID() });
      assert.equal(response.status, 403);
    }
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenOriginWithoutSecFetchSite_whenPostingJson_thenAccepted', async () => {
    const h = new Harness();
    const response = await h.fetch(h.request('/api/v1/waitlist', {
      body: JSON.stringify(h.submission('nofetchsite@mail.example')),
      headers: { 'Content-Type': 'application/json', Origin: ORIGIN, 'Idempotency-Key': crypto.randomUUID() },
    }));
    assert.equal(response.status, 202);
  });

  test('givenBodyOver4KiB_whenSubmitting_thenPayloadTooLargeWithoutReadingRest', async () => {
    const h = new Harness();
    let pulled = 0;
    let cancelled = false;
    const chunk = new Uint8Array(1024).fill(0x20);
    const stream = new ReadableStream<Uint8Array>({
      pull(controller) {
        pulled += chunk.length;
        controller.enqueue(chunk);
      },
      cancel() {
        cancelled = true;
      },
    });
    const response = await h.fetch(h.request('/api/v1/waitlist', {
      body: stream,
      headers: { 'Content-Type': 'application/json', Origin: ORIGIN, 'Idempotency-Key': crypto.randomUUID() },
    }));
    assert.equal(response.status, 413);
    assert.equal((await bodyOf(response)).code, 'body-too-large');
    assert.ok(pulled <= 4096 + 2 * chunk.length, 'the reader stopped at the limit');
    assert.ok(cancelled, 'the rest of the stream was cancelled, not read');
  });

  test('givenDeclaredContentLengthOverLimit_whenSubmitting_thenPayloadTooLargeBeforeReading', async () => {
    const h = new Harness();
    const response = await h.post('/api/v1/waitlist', '{}', { 'Content-Length': '5000', 'Idempotency-Key': crypto.randomUUID() });
    assert.equal(response.status, 413);
  });

  test('givenBodyOfExactlyTheLimit_whenRead_thenNotRefusedForSize', async () => {
    const h = new Harness();
    const filler = ' '.repeat(4096 - JSON.stringify(h.submission('size@mail.example')).length);
    const response = await h.post('/api/v1/waitlist', JSON.stringify(h.submission('size@mail.example')) + filler, { 'Idempotency-Key': crypto.randomUUID() });
    assert.equal(response.status, 202);
  });

  test('givenDuplicateKeyDeepNestingOrUnknownField_whenSubmitting_thenBadRequest', async () => {
    const h = new Harness();
    const valid = JSON.stringify(h.submission('strict@mail.example'));
    const members = valid.slice(1, -1);
    for (const body of [
      `{"email":"other@mail.example",${members}}`,
      `{${members},"extra":1}`,
      `{${members},"company":{"a":{"b":{"c":1}}}}`,
      '[]', 'null', '"text"', `${valid} trailing`, valid.slice(0, -1),
    ]) {
      const response = await h.post('/api/v1/waitlist', body, { 'Idempotency-Key': crypto.randomUUID() });
      assert.equal(response.status, 400, body.slice(0, 40));
      assert.equal((await bodyOf(response)).code, 'invalid-request');
    }
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenInheritedObjectNameAsField_whenSubmitting_thenBadRequestAsAnyUnknownField', async () => {
    // Names every object inherits are unknown fields too (security review): "x" in spec would accept them.
    const h = new Harness();
    const members = JSON.stringify(h.submission('inherited@mail.example')).slice(1, -1);
    for (const name of ['constructor', '__proto__', 'toString', 'hasOwnProperty', 'valueOf']) {
      const response = await h.post('/api/v1/waitlist', `{${members},"${name}":"x"}`, { 'Idempotency-Key': crypto.randomUUID() });
      assert.equal(response.status, 400, name);
      assert.equal((await bodyOf(response)).code, 'invalid-request');
    }
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenStrictJsonReader_whenParsingValidAndInvalidText_thenAgreesWithJsonParseOnValidInput', () => {
    for (const text of ['{"a":1,"b":[true,false,null],"c":"\\u00e9\\n"}', '{}', '[1,2.5,-3e2]', '"x"']) {
      assert.deepEqual(JSON.parse(JSON.stringify(parseStrictJson(text))), JSON.parse(text));
    }
    // A "__proto__" key is an ordinary field of a prototype-less object, never a prototype change.
    const polluted = parseStrictJson('{"__proto__":{"admin":true}}') as Record<string, unknown>;
    assert.equal(Object.getPrototypeOf(polluted), null);
    assert.equal(({} as Record<string, unknown>).admin, undefined);
    for (const text of ['{"a":1,"a":2}', '{"a":{"b":{"c":{}}}}', '[[[[]]]]', '{a:1}', "{'a':1}", '01', '1.', '{"a":1,}', '"\u0001"', 'NaN']) {
      assert.throws(() => parseStrictJson(text), /invalid-request/, text);
    }
  });
});

describe('maintenance mode and schema gate', () => {
  test('givenMaintenanceMode_whenSubmitting_thenServiceUnavailableAndNothingStored', async () => {
    const h = new Harness({ env: { MAINTENANCE_MODE: 'on' } });
    const response = await h.submit('maintenance@mail.example');
    assert.equal(response.status, 503);
    assert.equal(response.headers.get('Retry-After'), '300');
    assert.equal((await bodyOf(response)).code, 'temporarily-unavailable');
    for (const table of ['waitlist_entry', 'idempotency_record', 'rate_counter', 'email_outbox', 'funnel_daily']) assert.equal(h.db.count(table), 0, table);
  });

  test('givenMaintenanceMode_whenAnyMutatingRouteCalled_thenServiceUnavailable', async () => {
    const h = new Harness({ env: { MAINTENANCE_MODE: 'on' } });
    for (const path of JSON_ROUTES) assert.equal((await h.post(path, {})).status, 503, path);
    const oneClick = await h.fetch(h.request('/api/v1/waitlist/unsubscribe/u1.1.x', { body: 'List-Unsubscribe=One-Click', headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }));
    assert.equal(oneClick.status, 503);
  });

  test('givenSchemaBelowMinimum_whenHealthChecked_thenServiceUnavailable', async () => {
    const h = new Harness();
    h.db.sqlite.exec('DROP TABLE schema_version');
    const response = await h.fetch(h.request('/api/v1/health', { method: 'GET' }));
    assert.equal(response.status, 503);
    assert.deepEqual(await bodyOf(response), { status: 'unavailable', schemaCurrent: false, maintenance: false });
  });

  test('givenSchemaBelowMinimum_whenSubmitting_thenServiceUnavailableAndNothingStored', async () => {
    const h = new Harness();
    h.db.sqlite.exec('DROP TABLE schema_version');
    const response = await h.submit('schema@mail.example');
    assert.equal(response.status, 503);
    assert.equal(h.db.count('waitlist_entry'), 0);
  });

  test('givenCurrentSchema_whenHealthChecked_thenOkWithTwoBooleansOnly', async () => {
    const h = new Harness();
    const response = await h.fetch(h.request('/api/v1/health', { method: 'GET' }));
    assert.equal(response.status, 200);
    assert.deepEqual(await bodyOf(response), { status: 'ok', schemaCurrent: true, maintenance: false });
  });

  test('givenMaintenanceMode_whenHealthChecked_thenServiceUnavailableWithMaintenanceTrue', async () => {
    const h = new Harness({ env: { MAINTENANCE_MODE: 'on' } });
    const response = await h.fetch(h.request('/api/v1/health', { method: 'GET' }));
    assert.equal(response.status, 503);
    assert.deepEqual(await bodyOf(response), { status: 'unavailable', schemaCurrent: true, maintenance: true });
  });

  test('givenStoreUnavailable_whenSubmitting_thenServiceUnavailableAndNoPartialRows', async () => {
    const h = new Harness();
    h.db.failStatement = /INSERT INTO email_outbox/;
    const response = await h.submit('outage@mail.example');
    assert.equal(response.status, 503);
    assert.equal(response.headers.get('Retry-After'), '30');
    for (const table of ['waitlist_entry', 'idempotency_record', 'rate_counter', 'email_outbox', 'consent_event', 'confirmation_token', 'funnel_daily']) {
      assert.equal(h.db.count(table), 0, table);
    }
  });
});

describe('logging', () => {
  test('givenAnyRequest_whenHandled_thenExactlyOneLogLineWithFixedFields', async () => {
    const h = new Harness();
    await h.submit('log@mail.example');
    await h.post('/api/v1/nowhere', {});
    assert.equal(h.logs.length, 2);
    for (const line of h.logs) {
      const fields = JSON.parse(line) as Record<string, unknown>;
      for (const key of Object.keys(fields)) assert.ok(['route', 'outcome', 'code', 'durationMs', 'requestId', 'counts'].includes(key), key);
    }
  });
});
