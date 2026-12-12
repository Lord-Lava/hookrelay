// Unit tests of scripts/public-openapi.ts (Section 6.3).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { origins } from '../src/brand.ts';
import { compareWithBaseline, findInternalReferences, project } from '../scripts/public-openapi.ts';

function contract(description = 'Accepts an event.'): Record<string, never> {
  return {
    openapi: '3.1.0',
    info: { title: 'API', version: '1.0.0', description },
    servers: [{ url: 'http://localhost:8080' }],
    tags: [{ name: 'console' }, { name: 'events' }],
    paths: {
      '/v1/events': { post: { summary: 'Send', 'x-internal': true, responses: { '202': { $ref: '#/components/responses/Accepted' } } } },
      '/v1/console/projects': { get: { security: [{ consoleBearer: [] }], responses: { '200': { $ref: '#/components/responses/ConsoleOnly' } } } },
    },
    components: {
      securitySchemes: { ProjectApiKey: { type: 'apiKey' }, consoleBearer: { type: 'http' } },
      responses: { Accepted: { description: 'Accepted', content: { 'application/json': { schema: { $ref: '#/components/schemas/Event' } } } },
        ConsoleOnly: { description: 'Console' } },
      schemas: { Event: { type: 'object' }, Unused: { type: 'string' } },
    },
    'x-unmatched-requests': { description: 'internal' },
  } as never;
}

describe('public OpenAPI projection', () => {
  test('givenConsolePathInProjection_whenProjected_thenRemoved', () => {
    // When
    const projection = project(contract()) as Record<string, any>;

    // Then
    assert.deepEqual(Object.keys(projection.paths), ['/v1/events']);
    assert.deepEqual(projection.tags, [{ name: 'events' }]);
    assert.deepEqual(Object.keys(projection.components.securitySchemes), ['ProjectApiKey']);
  });

  test('givenExtensionsAndUnreferencedComponents_whenProjected_thenRemovedAndPublicServerSet', () => {
    // When
    const projection = project(contract()) as Record<string, any>;

    // Then
    assert.equal(projection['x-unmatched-requests'], undefined);
    assert.equal(projection.paths['/v1/events'].post['x-internal'], undefined);
    assert.deepEqual(Object.keys(projection.components.responses), ['Accepted']);
    assert.deepEqual(Object.keys(projection.components.schemas), ['Event']);
    assert.deepEqual(projection.servers, [{ url: origins.api }]);
  });

  test('givenAdrReferenceInDescription_whenProjected_thenFails', () => {
    // Given
    const projection = project(contract('Delivery history (ADR-023), see docs/AUTH_PLAN.md and step A.5 (D-A16).'));

    // When
    const violations = compareWithBaseline(findInternalReferences(projection), []);

    // Then
    for (const reference of ['ADR-023', 'AUTH_PLAN.md', 'A.5', 'D-A16']) {
      assert.ok(violations.some((violation) => violation.includes(reference)), `${reference}: ${violations.join('\n')}`);
    }
  });

  test('givenBaselineEntryNoLongerPresent_whenCompared_thenFailsSoTheBaselineShrinks', () => {
    // When
    const violations = compareWithBaseline([], [{ pointer: '/info/description', rule: 'adr-number', match: 'ADR-001' }]);

    // Then
    assert.equal(violations.length, 1);
    assert.match(violations[0]!, /no longer occurs/);
  });

  test('givenBaselinedReference_whenCompared_thenTolerated', () => {
    // Given
    const findings = findInternalReferences(project(contract('See ADR-023.')));

    // When / Then
    assert.deepEqual(compareWithBaseline(findings, findings), []);
  });
});
