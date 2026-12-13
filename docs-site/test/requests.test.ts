// Unit tests of the static request-sample check (scripts/check-requests.ts, Section 6.5), against the
// repository's public projection.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { check, checkSample, parseSample } from '../scripts/check-requests.ts';
import { REPO_ROOT } from '../scripts/lib/paths.ts';
import { loadPublicSources } from '../scripts/lib/sources.ts';
import { reference, SAMPLE_LANGUAGES, type Operation } from '../src/reference/model.ts';

const MODEL = reference();

function operation(operationId: string): Operation {
  const found = MODEL.operations.find((entry) => entry.operationId === operationId);
  assert.ok(found, operationId);
  return found;
}

function sample(operationId: string, language: (typeof SAMPLE_LANGUAGES)[number]['id']): string {
  return readFileSync(path.join(REPO_ROOT, operation(operationId).samples[language]), 'utf8');
}

const CURL_GET_DELIVERY = `#!/bin/sh
set -eu
curl --fail-with-body --silent --show-error \\
  --request GET "$API_BASE/v1/deliveries/$DELIVERY_ID" \\
  --header "X-Api-Key: $API_KEY"
`;

describe('request samples', () => {
  // ==================== REQUIRED TESTS (DD.2) ====================

  test('givenSampleWithUndeclaredHeader_whenRequestChecked_thenFails', () => {
    // Given: a sample that sends a header the operation does not declare
    const text = CURL_GET_DELIVERY.replace('"X-Api-Key: $API_KEY"', '"X-Api-Key: $API_KEY" \\\n  --header "X-Debug: 1"');

    // When
    const problems = checkSample('get-delivery.sh', 'curl', text, operation('getDelivery'), MODEL);

    // Then
    assert.deepEqual(problems, ['requests: get-delivery.sh: sends the undeclared header X-Debug']);
  });

  test('givenSampleForUnknownPath_whenRequestChecked_thenFails', () => {
    // Given: a path the public projection does not have (for example a console path)
    const text = CURL_GET_DELIVERY.replace('/v1/deliveries/$DELIVERY_ID', '/v1/console/projects/$PROJECT_ID');

    // When
    const problems = checkSample('get-delivery.sh', 'curl', text, operation('getDelivery'), MODEL);

    // Then
    assert.equal(problems.length, 1);
    assert.match(problems[0]!, /GET \/v1\/console\/projects\/\{PROJECT_ID\} is not an operation of the public API/);
  });

  // ==================== REPOSITORY TESTS ====================

  test('givenRepositorySamples_whenRequestChecked_thenEveryOperationHasFiveValidSamples', () => {
    // When
    const sources = loadPublicSources();
    const problems = check(MODEL, sources, (file) => readFileSync(path.join(REPO_ROOT, file), 'utf8'));

    // Then
    assert.deepEqual(problems, []);
    assert.equal(MODEL.operations.length, 19);
  });

  test('givenEveryLanguage_whenSampleParsed_thenSameRequestAsTheCurlSample', () => {
    // Given: replay, the operation with a path parameter, a required header and a body
    const expected = parseSample('curl', sample('replayDelivery', 'curl'));
    assert.ok(typeof expected !== 'string', String(expected));

    for (const { id } of SAMPLE_LANGUAGES) {
      // When
      const parsed = parseSample(id, sample('replayDelivery', id));

      // Then: method, URL, header names and body agree across the five languages
      assert.ok(typeof parsed !== 'string', `${id}: ${String(parsed)}`);
      assert.equal(parsed.method, expected.method, id);
      assert.equal(parsed.url, expected.url, id);
      assert.deepEqual(parsed.headers.map((header) => header.name), expected.headers.map((header) => header.name), id);
      assert.equal(parsed.body, expected.body, id);
    }
  });

  // ==================== FAILURE TESTS ====================

  test('givenSampleOfAnotherOperation_whenRequestChecked_thenFails', () => {
    // When: the get-delivery request filed as the attempts sample
    const problems = checkSample('list-delivery-attempts.sh', 'curl', CURL_GET_DELIVERY, operation('listDeliveryAttempts'), MODEL);

    // Then
    assert.deepEqual(problems, ['requests: list-delivery-attempts.sh: is the sample of listDeliveryAttempts but requests getDelivery']);
  });

  test('givenReplayWithoutItsRequiredIdempotencyKey_whenRequestChecked_thenFails', () => {
    // Given
    const text = sample('replayDelivery', 'curl').replace(/ {2}--header "Idempotency-Key: \$\(uuidgen\)" \\\n/, '');

    // When
    const problems = checkSample('replay-delivery.sh', 'curl', text, operation('replayDelivery'), MODEL);

    // Then
    assert.deepEqual(problems, ['requests: replay-delivery.sh: does not send the required header idempotency-key']);
  });

  test('givenInvalidBodyOrUndocumentedMember_whenRequestChecked_thenFails', () => {
    for (const [body, expected] of [
      ['{"eventType":"Order Created","data":{}}', /body \$\.eventType: does not match/],
      ['{"eventType":"order.created"}', /body \$: lacks the required member data/],
      ['{"eventType":"order.created","data":{},"tenant":"x"}', /body \$: has the undocumented member tenant/],
      ['{not json', /the body is not JSON/],
    ] as const) {
      // Given
      const text = sample('sendEvent', 'node').replace(/body: '[^']*'/, `body: '${body}'`);

      // When
      const problems = checkSample('send-event.mjs', 'node', text, operation('sendEvent'), MODEL);

      // Then
      assert.ok(problems.some((problem) => expected.test(problem)), `${body}: ${problems.join('\n')}`);
    }
  });

  test('givenInvalidOrUndeclaredQueryParameter_whenRequestChecked_thenFails', () => {
    for (const [query, expected] of [
      ['status=LOST&limit=20', /query status: is not one of/],
      ['status=DEAD_LETTERED&limit=500', /query limit: is more than 100/],
      ['status=DEAD_LETTERED&order=asc', /undeclared query parameter order/],
    ] as const) {
      // Given
      const text = sample('listDeliveries', 'python').replace('status=DEAD_LETTERED&limit=20', query);

      // When
      const problems = checkSample('list_deliveries.py', 'python', text, operation('listDeliveries'), MODEL);

      // Then
      assert.ok(problems.some((problem) => expected.test(problem)), `${query}: ${problems.join('\n')}`);
    }
  });

  test('givenPathParameterFromTheWrongVariableOrContentTypeWithoutBody_whenRequestChecked_thenFails', () => {
    // Given
    const wrongVariable = sample('getDelivery', 'go').replace('os.Getenv("DELIVERY_ID")', 'os.Getenv("EVENT_ID")');
    const contentType = sample('getDelivery', 'java').replace('.header("X-Api-Key", System.getenv("API_KEY"))',
      '.header("X-Api-Key", System.getenv("API_KEY"))\n        .header("Content-Type", "application/json")');

    // When / Then
    assert.deepEqual(checkSample('get_delivery.go', 'go', wrongVariable, operation('getDelivery'), MODEL),
      ['requests: get_delivery.go: path parameter deliveryId must come from DELIVERY_ID, found EVENT_ID']);
    assert.ok(checkSample('GetDelivery.java', 'java', contentType, operation('getDelivery'), MODEL)
      .some((problem) => problem.includes('sends the undeclared header Content-Type')));
  });

  test('givenUnreadableSampleOrMissingLanguage_whenChecked_thenFailsInsteadOfSkipping', () => {
    // Given: a curl sample in a form the parser does not read, and a projection operation without its Go sample
    const shortOptions = CURL_GET_DELIVERY.replace('--header', '-H');
    const sources = loadPublicSources();
    const withoutGo = { ...sources, published: sources.published.filter((file) => file !== operation('getEvent').samples.go) };

    // When / Then
    assert.match(checkSample('get-delivery.sh', 'curl', shortOptions, operation('getDelivery'), MODEL)[0]!, /cannot be read/);
    assert.ok(check(MODEL, withoutGo, (file) => readFileSync(path.join(REPO_ROOT, file), 'utf8'))
      .includes('requests: getEvent has no go sample (docs-site/samples/go/requests/get_event.go is not published)'));
  });
});
