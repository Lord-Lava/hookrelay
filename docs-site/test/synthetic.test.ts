// What stops a marketing capture, and the outline the drift check compares (e2e-quickstart/synthetic.ts).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { realShapes, stableOutline } from '../e2e-quickstart/synthetic.ts';

test('givenRealKeyShapeOnScreen_whenCapturing_thenCaptureAborts', () => {
  // Built at run time, so no secret scan meets a whole one.
  const cases: [string, string][] = [
    [`hr_live_${'a1'.repeat(6)}_${'B2'.repeat(21)}c`, 'an API key'],
    [`whsec_${'Ab1+'.repeat(10)}Ab1=`, 'a signing secret'],
    [`hri_${'x9'.repeat(12)}`, 'an invitation token'],
    [['eyJhbGciOiJIUzI1NiJ9', 'eyJzdWIiOiIxMjM0NTYifQ'].join('.'), 'a JSON Web Token'],
    ['from 10.0.0.12.', 'an IPv4 address'],
    ['at fe80::1:2', 'an IPv6 address'],
    ['someone@corp-mail.io', 'an email address outside the reserved names'],
    ['someone@example.com.evil.io', 'an email address outside the reserved names'],
  ];
  for (const [text, kind] of cases) assert.deepEqual(realShapes(`<p>${text}</p>`), [kind], kind);
});

test('givenSyntheticScreen_whenCapturing_thenNothingFound', () => {
  assert.deepEqual(realShapes('dana.fischer@example.test ana@acme.example hr_live_ordersvc0001_… https://receiver.example.com/hook/ok 16 Nov 2026, 09:17:58 1.2.3.4.5 a::before'), []);
});

test('givenTwoRunsOfOneScreen_whenOutlined_thenEqualAndAChangeOfWordsShows', () => {
  const run = (id: string, short: string, duration: number, order: string[]) => [`- text: Delivery ID ${id}`, `- link "${short}…"`, `- cell "${duration} ms"`, ...order].join('\n');
  const first = run('479a7454-ffed-4d25-8e68-3b8274ffe96c', '479a7454', 116, ['- cell "ok"', '- cell "gone"']);
  const second = run('fb2d17f0-0000-4d25-8e68-3b8274ffe96c', 'abcdefab', 6, ['- cell "gone"', '- cell "ok"']);
  assert.equal(stableOutline(first), stableOutline(second));
  assert.notEqual(stableOutline(first), stableOutline(first.replace('Delivery ID', 'ID')));
});
