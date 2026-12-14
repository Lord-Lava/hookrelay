// Unit tests of scripts/check-release-refs.ts (Section 8.3, step DD.4): a release build's pages must
// not name what the docs commit's contract has and the release's contract does not.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { check } from '../scripts/check-release-refs.ts';
import { page } from './support.ts';

const CODES = 'Codes.\n\n| Code | Fields | Retried | Meaning |\n|---|---|---|---|\n| `HTTP_5XX` | attempt | yes | A 5xx. |';

/** A projection of the release's contract; `later` adds what a later docs commit's contract has. */
function projection(later = false): Record<string, unknown> {
  const delivery: Record<string, unknown> = { id: { type: 'string' }, status: { type: 'string', enum: ['PENDING', 'DELIVERED'] } };
  const paths: Record<string, unknown> = {
    '/v1/endpoints/{endpointId}': { get: { operationId: 'getEndpoint', tags: ['endpoints'], security: [], responses: { '200': { description: 'OK' } } } },
  };
  if (later) {
    delivery.pausedAt = { type: 'string' };
    (delivery.status as { enum: string[] }).enum.push('PAUSED');
    paths['/v1/endpoints/{endpointId}/pause'] = { post: { operationId: 'pauseEndpoint', tags: ['endpoints'], security: [], responses: { '202': { description: 'Paused' } } } };
    // A new method on a path the release already has.
    (paths['/v1/endpoints/{endpointId}'] as Record<string, unknown>).patch = { operationId: 'patchEndpoint', tags: ['endpoints'], security: [],
      responses: { '200': { description: 'OK' } } };
  }
  return {
    openapi: '3.1.0', info: { title: 'API', version: '1.0.0' }, servers: [{ url: 'https://api.example.test' }],
    tags: [{ name: 'endpoints', description: 'Endpoints.' }], paths,
    components: { schemas: {
      Delivery: { type: 'object', properties: delivery },
      DeliveryErrorCode: { type: 'string', description: later ? `${CODES}\n| \`ENDPOINT_PAUSED\` | delivery | final | Paused. |` : CODES },
    } },
  };
}

function run(pages: Record<string, string>, current = projection(true)): string[] {
  return check(pages, current as never, projection() as never);
}

describe('future references of a release build', () => {
  test('givenPageReferencingFutureOperation_whenBuiltForOlderTag_thenFails', () => {
    // Given: a page of the v0.3.1 build, written on a later commit, that documents pauseEndpoint
    const pages = { '/guides/pause/index.html': page('<p>Call <code>pauseEndpoint</code> to stop deliveries.</p>'
      + '<p>Or send <code>POST /v1/endpoints/{endpointId}/pause</code>, see <a href="/api/endpoints/pause-endpoint/">the reference</a>.</p>') };

    // When
    const problems = run(pages);

    // Then
    assert.deepEqual(problems, [
      "release-refs: /guides/pause/index.html names the operation pauseEndpoint, which the documented release's contract does not have",
      "release-refs: /guides/pause/index.html names the operation POST /v1/endpoints/{endpointId}/pause, which the documented release's contract does not have",
      "release-refs: /guides/pause/index.html names the reference page of /api/endpoints/pause-endpoint/, which the documented release's contract does not have",
    ]);
  });

  test('givenPageNamingFutureFieldCodeOrValue_whenBuiltForOlderTag_thenFailsForEach', () => {
    // Given
    const pages = { '/x/index.html': page('<p>Read <code>Delivery.pausedAt</code> and <code>pausedAt</code>; '
      + 'a paused delivery has the status PAUSED and the code ENDPOINT_PAUSED.</p>') };

    // When
    const problems = run(pages);

    // Then
    assert.deepEqual(problems.map((problem) => problem.split(' names ')[1]!.split(',')[0]), [
      'the delivery error code ENDPOINT_PAUSED', 'the value PAUSED', 'the field Delivery.pausedAt', 'the field pausedAt']);
  });

  test('givenPageNamingOnlyWhatTheReleaseHas_whenChecked_thenPasses', () => {
    // Given: existing identifiers, prose words and an existing path that the later contract extends
    const pages = { '/y/index.html': page('<p><code>getEndpoint</code> reads <code>GET /v1/endpoints/{endpointId}</code>; '
      + 'a pause in prose, the status DELIVERED, the code HTTP_5XX, <code>Delivery.status</code>, <code>/v1/endpoints/{endpointId}</code>.</p>') };

    // Then: also no problem when the docs commit's contract is the release's own
    assert.deepEqual(run(pages), []);
    assert.deepEqual(run({ '/z/index.html': page('<p>pauseEndpoint</p>') }, projection()), []);
  });

  // ==================== REVIEW FIXES (DD.4 review M3) ====================

  test('givenPageNamingAnOperationNoContractHas_whenReleaseBuildChecked_thenFailsEvenWhenTheDocsCommitIsTheTag', () => {
    // Given: the docs commit is the tag itself (no future identifiers), and a page names a made-up operation
    const pages = { '/x/index.html': page('<p>Send <code>POST /v1/widgets</code>, read <code>/v1/widgets/{widgetId}</code>, '
      + 'or <code>GET /v1/endpoints/{endpointId}?expand=all</code> and <a href="/api/endpoints/delete-endpoint/">delete</a>.</p>') };

    // When
    const problems = run(pages, projection());

    // Then
    assert.deepEqual(problems, [
      "release-refs: /x/index.html names the operation POST /v1/widgets, which the documented release's contract does not have",
      "release-refs: /x/index.html names the path /v1/widgets/{widgetId}, which the documented release's contract does not have",
      "release-refs: /x/index.html names the reference page of /api/endpoints/delete-endpoint/, which the documented release's contract does not have",
    ]);
  });

  test('givenRenamedOperationIdOnTheSameMethodAndPath_whenChecked_thenItsSignatureIsNotAFutureReference', () => {
    // Given: the later contract renames getEndpoint to readEndpoint, same GET path
    const renamed = projection();
    const operation = ((renamed.paths as Record<string, Record<string, Record<string, unknown>>>)['/v1/endpoints/{endpointId}']!).get!;
    operation.operationId = 'readEndpoint';

    // When
    const problems = run({ '/y/index.html': page('<p><code>GET /v1/endpoints/{endpointId}</code> reads one; a lowercase enum value production is prose.</p>') }, renamed);

    // Then
    assert.deepEqual(problems, []);
  });

  // ==================== RE-REVIEW FIXES (DD.4 re-review N3) ====================

  test('givenFuturePathInsideALongerCodeElement_whenBuiltForOlderTag_thenFails', () => {
    // Given: a curl line in a code block that calls the later contract's path
    const pages = { '/x/index.html': page('<pre><code>curl -X POST https://api.example.test/v1/endpoints/{endpointId}/pause -H "Authorization: Bearer $KEY"</code></pre>') };

    // When
    const problems = run(pages);

    // Then
    assert.deepEqual(problems, ["release-refs: /x/index.html names the path /v1/endpoints/{endpointId}/pause, which the documented release's contract does not have"]);
  });

  test('givenSignatureBeforePunctuationOrWithAConcreteId_whenChecked_thenMatchedAgainstTheReleasesTemplates', () => {
    // Given: prose that ends a signature with a colon or an exclamation mark, and concrete ids for a template's parameters
    const pages = { '/y/index.html': page('<p>Send GET /v1/endpoints/{endpointId}: it answers. Or GET /v1/endpoints/ep_123! '
      + 'Read <code>/v1/endpoints/ep_123</code> and <code>GET /v1/endpoints/ep_123?expand=all</code>.</p>') };

    // Then: none is a future or unknown reference; a concrete id under an unknown path still is
    assert.deepEqual(run(pages, projection()), []);
    assert.deepEqual(run({ '/z/index.html': page('<p><code>GET /v1/widgets/wd_1</code></p>') }, projection()),
      ["release-refs: /z/index.html names the operation GET /v1/widgets/wd_1, which the documented release's contract does not have"]);
  });

  // ==================== SHORT RE-REVIEW FIXES (N3-a, N3-b, N3-c) ====================

  test('givenFuturePathWithAShellVariableInACurlLine_whenBuiltForOlderTag_thenFails', () => {
    // Given: the repository's curl samples put a shell variable where the parameter goes
    const pages = { '/x/index.html': page('<pre><code>curl --request POST "$API_BASE/v1/endpoints/$ENDPOINT_ID/pause" --header "Authorization: Bearer $KEY"</code></pre>') };

    // Then
    assert.deepEqual(run(pages), ["release-refs: /x/index.html names the path /v1/endpoints/$ENDPOINT_ID/pause, which the documented release's contract does not have"]);
  });

  test('givenReleasePathThatExtendsALaterPath_whenNamedInACodeElement_thenNotAFutureReference', () => {
    // Given: the later contract adds /v1/endpoints (a prefix of the release's /v1/endpoints/{endpointId})
    const later = projection(true);
    (later.paths as Record<string, unknown>)['/v1/endpoints'] = { get: { operationId: 'listEndpoints', tags: ['endpoints'], security: [], responses: { '200': { description: 'OK' } } } };

    // Then
    assert.deepEqual(run({ '/y/index.html': page('<pre><code>curl "$API_BASE/v1/endpoints/$ENDPOINT_ID"</code></pre>') }, later), []);
  });

  test('givenLaterFixedPathThatAReleaseParameterWouldFit_whenNamedInProse_thenFails', () => {
    // Given: the later contract adds GET /v1/endpoints/stats; the release has GET /v1/endpoints/{endpointId}
    const later = projection(true);
    (later.paths as Record<string, unknown>)['/v1/endpoints/stats'] = { get: { operationId: 'endpointStats', tags: ['endpoints'], security: [], responses: { '200': { description: 'OK' } } } };

    // When
    const problems = run({ '/z/index.html': page('<p>Send GET /v1/endpoints/stats for the totals.</p>') }, later);

    // Then
    assert.deepEqual(problems, ["release-refs: /z/index.html names the operation GET /v1/endpoints/stats, which the documented release's contract does not have"]);
  });

  test('givenFuturePathInNodePythonOrMultiLineSamples_whenBuiltForOlderTag_thenFailsWithoutFlaggingReleasePaths', () => {
    // Given: a template literal (closing backtick), a Python f-string ({os.environ['ID']}) and a code block whose lines are divs
    const node = '<pre><code>await fetch(`${API_BASE}/v1/endpoints/${ENDPOINT_ID}/pause`, { method: "POST" });</code></pre>';
    const python = "<pre><code>requests.post(f\"{API_BASE}/v1/endpoints/{os.environ['ENDPOINT_ID']}/pause\")</code></pre>";
    const lines = '<pre><code><div class="ec-line">GET /v1/endpoints</div><div class="ec-line">next</div></code></pre>';
    const releaseNode = '<pre><code>await fetch(`${API_BASE}/v1/endpoints/${ENDPOINT_ID}`);</code></pre>';

    // Then
    for (const [name, html] of [['node', node], ['python', python]] as const) {
      const problems = run({ [`/${name}/index.html`]: page(html) });
      assert.equal(problems.length, 1, `${name}: ${problems.join('\n')}`);
      assert.match(problems[0]!, /names the path \/v1\/endpoints\/[^/]+\/pause, which/, name);
    }
    assert.deepEqual(run({ '/lines/index.html': page(lines) }, projection()), [
      "release-refs: /lines/index.html names the operation GET /v1/endpoints, which the documented release's contract does not have",
    ]);
    assert.deepEqual(run({ '/release/index.html': page(releaseNode) }), []);
  });
});
