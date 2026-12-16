import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { isCut, watchTruncation } from '#components/TruncatedText/truncation.ts';
import type { TruncationEnvironment } from '#components/TruncatedText/truncation.ts';

// TruncatedText's measurement (F.9 PR reviews 2 and 6): a value is a Tab stop with a description and
// a tooltip only while it is cut, measured again when its box changes and when web fonts finish
// loading (the web font's swap widens the text without changing a box already at its maximum width).

/** An element whose widths the test sets. */
function element(scrollWidth: number, clientWidth: number): Element & { scrollWidth: number; clientWidth: number } {
  return { scrollWidth, clientWidth } as unknown as Element & { scrollWidth: number; clientWidth: number };
}

/** A ResizeObserver, a FontFaceSet and their listeners that the test fires. */
function environment(): {
  env: TruncationEnvironment;
  resize: () => void;
  fontsLoaded: () => void;
  ready: () => void;
  observing: () => number;
  fontListeners: () => number;
} {
  let resizeCallbacks: Array<() => void> = [];
  const fontListeners = new Set<() => void>();
  let resolveReady: () => void = () => undefined;
  const ready = new Promise<void>((resolve) => {
    resolveReady = resolve;
  });
  class FakeResizeObserver {
    readonly #callback: () => void;
    constructor(callback: () => void) {
      this.#callback = callback;
    }
    observe(): void {
      resizeCallbacks.push(this.#callback);
    }
    disconnect(): void {
      resizeCallbacks = resizeCallbacks.filter((callback) => callback !== this.#callback);
    }
  }
  return {
    env: {
      ResizeObserver: FakeResizeObserver,
      fonts: {
        ready,
        addEventListener: (_type, listener) => void fontListeners.add(listener),
        removeEventListener: (_type, listener) => void fontListeners.delete(listener),
      },
    },
    resize: () => resizeCallbacks.forEach((callback) => callback()),
    fontsLoaded: () => fontListeners.forEach((listener) => listener()),
    ready: resolveReady,
    observing: () => resizeCallbacks.length,
    fontListeners: () => fontListeners.size,
  };
}

// ==================== MEASUREMENT TESTS ====================

describe('truncation', () => {
  test('givenTextWiderThanItsBox_whenMeasured_thenCut', () => {
    assert.deepEqual([isCut(element(321, 320)), isCut(element(320, 320)), isCut(element(100, 320))], [true, false, false]);
  });

  test('givenWatchedValue_whenItsBoxShrinks_thenReportedCut', () => {
    // Given
    const fake = environment();
    const value = element(300, 320);
    const reports: boolean[] = [];
    watchTruncation(value, (cut) => reports.push(cut), fake.env);

    // When: the column narrows (a 320 px viewport)
    value.clientWidth = 200;
    fake.resize();

    // Then
    assert.deepEqual(reports, [false, true]);
  });

  test('givenValueAtItsMaximumWidth_whenWebFontLoadsWider_thenReportedCutWithoutAResize', async () => {
    // Given: the fallback font fits, its box already at the maximum width
    const fake = environment();
    const value = element(320, 320);
    const reports: boolean[] = [];
    watchTruncation(value, (cut) => reports.push(cut), fake.env);

    // When: the web font loads and the text is wider, the box unchanged
    value.scrollWidth = 340;
    fake.fontsLoaded();
    fake.ready();
    await Promise.resolve();
    await Promise.resolve();

    // Then: both font signals measured again
    assert.deepEqual(reports, [false, true, true]);
  });

  test('givenStoppedWatch_whenSignalsArrive_thenNothingReportedAndListenersRemoved', async () => {
    // Given
    const fake = environment();
    const value = element(300, 320);
    const reports: boolean[] = [];
    const stop = watchTruncation(value, (cut) => reports.push(cut), fake.env);

    // When
    stop();
    value.scrollWidth = 400;
    fake.resize();
    fake.ready();
    await Promise.resolve();
    await Promise.resolve();

    // Then
    assert.deepEqual(reports, [false]);
    assert.equal(fake.observing(), 0);
    assert.equal(fake.fontListeners(), 0);
  });
});
