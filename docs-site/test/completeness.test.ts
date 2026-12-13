// Unit tests of scripts/check-completeness.ts (Section 6.7): the receiver pages (DD.1) and the API reference (DD.2).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { SIGNATURES_ROUTE, VERIFY_GUIDE_ROUTE, check, codeTexts, contractHeaders, referenceProblems } from '../scripts/check-completeness.ts';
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
