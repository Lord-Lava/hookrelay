import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { readBoundedText } from '#server/security/bounded-body.ts';

// The bounded request-body reader of the invitation stash and the theme route: the declared length
// and the stream are both bounded, and only UTF-8 text is returned.

const URL_ = 'http://localhost:3001/x';

function post(body: BodyInit | null, headers: Record<string, string> = {}): Request {
  return new Request(URL_, { method: 'POST', headers, body });
}

function chunked(chunks: readonly Uint8Array[]): Request {
  let index = 0;
  const stream = new ReadableStream<Uint8Array>({
    pull(controller) {
      const chunk = chunks[index];
      index += 1;
      if (chunk === undefined) {
        controller.close();
      } else {
        controller.enqueue(chunk);
      }
    },
  });
  return new Request(URL_, { method: 'POST', body: stream, duplex: 'half' } as RequestInit & { duplex: 'half' });
}

// ==================== BOUND TESTS ====================

describe('readBoundedText', () => {
  test('givenBodyOfExactlyTheBound_whenRead_thenItsText', async () => {
    // When / Then
    assert.equal(await readBoundedText(post('a'.repeat(16)), 16), 'a'.repeat(16));
  });

  test('givenNoBody_whenRead_thenEmptyText', async () => {
    // When / Then
    assert.equal(await readBoundedText(post(null), 16), '');
  });

  const refused: ReadonlyArray<readonly [string, () => Request]> = [
    ['a declared length above the bound', () => post('a', { 'content-length': '17' })],
    ['a malformed declared length', () => post('a', { 'content-length': '1e3' })],
    ['a body one byte above the bound', () => post('a'.repeat(17))],
    ['a chunked stream above the bound', () => chunked([new Uint8Array(10).fill(97), new Uint8Array(10).fill(97)])],
    ['bytes that are not UTF-8', () => chunked([new Uint8Array([0x74, 0x68, 0xff, 0xfe])])],
  ];
  for (const [name, request] of refused) {
    test(`givenRequestWith_${name.replaceAll(' ', '_')}_whenRead_thenNull`, async () => {
      // When / Then
      assert.equal(await readBoundedText(request(), 16), null);
    });
  }
});
