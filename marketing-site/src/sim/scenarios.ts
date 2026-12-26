// The synthetic scenarios the site runs through the engine (plan 8.2 and 10.2). Endpoint answers
// and the replay are the scenario; every wait, budget, deadline and classification is the engine's,
// from the contract. Event data is synthetic.
import type { Scenario } from './engine.ts';

const orderCreated = { eventType: 'order.created', data: '{"orderId":"ord_1001","amount":"10.00","currency":"EUR"}' };

/**
 * S1, the hero's "Mixed outcomes" (Figure 1): A answers 200; B answers 503, then times out, then
 * answers 200; C answers 410, is dead-lettered at once, and you replay it later, when it answers 200.
 */
export const heroScenario: Scenario = {
  endpoints: [
    { id: 'A', responses: [{ kind: 'status', status: 200 }] },
    { id: 'B', responses: [{ kind: 'status', status: 503 }, { kind: 'timeout' }, { kind: 'status', status: 200 }] },
    { id: 'C', responses: [{ kind: 'status', status: 410 }, { kind: 'status', status: 200 }] },
  ],
  submissions: [{ at: 0, idempotencyKey: 'order-1001', ...orderCreated }],
  // "Later, you replay": the replay is a request someone makes; ten minutes is illustrative.
  replays: [{ endpoint: 'C', afterDeadLetterSeconds: 600, idempotencyKey: 'replay-c-1', reason: 'receiver fixed' }],
};

/** The seed of the hero's run (any seed tells the same story; the order across lanes varies). */
export const heroSeed = 20261215;
