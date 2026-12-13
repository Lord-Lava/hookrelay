// Unit tests of scripts/public-openapi.ts (Section 6.3).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { origins } from '../src/brand.ts';
import { project, projectionProblems, publicProjection, type JsonObject } from '../scripts/public-openapi.ts';

/** The parts of a projection the tests read. */
interface Projection extends JsonObject {
  paths: Record<string, Record<string, JsonObject>>;
  components: Record<string, JsonObject>;
}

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
    const projection = project(contract()) as Projection;

    // Then
    assert.deepEqual(Object.keys(projection.paths), ['/v1/events']);
    assert.deepEqual(projection.tags, [{ name: 'events' }]);
    assert.deepEqual(Object.keys(projection.components.securitySchemes!), ['ProjectApiKey']);
  });

  test('givenExtensionsAndUnreferencedComponents_whenProjected_thenRemovedAndPublicServerSet', () => {
    // When
    const projection = project(contract()) as Projection;

    // Then
    assert.equal(projection['x-unmatched-requests'], undefined);
    assert.equal(projection.paths['/v1/events']!.post!['x-internal'], undefined);
    assert.deepEqual(Object.keys(projection.components.responses!), ['Accepted']);
    assert.deepEqual(Object.keys(projection.components.schemas!), ['Event']);
    assert.deepEqual(projection.servers, [{ url: origins.api }]);
  });

  test('givenAdrReferenceInDescription_whenProjected_thenFails', () => {
    // Given
    const projection = project(contract('Delivery history (ADR-023), see docs/AUTH_PLAN.md and step A.5 (D-A16).'));

    // When
    const problems = projectionProblems(projection);

    // Then: every reference is reported; none is tolerated
    for (const reference of ['ADR-023', 'AUTH_PLAN.md', 'A.5', 'D-A16']) {
      assert.ok(problems.some((problem) => problem.includes(reference)), `${reference}: ${problems.join('\n')}`);
    }
  });

  test('givenConsolePathInText_whenProjected_thenFails', () => {
    // When
    const problems = projectionProblems(project(contract('The dashboard calls /v1/console/projects.')));

    // Then
    assert.deepEqual(problems, ['public-openapi: console path in the text at /info/description']);
  });

  test('givenConsoleOrExtensionMentionInText_whenProjected_thenFails', () => {
    // Given: public text that points at the console and at an extension the projection drops
    const text = 'Every path except the console routes requires X-Api-Key; see the x-unmatched-requests extension.';

    // When
    const problems = projectionProblems(project(contract(text)));

    // Then
    assert.deepEqual(problems, ['public-openapi: the console is mentioned in the text at /info/description',
      'public-openapi: the extension x-unmatched-requests is mentioned in the text at /info/description']);
  });

  test('givenHeaderNamesAndHyphenatedWords_whenProjected_thenNoMentionFound', () => {
    // Given: X- headers and words that only contain "x-" are not extensions
    const text = 'Send X-Api-Key and X-Request-Id; the max-age of Strict-Transport-Security is one year.';

    // Then
    assert.deepEqual(projectionProblems(project(contract(text))), []);
  });

  test('givenProjectionWithAnExtensionOrAnotherServer_whenChecked_thenFails', () => {
    // Given: a projection changed after project() ran
    const projection = project(contract()) as Projection;
    projection.paths['/v1/events']!.post!['x-internal'] = true;
    projection.servers = [{ url: 'http://localhost:8080' }];

    // When
    const problems = projectionProblems(projection);

    // Then
    assert.ok(problems.some((problem) => problem.includes('extension x-internal')), problems.join('\n'));
    assert.ok(problems.some((problem) => problem.includes('servers must be exactly')), problems.join('\n'));
  });

  test('givenCleanContract_whenProjected_thenNoProblems', () => {
    assert.deepEqual(projectionProblems(project(contract())), []);
  });

  test('givenRepositoryContract_whenProjected_thenNoProblemsAndOnlyMachineOperations', () => {
    // When
    const { projection, problems } = publicProjection();

    // Then
    assert.deepEqual(problems, []);
    assert.ok(Object.keys(projection.paths as object).every((route) => !route.startsWith('/v1/console/')));
  });
});
