/**
 * The fixed placement of a tooltip next to its anchor (its parent element), kept inside the
 * viewport: above the anchor, or below it when there is no room above. A table region that scrolls
 * sideways clips everything in it on both axes, so an absolutely positioned tooltip there was cut
 * off (F.9 accessibility review A7, PR review 5). Set through the CSSOM, which the style-src policy
 * does not govern (design H.2); `data-below` tells the stylesheet on which side to put the pointer
 * bridge. The environment is a parameter so the unit tests can drive it.
 */

/** The tooltip's distance from the viewport's edges and from its anchor, in CSS px. */
const EDGE_PX = 8;
const GAP_PX = 4;

interface Box {
  readonly top: number;
  readonly bottom: number;
  readonly left: number;
  readonly width: number;
  readonly height: number;
}

/** The parts of a tooltip element the placement reads and writes (an `HTMLElement` in the browser). */
export interface TooltipElement {
  readonly parentElement: { getBoundingClientRect(): Box } | null;
  getBoundingClientRect(): Box;
  readonly style: { setProperty(property: string, value: string): void };
  toggleAttribute(name: string, force: boolean): boolean;
  readonly dataset: Record<string, string | undefined>;
}

export interface PlacementEnvironment<Tooltip extends TooltipElement> {
  /** The viewport's size and the target of the scroll and resize listeners (`window`). */
  readonly window: {
    readonly innerWidth: number;
    readonly innerHeight: number;
    addEventListener(type: 'scroll' | 'resize', listener: () => void, capture?: boolean): void;
    removeEventListener(type: 'scroll' | 'resize', listener: () => void, capture?: boolean): void;
  };
  readonly ResizeObserver: new (callback: () => void) => { observe(target: Tooltip): void; disconnect(): void };
}

/**
 * Places `tooltip` and reports whether it did. A tooltip the stylesheet hides (`display: none`: the
 * pointer left a value that mouse focus, which is not `:focus-visible`, keeps shown, or Escape
 * dismissed it) has an empty box; placing it from that box would put it in the wrong spot, where it
 * would stay when it showed again, so it is left where it is (F.9 PR review of the fixes, L1).
 */
export function placeTooltip(tooltip: TooltipElement, viewport: { readonly innerWidth: number; readonly innerHeight: number }): boolean {
  const anchor = tooltip.parentElement?.getBoundingClientRect();
  const box = tooltip.getBoundingClientRect();
  if (anchor === undefined || (box.width === 0 && box.height === 0)) {
    return false;
  }
  const left = Math.min(Math.max(anchor.left, EDGE_PX), Math.max(EDGE_PX, viewport.innerWidth - EDGE_PX - box.width));
  const above = anchor.top - GAP_PX - box.height;
  const below = above < EDGE_PX && anchor.bottom + GAP_PX + box.height <= viewport.innerHeight - EDGE_PX;
  const top = below ? anchor.bottom + GAP_PX : Math.max(EDGE_PX, above);
  tooltip.style.setProperty('left', `${Math.round(left)}px`);
  tooltip.style.setProperty('top', `${Math.round(top)}px`);
  tooltip.toggleAttribute('data-below', below);
  return true;
}

/**
 * Keeps `tooltip` placed while it may show: now, on every scroll (in any scroll container) and
 * resize, and whenever its own box changes, which includes the moment the stylesheet shows it again
 * after hiding it (a `ResizeObserver` reports that change after layout and before paint). Marks it
 * `data-placed` once a placement succeeded; the stylesheets keep a tooltip invisible until then,
 * since unplaced it would show at the viewport's corner. Returns the function that stops.
 */
export function keepTooltipPlaced<Tooltip extends TooltipElement>(tooltip: Tooltip, environment: PlacementEnvironment<Tooltip>): () => void {
  const place = (): void => {
    if (placeTooltip(tooltip, environment.window)) {
      tooltip.dataset['placed'] = '';
    }
  };
  place();
  const observer = new environment.ResizeObserver(place);
  observer.observe(tooltip);
  environment.window.addEventListener('scroll', place, true);
  environment.window.addEventListener('resize', place);
  return () => {
    observer.disconnect();
    environment.window.removeEventListener('scroll', place, true);
    environment.window.removeEventListener('resize', place);
    delete tooltip.dataset['placed'];
  };
}
