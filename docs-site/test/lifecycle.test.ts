// Unit tests of src/reference/lifecycle.ts: the delivery states and transitions of the DeliveryStatus
// schema, the rows of the DeliveryErrorCode table, and the generated lifecycle diagram (Section 5.4).
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { DIAGRAM, deliveryStates, diagram, errorCodeRows } from '../src/reference/lifecycle.ts';

const STATUS = {
  type: 'string',
  enum: ['PENDING', 'IN_PROGRESS', 'DELIVERED'],
  description: 'The state.\n\nLegal transitions:\n\n- PENDING: IN_PROGRESS\n- IN_PROGRESS: DELIVERED, PENDING\n- DELIVERED: none',
};

const CODES = {
  type: 'string',
  description: 'Codes.\n\n| Code | Fields | Retried | Meaning |\n|---|---|---|---|\n| `HTTP_5XX` | attempt, delivery | yes | A `5xx` status. |',
};

describe('delivery lifecycle', () => {
  test('givenDeliveryStatusSchema_whenRead_thenEveryStateWithItsTransitionsInOrder', () => {
    assert.deepEqual(deliveryStates({ DeliveryStatus: STATUS }), [
      { name: 'PENDING', next: ['IN_PROGRESS'] },
      { name: 'IN_PROGRESS', next: ['DELIVERED', 'PENDING'] },
      { name: 'DELIVERED', next: [] },
    ]);
  });

  test('givenTransitionToAnUnknownState_whenRead_thenThrows', () => {
    const schema = { ...STATUS, description: STATUS.description.replace('DELIVERED, PENDING', 'DELIVERED, ARCHIVED') };
    assert.throws(() => deliveryStates({ DeliveryStatus: schema }), /moves to ARCHIVED/);
  });

  test('givenStateWithoutTransitionLine_whenRead_thenThrows', () => {
    const schema = { ...STATUS, enum: [...STATUS.enum, 'CANCELLED'] };
    assert.throws(() => deliveryStates({ DeliveryStatus: schema }), /no transitions for CANCELLED/);
  });

  test('givenTransitionLineForAStateOutsideTheEnum_whenRead_thenThrows', () => {
    const schema = { ...STATUS, description: `${STATUS.description}\n- RETIRED: none` };
    assert.throws(() => deliveryStates({ DeliveryStatus: schema }), /names RETIRED/);
  });

  test('givenMissingSchema_whenRead_thenThrows', () => {
    assert.throws(() => deliveryStates({}), /no DeliveryStatus schema/);
  });

  test('givenStates_whenLaidOut_thenEveryNodeInsideTheViewAndEveryEdgeDrawn', () => {
    // When
    const { nodes, edges } = diagram(deliveryStates({ DeliveryStatus: STATUS }));

    // Then: one node per state inside the view box, one path per transition
    assert.deepEqual(nodes.map((node) => node.name), ['PENDING', 'IN_PROGRESS', 'DELIVERED']);
    for (const node of nodes) {
      assert.ok(node.x - DIAGRAM.boxWidth / 2 >= 0 && node.x + DIAGRAM.boxWidth / 2 <= DIAGRAM.width, node.name);
      assert.ok(node.y - DIAGRAM.boxHeight / 2 >= 0 && node.y + DIAGRAM.boxHeight / 2 <= DIAGRAM.height, node.name);
    }
    assert.deepEqual(edges.map((edge) => `${edge.from}>${edge.to}`), ['PENDING>IN_PROGRESS', 'IN_PROGRESS>DELIVERED', 'IN_PROGRESS>PENDING']);
    for (const edge of edges) assert.match(edge.path, /^M [\d.-]+ [\d.-]+ Q [\d.-]+ [\d.-]+ [\d.-]+ [\d.-]+$/);
  });

  test('givenTwoWayPair_whenLaidOut_thenTheTwoEdgesBendApart', () => {
    // When: PENDING and IN_PROGRESS move to each other
    const { edges } = diagram(deliveryStates({ DeliveryStatus: STATUS }));
    const forward = edges.find((edge) => edge.from === 'PENDING')!.path;
    const back = edges.find((edge) => edge.from === 'IN_PROGRESS' && edge.to === 'PENDING')!.path;

    // Then: the control points differ, so the arrows do not lie on top of each other
    assert.notEqual(forward.split(' Q ')[1]!.split(' ').slice(0, 2).join(' '), back.split(' Q ')[1]!.split(' ').slice(0, 2).join(' '));
  });
});

describe('delivery error codes', () => {
  test('givenErrorCodeTable_whenRead_thenRowsWithTheirMeaning', () => {
    const rows = errorCodeRows({ DeliveryErrorCode: CODES });
    assert.equal(rows.length, 1);
    assert.deepEqual({ ...rows[0], meaning: rows[0]!.meaning.map((run) => run.text).join('') },
      { code: 'HTTP_5XX', fields: 'attempt, delivery', retried: 'yes', meaning: 'A 5xx status.' });
  });

  test('givenTableWithAnotherHeader_whenRead_thenThrows', () => {
    const schema = { ...CODES, description: CODES.description.replace('| Retried |', '| Retry |') };
    assert.throws(() => errorCodeRows({ DeliveryErrorCode: schema }), /unexpected table header/);
  });

  test('givenDescriptionWithoutTable_whenRead_thenThrows', () => {
    assert.throws(() => errorCodeRows({ DeliveryErrorCode: { type: 'string', description: 'No table.' } }), /has no table/);
  });
});
