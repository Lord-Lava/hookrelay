// Unit tests of scripts/check-completeness.ts (Section 6.7): the receiver pages (DD.1), the API
// reference (DD.2), the lifecycle page and troubleshooting guide (DD.3) and the errors reference (DD.4).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { ERRORS_ROUTE, LIFECYCLE_ROUTE, SIGNATURES_ROUTE, TROUBLESHOOTING_ROUTE, VERIFY_GUIDE_ROUTE, check, codeTexts, conceptProblems,
  contractHeaders, errorsReferenceProblems, referenceProblems } from '../scripts/check-completeness.ts';
import { brand } from '../src/brand.ts';
import { referenceModel } from '../src/reference/model.ts';
import { page, sources } from './support.ts';

const CONTRACT = '## 2. Headers\n\n| Header | Value |\n|---|---|\n| `webhook-id` | id |\n| `webhook-signature` | sig |\n\n## 3. Body\n';

function codeBlock(code: string): string {
  const lines = code.split('\n').map((line) => `<div class="ec-line"><div class="code">${line === '' ? '\n' : line.replaceAll('&', '&#x26;')}</div></div>`);
  return `<pre data-language="js"><code>${lines.join('')}</code></pre>`;
}

function inputs(guide: string, signatures = page('webhook-id and webhook-signature')) {
  return {
    sources: sources({ pages: [{ file: 'x', route: VERIFY_GUIDE_ROUTE }, { file: 'y', route: SIGNATURES_ROUTE }], generatedRoutes: [] }),
    pages: { [VERIFY_GUIDE_ROUTE]: guide, [SIGNATURES_ROUTE]: signatures },
    verifySamples: { node: 'a && b\n\nc\n' },
    receiverContract: CONTRACT,
  };
}

describe('completeness', () => {
  test('givenGuideWithEverySampleAndPageNamingEveryHeader_whenChecked_thenPasses', () => {
    assert.deepEqual(check(inputs(page(codeBlock('a && b\n\nc')))), []);
  });

  test('givenMissingSampleLanguage_whenCompletenessChecked_thenFails', () => {
    // Given: the guide shows no sample
    const problems = check(inputs(page('<p>No code</p>')));

    // Then
    assert.ok(problems.some((problem) => problem.includes('does not show the node verify sample')), problems.join('\n'));
  });

  test('givenSampleShownDifferentlyFromTheTestedFile_whenCompletenessChecked_thenFails', () => {
    assert.ok(check(inputs(page(codeBlock('a && b\nc')))).length > 0);
  });

  test('givenHeaderMissingFromSignaturesPage_whenCompletenessChecked_thenFails', () => {
    // When
    const problems = check(inputs(page(codeBlock('a && b\n\nc')), page('only webhook-id')));

    // Then
    assert.ok(problems.some((problem) => problem.includes('delivery header webhook-signature')), problems.join('\n'));
  });

  test('givenGeneratedRouteNotBuilt_whenCompletenessChecked_thenFails', () => {
    // Given: a generated route (an API reference page) that the build did not emit
    const base = inputs(page(codeBlock('a && b\n\nc')));
    const problems = check({ ...base, sources: { ...base.sources, generatedRoutes: ['/api/schemas/'] } });

    // Then
    assert.deepEqual(problems, ['completeness: the route /api/schemas/ is not built']);
  });

  test('givenPageWithoutDescription_whenCompletenessChecked_thenFails', () => {
    const guide = '<html><head><title>T</title></head><body></body></html>';
    assert.ok(check(inputs(guide)).some((problem) => problem.includes('no meta description')));
  });

  test('givenContractAndCode_whenRead_thenHeadersAndLinesExtracted', () => {
    assert.deepEqual(contractHeaders(CONTRACT), ['webhook-id', 'webhook-signature']);
    assert.deepEqual(codeTexts(codeBlock('x\n\ny')), ['x\n\ny']);
  });

  // ==================== MARKUP TESTS ====================

  test('givenEncodedMarkupInCode_whenRead_thenDecodedAfterTheTagsAreRemoved', () => {
    // Given: code that shows a tag, encoded as the build encodes it (a numeric and a named
    // reference), inside highlighting spans; written directly, not through codeBlock()
    const html = '<pre data-language="html"><code><div class="ec-line"><div class="code">'
      + '<span style="--0:#f00">&#x3C;script&gt;</span>alert(1)<span>&lt;/script&gt;</span></div></div></code></pre>';

    // When / Then: the code text is kept, the spans are gone
    assert.deepEqual(codeTexts(html), ['<script>alert(1)</script>']);
  });

  test('givenAnEncodedAmpersandBeforeAReferenceName_whenRead_thenDecodedOnce', () => {
    // Given: code whose text is literally "&lt;b&gt;" (its ampersands encoded once)
    const html = '<pre><code><div class="ec-line"><div class="code">&#x26;lt;b&#x26;gt;</div></div></code></pre>';

    // When / Then: one pass decodes "&#x26;" to "&" and leaves the rest as text
    assert.deepEqual(codeTexts(html), ['&lt;b&gt;']);
  });

  test('givenNestedOrUnclosedTagInCode_whenRead_thenFailsInsteadOfLeavingATag', () => {
    for (const code of ['<scr<script>ipt>alert(1)', 'x <script', 'a < b']) {
      // When / Then: malformed markup is reported, never misread
      assert.throws(() => codeTexts(codeBlock(code)), /malformed markup/, code);
    }
  });

  test('givenAnElementWithoutItsEndTagInCode_whenRead_thenItsTextIsKept', () => {
    // Given: a span that is never closed, which a scanner (not a parser) reads as text after a tag
    // When / Then
    assert.deepEqual(codeTexts(codeBlock('<span title="x">y')), ['y']);
  });

  test('givenMalformedMarkupOnAPage_whenCompletenessChecked_thenTheProblemNamesThePage', () => {
    // Given: a verification guide and a signatures page that the scanner cannot read
    const malformed = page('<pre><code>x <script</code></pre>');

    // When
    const problems = check(inputs(malformed, page('webhook-id <scr<script>ipt>')));

    // Then: one problem per page, each with its route; no exception escapes
    assert.ok(problems.some((problem) => problem.startsWith(`completeness: ${VERIFY_GUIDE_ROUTE}: malformed markup`)), problems.join('\n'));
    assert.ok(problems.some((problem) => problem.startsWith(`completeness: ${SIGNATURES_ROUTE}: malformed markup`)), problems.join('\n'));
  });
});

// ==================== API REFERENCE RULES (DD.2) ====================

const PROJECTION = {
  openapi: '3.1.0',
  info: { title: 'API', version: '1.0.0' },
  servers: [{ url: 'https://api.example.test' }],
  tags: [{ name: 'events', description: 'Events.' }],
  paths: {
    '/v1/events': {
      post: {
        operationId: 'sendEvent', tags: ['events'], summary: 'Send an event', security: [{ ProjectApiKey: [] }],
        responses: { '202': { description: 'Accepted', content: { 'application/json': { schema: { $ref: '#/components/schemas/Event' } } } } },
      },
    },
  },
  webhooks: {
    eventDelivered: {
      post: { summary: 'Delivered', parameters: [{ in: 'header', name: 'webhook-id', required: true, schema: { type: 'string' } }],
        responses: { '2XX': { description: 'Delivered' } } },
    },
  },
  components: {
    securitySchemes: { ProjectApiKey: { type: 'apiKey', in: 'header', name: 'X-Api-Key' } },
    schemas: { Event: { type: 'object', properties: { data: { $ref: '#/components/schemas/Data' } } }, Data: { type: 'object' } },
  },
};

function referenceInputs(change: (pages: Record<string, string>) => void = () => {}) {
  const model = referenceModel(PROJECTION as never);
  const operation = model.operations[0]!;
  const samples = Object.fromEntries(Object.entries(operation.samples).map(([language, file]) => [file, `run ${language}`]));
  const pages: Record<string, string> = {
    [operation.route]: page(`<p>POST <code>/v1/events</code></p>${Object.values(samples).map((text) => codeBlock(text)).join('')}<h3 id="response-202">202</h3>`),
    [model.webhooks[0]!.route]: page(`<p>webhook-id</p>${codeBlock('a && b\n\nc')}<h3 id="response-2xx">2xx</h3>`),
    '/api/schemas/': page('<h2 id="event">Event</h2><h2 id="data">Data</h2>'),
  };
  change(pages);
  return { model, operation, pages, samples };
}

function referenceCheck(change?: (pages: Record<string, string>) => void): string[] {
  const { model, pages, samples } = referenceInputs(change);
  return referenceProblems(model, pages, samples, { node: 'a && b\n\nc\n' });
}

describe('completeness of the API reference', () => {
  test('givenCompleteReference_whenCompletenessChecked_thenPasses', () => {
    assert.deepEqual(referenceCheck(), []);
  });

  test('givenOperationWithoutPage_whenCompletenessChecked_thenFails', () => {
    // Given: the operation's page was not built (for example a removed page)
    const problems = referenceCheck((pages) => delete pages['/api/events/send-event/']);

    // Then
    assert.deepEqual(problems, ['completeness: sendEvent (POST /v1/events) has no page at /api/events/send-event/']);
  });

  test('givenOperationPageWithoutOneLanguageSample_whenCompletenessChecked_thenFails', () => {
    // Given: the Go sample is missing from the page
    const problems = referenceCheck((pages) => {
      pages['/api/events/send-event/'] = pages['/api/events/send-event/']!.replace(codeBlock('run go'), '');
    });

    // Then
    assert.deepEqual(problems, ['completeness: /api/events/send-event/ does not show the go sample '
      + 'docs-site/samples/go/requests/send_event.go exactly as tested']);
  });

  test('givenOperationPageWithoutAResponseOrItsMethodAndPath_whenCompletenessChecked_thenFails', () => {
    // Given
    const problems = referenceCheck((pages) => {
      pages['/api/events/send-event/'] = pages['/api/events/send-event/']!.replace('id="response-202"', 'id="x"').replace('POST', 'GET');
    });

    // Then
    assert.deepEqual(problems.sort(), ['completeness: /api/events/send-event/ does not document the response 202',
      'completeness: /api/events/send-event/ does not name POST /v1/events']);
  });

  test('givenWebhookRequestWithoutPageOrHeader_whenCompletenessChecked_thenFails', () => {
    assert.deepEqual(referenceCheck((pages) => delete pages['/api/webhooks/event-delivered/']),
      ['completeness: the webhook request eventDelivered has no page at /api/webhooks/event-delivered/']);
    assert.ok(referenceCheck((pages) => {
      pages['/api/webhooks/event-delivered/'] = pages['/api/webhooks/event-delivered/']!.replace('webhook-id', 'id');
    }).includes('completeness: /api/webhooks/event-delivered/ does not name the header webhook-id'));
  });

  test('givenReferencedSchemaNotRendered_whenCompletenessChecked_thenFails', () => {
    // Given: Data is referenced through Event only, and its anchor is missing
    const problems = referenceCheck((pages) => {
      pages['/api/schemas/'] = page('<h2 id="event">Event</h2>');
    });

    // Then
    assert.deepEqual(problems, ['completeness: the schema Data is not rendered on /api/schemas/']);
  });
});

// ==================== CONCEPTS AND GUIDES (DD.3) ====================

describe('completeness of the lifecycle page and the troubleshooting guide', () => {
  const STATUS = {
    type: 'string',
    enum: ['PENDING', 'DELIVERED'],
    description: 'States.\n\n- PENDING: DELIVERED\n- DELIVERED: none',
  };
  const CODES = {
    type: 'string',
    description: 'Codes.\n\n| Code | Fields | Retried | Meaning |\n|---|---|---|---|\n| `HTTP_5XX` | attempt, delivery | yes | A 5xx. |\n| `ENDPOINT_DELETED` | delivery | final | Deleted. |',
  };
  const schemas = { DeliveryStatus: STATUS, DeliveryErrorCode: CODES };
  const lifecycle = page('<p data-state="PENDING">PENDING</p><p data-state="DELIVERED">DELIVERED</p>'
    + '<path data-from="PENDING" data-to="DELIVERED" />');
  const remedies = { HTTP_5XX: 'Check your `logs`.', ENDPOINT_DELETED: 'Register a new endpoint on {productName}.' };
  const troubleshooting = page('<tr id="code-http-5xx"><td>HTTP_5XX</td><td>Check your logs.</td></tr>'
    + `<tr id="code-endpoint-deleted"><td>ENDPOINT_DELETED</td><td>Register a new endpoint on ${brand.productName}.</td></tr>`);

  test('givenLifecycleAndTroubleshootingPagesWithEveryValue_whenCompletenessChecked_thenPasses', () => {
    assert.deepEqual(conceptProblems(schemas, { [LIFECYCLE_ROUTE]: lifecycle, [TROUBLESHOOTING_ROUTE]: troubleshooting }, remedies), []);
  });

  test('givenDeliveryStatusMissingFromLifecyclePage_whenCompletenessChecked_thenFails', () => {
    // Given: a lifecycle page whose diagram and text lack DELIVERED
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: page('<p data-state="PENDING">PENDING</p>'),
      [TROUBLESHOOTING_ROUTE]: troubleshooting }, remedies);

    // Then
    assert.deepEqual(problems, [`completeness: ${LIFECYCLE_ROUTE} does not draw the transition PENDING -> DELIVERED`,
      `completeness: ${LIFECYCLE_ROUTE} does not show the delivery state DELIVERED`]);
  });

  test('givenLifecycleDiagramWithoutATransition_whenCompletenessChecked_thenFails', () => {
    // Given: every state is shown, but the diagram draws no PENDING -> DELIVERED edge
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: page('<p data-state="PENDING">PENDING</p><p data-state="DELIVERED">DELIVERED</p>'),
      [TROUBLESHOOTING_ROUTE]: troubleshooting }, remedies);

    // Then
    assert.deepEqual(problems, [`completeness: ${LIFECYCLE_ROUTE} does not draw the transition PENDING -> DELIVERED`]);
  });

  test('givenLifecycleDiagramWithAnIllegalTransition_whenCompletenessChecked_thenFails', () => {
    // Given: the diagram also draws DELIVERED -> PENDING, which the contract does not allow
    const drawn = page('<p data-state="PENDING">PENDING</p><p data-state="DELIVERED">DELIVERED</p>'
      + '<path data-from="PENDING" data-to="DELIVERED" /><path data-from="DELIVERED" data-to="PENDING" />');

    // When
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: drawn, [TROUBLESHOOTING_ROUTE]: troubleshooting }, remedies);

    // Then
    assert.deepEqual(problems, [`completeness: ${LIFECYCLE_ROUTE} draws DELIVERED -> PENDING, which is not a legal transition`]);
  });

  test('givenRemedyShownOnlyInAnotherCodesSection_whenCompletenessChecked_thenFails', () => {
    // Given: both codes have the same remedy, and only the first section shows it
    const same = { HTTP_5XX: 'Nothing to do.', ENDPOINT_DELETED: 'Nothing to do.' };
    const shown = page('<div id="code-http-5xx"><p>HTTP_5XX</p><p>Nothing to do.</p></div>'
      + '<div id="code-endpoint-deleted"><p>ENDPOINT_DELETED</p><p>Something else.</p></div>');

    // When
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: lifecycle, [TROUBLESHOOTING_ROUTE]: shown }, same);

    // Then
    assert.deepEqual(problems, [`completeness: ${TROUBLESHOOTING_ROUTE} does not show the remedy of ENDPOINT_DELETED`]);
  });

  test('givenErrorCodeWithoutRemedy_whenChecked_thenFails', () => {
    // When: the remedies have no entry for ENDPOINT_DELETED
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: lifecycle, [TROUBLESHOOTING_ROUTE]: troubleshooting },
      { HTTP_5XX: remedies.HTTP_5XX });

    // Then
    assert.ok(problems.includes('completeness: the delivery error code ENDPOINT_DELETED has no remedy in remedies.json'), problems.join('\n'));
  });

  test('givenRemedyForUnknownCode_whenChecked_thenFails', () => {
    // When
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: lifecycle, [TROUBLESHOOTING_ROUTE]: troubleshooting },
      { ...remedies, HTTP_6XX: 'No such code.' });

    // Then
    assert.deepEqual(problems, ['completeness: remedies.json has a remedy for HTTP_6XX, which is not a delivery error code']);
  });

  test('givenTroubleshootingPageWithoutACodeOrItsRemedy_whenCompletenessChecked_thenFails', () => {
    // Given: the page lacks ENDPOINT_DELETED's row and shows another text for HTTP_5XX
    const shortened = page('<tr id="code-http-5xx"><td>HTTP_5XX</td><td>Something else.</td></tr>');

    // When
    const problems = conceptProblems(schemas, { [LIFECYCLE_ROUTE]: lifecycle, [TROUBLESHOOTING_ROUTE]: shortened }, remedies);

    // Then
    assert.deepEqual(problems, [
      `completeness: ${TROUBLESHOOTING_ROUTE} does not show the remedy of HTTP_5XX`,
      `completeness: ${TROUBLESHOOTING_ROUTE} has no row for the delivery error code ENDPOINT_DELETED`,
    ]);
  });
});

// ==================== ERRORS REFERENCE RULES (DD.4) ====================

describe('completeness of the errors reference', () => {
  const problem = (status: number, detail: string) => ({ description: `Problem ${status}.`, content: { 'application/problem+json': {
    schema: { type: 'object' }, example: { type: 'about:blank', status, detail } } } });
  const ERRORS = {
    openapi: '3.1.0', info: { title: 'API', version: '1.0.0' }, servers: [{ url: 'https://api.example.test' }],
    tags: [{ name: 'events', description: 'Events.' }],
    paths: {
      '/v1/events': { post: { operationId: 'sendEvent', tags: ['events'], security: [], responses: {
        '202': { description: 'Accepted' },
        '400': { $ref: '#/components/responses/BadRequest', description: 'Invalid JSON' },
        '409': { $ref: '#/components/responses/Conflict', description: 'Idempotency key reused' } } } },
      '/v1/events/{eventId}': { get: { operationId: 'getEvent', tags: ['events'], security: [], responses: {
        '200': { description: 'The event' }, '400': { $ref: '#/components/responses/BadRequest', description: 'eventId is not a UUID' } } } },
    },
    components: {
      responses: { BadRequest: problem(400, 'Request parameter is invalid'), Conflict: problem(409, 'Key already used') },
      schemas: { DeliveryErrorCode: { type: 'string', description: 'Codes.\n\n| Code | Fields | Retried | Meaning |\n|---|---|---|---|\n| `HTTP_5XX` | attempt | yes | A 5xx. |' } },
    },
  };
  const model = referenceModel(ERRORS as never);
  const remedies = { HTTP_5XX: 'Check your `logs`.' };
  const actions = { '400': 'Fix the `request`.', '409': 'Use a new key.' };
  const row = (operation: string, status: string) => `<tr data-operation="${operation}" data-status="${status}"><td>${operation}</td></tr>`;
  const complete = page(`<h3 id="status-400">400</h3><p>What to do: Fix the <code>request</code>.</p>${row('sendEvent', '400')}${row('getEvent', '400')}`
    + `<h3 id="status-409">409</h3><p>What to do: Use a new key.</p>${row('sendEvent', '409')}`
    + '<div id="code-http-5xx"><p>HTTP_5XX</p><p>Check your <code>logs</code>.</p></div>');

  test('givenErrorsPageWithEveryStatusOperationActionAndCode_whenCompletenessChecked_thenPasses', () => {
    assert.deepEqual(errorsReferenceProblems(model, { [ERRORS_ROUTE]: complete }, remedies, actions), []);
  });

  test('givenStatusOfAPublicOperationMissingFromErrorsPage_whenCompletenessChecked_thenFails', () => {
    // Given: the page lists 400 but has no 409 section, and no getEvent row under 400
    const partial = page(`<h3 id="status-400">400</h3><p>Fix the <code>request</code>.</p>${row('sendEvent', '400')}`
      + '<div id="code-http-5xx"><p>Check your <code>logs</code>.</p></div>');

    // When
    const problems = errorsReferenceProblems(model, { [ERRORS_ROUTE]: partial }, remedies, actions);

    // Then
    assert.deepEqual(problems, [
      `completeness: ${ERRORS_ROUTE} does not list getEvent (GET /v1/events/{eventId}) under 400`,
      `completeness: ${ERRORS_ROUTE} does not list the status 409`,
    ]);
  });

  test('givenStatusWithoutClientActionOrActionForUnknownStatus_whenChecked_thenFails', () => {
    // When: 409 has no action and 418 is not a status any public operation answers with
    const problems = errorsReferenceProblems(model, { [ERRORS_ROUTE]: complete }, remedies, { '400': actions['400'], '418': 'Brew tea.' });

    // Then
    assert.deepEqual(problems.slice(0, 2), [
      'completeness: the error status 409 has no client action in remedies.json (statusActions)',
      'completeness: remedies.json has a client action for 418, which no public operation answers with',
    ]);
  });

  test('givenErrorsPageWithoutTheDeliveryErrorCodeOrAnAction_whenCompletenessChecked_thenFails', () => {
    // Given: the codes section is missing and 409's section shows another action
    const withoutCodes = complete.replace(/<div id="code-http-5xx">[\s\S]*?<\/div>/, '').replace('Use a new key.', 'Something else.');

    // When
    const problems = errorsReferenceProblems(model, { [ERRORS_ROUTE]: withoutCodes }, remedies, actions);

    // Then
    assert.deepEqual(problems, [
      `completeness: ${ERRORS_ROUTE} does not show the client action of 409`,
      `completeness: ${ERRORS_ROUTE} has no row for the delivery error code HTTP_5XX`,
    ]);
  });
});
