import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { keepTooltipPlaced, placeTooltip } from '#components/Tooltip/placement.ts';
import type { PlacementEnvironment, TooltipElement } from '#components/Tooltip/placement.ts';

// The fixed placement of the tooltips of TruncatedText and RelativeTime (F.9 PR review 5 and the
// review of its fixes, L1): a tooltip that its component still counts as shown can be hidden by the
// stylesheet (mouse focus without :focus-visible after the pointer leaves, or Escape), and a scroll
// meanwhile must not place it from its empty box, where it would stay when it showed again.

const VIEWPORT = { innerWidth: 1280, innerHeight: 800 };

interface Rect {
  top: number;
  bottom: number;
  left: number;
  width: number;
  height: number;
}

/** A tooltip and its anchor whose boxes the test sets; `hide()` is the stylesheet's `display: none`. */
class FakeTooltip implements TooltipElement {
  readonly anchor: Rect = { top: 300, bottom: 320, left: 100, width: 200, height: 20 };
  readonly shownBox = { width: 240, height: 40 };
  displayed = true;
  readonly position = new Map<string, string>();
  readonly attributes = new Set<string>();
  readonly dataset: Record<string, string | undefined> = {};
  readonly parentElement = { getBoundingClientRect: (): Rect => ({ ...this.anchor }) };
  readonly style = { setProperty: (property: string, value: string): void => void this.position.set(property, value) };

  getBoundingClientRect(): Rect {
    const { width, height } = this.displayed ? this.shownBox : { width: 0, height: 0 };
    return { top: 0, bottom: height, left: 0, width, height };
  }

  toggleAttribute(name: string, force: boolean): boolean {
    if (force) {
      this.attributes.add(name);
    } else {
      this.attributes.delete(name);
    }
    return force;
  }

  placedAt(): { readonly left: string | undefined; readonly top: string | undefined } {
    return { left: this.position.get('left'), top: this.position.get('top') };
  }
}

/** `window` and a ResizeObserver whose scroll, resize and box-change notifications the test fires. */
function environment(): {
  env: PlacementEnvironment<FakeTooltip>;
  scroll: () => void;
  boxChanged: () => void;
  listeners: () => number;
  observing: () => number;
} {
  const listeners = new Set<() => void>();
  let observed: Array<() => void> = [];
  class FakeResizeObserver {
    readonly #callback: () => void;
    constructor(callback: () => void) {
      this.#callback = callback;
    }
    observe(): void {
      observed.push(this.#callback);
    }
    disconnect(): void {
      observed = observed.filter((callback) => callback !== this.#callback);
    }
  }
  return {
    env: {
      window: {
        ...VIEWPORT,
        addEventListener: (_type, listener) => void listeners.add(listener),
        removeEventListener: (_type, listener) => void listeners.delete(listener),
      },
      ResizeObserver: FakeResizeObserver,
    },
    scroll: () => listeners.forEach((listener) => listener()),
    boxChanged: () => observed.forEach((callback) => callback()),
    listeners: () => listeners.size,
    observing: () => observed.length,
  };
}

// ==================== PLACEMENT TESTS ====================

describe('tooltip placement', () => {
  test('givenRoomAboveTheAnchor_whenPlaced_thenAboveIt', () => {
    // Given
    const tooltip = new FakeTooltip();

    // When
    const placed = placeTooltip(tooltip, VIEWPORT);

    // Then: 4 px above the anchor, at its left edge, the pointer bridge below
    assert.equal(placed, true);
    assert.deepEqual(tooltip.placedAt(), { left: '100px', top: '256px' });
    assert.equal(tooltip.attributes.has('data-below'), false);
  });

  test('givenNoRoomAboveAndAnchorNearTheRightEdge_whenPlaced_thenBelowItInsideTheViewport', () => {
    // Given
    const tooltip = new FakeTooltip();
    Object.assign(tooltip.anchor, { top: 10, bottom: 30, left: 1200 });

    // When
    placeTooltip(tooltip, VIEWPORT);

    // Then: 8 px from the right edge (1280 - 8 - 240), 4 px below the anchor
    assert.deepEqual(tooltip.placedAt(), { left: '1032px', top: '34px' });
    assert.equal(tooltip.attributes.has('data-below'), true);
  });

  test('givenTooltipHiddenByTheStylesheet_whenPlaced_thenLeftWhereItWas', () => {
    // Given: placed while shown, then hidden (its box empty) while its component still shows it
    const tooltip = new FakeTooltip();
    placeTooltip(tooltip, VIEWPORT);
    tooltip.displayed = false;
    Object.assign(tooltip.anchor, { top: 10, bottom: 30, left: 1200 });

    // When
    const placed = placeTooltip(tooltip, VIEWPORT);

    // Then: not placed from the empty box
    assert.equal(placed, false);
    assert.deepEqual(tooltip.placedAt(), { left: '100px', top: '256px' });
  });
});

// ==================== KEPT PLACED TESTS ====================

describe('keeping a tooltip placed', () => {
  test('givenShownTooltip_whenKeptPlacedAndScrolled_thenPlacedAgainAndMarked', () => {
    // Given
    const fake = environment();
    const tooltip = new FakeTooltip();
    keepTooltipPlaced(tooltip, fake.env);
    assert.equal(tooltip.dataset['placed'], '');

    // When: the list scrolls the anchor up
    Object.assign(tooltip.anchor, { top: 200, bottom: 220 });
    fake.scroll();

    // Then
    assert.deepEqual(tooltip.placedAt(), { left: '100px', top: '156px' });
  });

  test('givenTooltipHiddenWhileShownAndScrolled_whenTheStylesheetShowsItAgain_thenPlacedFromItsRealBox', () => {
    // Given: shown and placed; the pointer leaves a value that mouse focus keeps shown, so the
    // stylesheet hides the tooltip; the page scrolls meanwhile
    const fake = environment();
    const tooltip = new FakeTooltip();
    keepTooltipPlaced(tooltip, fake.env);
    tooltip.displayed = false;
    fake.boxChanged();
    Object.assign(tooltip.anchor, { top: 10, bottom: 30, left: 1200 });
    fake.scroll();

    // When: the pointer returns and the stylesheet shows it again, its box no longer empty
    tooltip.displayed = true;
    fake.boxChanged();

    // Then: placed for the anchor's new position from its real size, inside the viewport
    assert.deepEqual(tooltip.placedAt(), { left: '1032px', top: '34px' });
    assert.equal(tooltip.attributes.has('data-below'), true);
  });

  test('givenTooltipHiddenWhenItsComponentShowsIt_whenKeptPlaced_thenMarkedOnlyOncePlaced', () => {
    // Given: shown by programmatic focus that is not :focus-visible, so the stylesheet hides it
    const fake = environment();
    const tooltip = new FakeTooltip();
    tooltip.displayed = false;

    // When
    keepTooltipPlaced(tooltip, fake.env);

    // Then: unmarked, so it cannot show at the viewport's corner, until the stylesheet shows it
    assert.equal(tooltip.dataset['placed'], undefined);
    tooltip.displayed = true;
    fake.boxChanged();
    assert.equal(tooltip.dataset['placed'], '');
    assert.deepEqual(tooltip.placedAt(), { left: '100px', top: '256px' });
  });

  test('givenStoppedPlacement_whenSignalsArrive_thenNothingPlacedAndListenersRemoved', () => {
    // Given
    const fake = environment();
    const tooltip = new FakeTooltip();
    const stop = keepTooltipPlaced(tooltip, fake.env);

    // When
    stop();
    Object.assign(tooltip.anchor, { top: 200, bottom: 220 });
    fake.scroll();
    fake.boxChanged();

    // Then
    assert.deepEqual(tooltip.placedAt(), { left: '100px', top: '256px' });
    assert.equal(tooltip.dataset['placed'], undefined);
    assert.equal(fake.listeners(), 0);
    assert.equal(fake.observing(), 0);
  });
});
