// The page-level motion controller (maintainer authorisation 2026-12-15, section 10; plan 8.3,
// decision 165). One per page, shared by every moving component: the hero lifecycle, the scroll
// story chapters and the playground's traces. It owns three facts and tells every subscriber when
// one changes:
// - reduced: prefers-reduced-motion, read live (a change at runtime counts at once);
// - paused: the visitor's page-level "Pause animations" choice (<motion-control>);
// - hidden: the tab is hidden.
//
// Precedence, the same for every component:
// 1. Reduced motion: nothing autoplays and nothing tweens; components show static states and allow
//    discrete steps only.
// 2. Page-level pause: every running animation stops where it is and nothing autoplays. A
//    component's own explicit Play is still honoured (an explicit user request for that one
//    component); it does not clear the page-level pause, and pausing the page again stops it.
//    Releasing the page-level pause resumes what it stopped (and what rule 4 stopped meanwhile).
// 3. A component's own Pause: it stays paused until its own Play; releasing the page-level pause,
//    the tab becoming visible again or the component scrolling back into view never resumes it.
// 4. Hidden tab and off-screen: running animations pause and resume automatically, but never
//    override 1 to 3. A component's own Play under the page-level pause survives them (it resumes
//    when the tab or the component is back), and releasing the page-level pause also resumes what
//    they stopped meanwhile.
// One-time starts (the hero's single autoplay): a page-level pause that suppressed one uses it up,
// so releasing the pause later never starts a surprise playback.
// CSS animations follow through html[data-motion-paused]; they may only decorate, never reveal
// content, because a paused entry animation stays on its first keyframe. base.css sets
// animation-play-state: paused everywhere and tokens.css zeroes the --hr-duration-* tokens, so
// transitions built on them stop moving too, while the page-level pause is on.
// The state is not stored: it lasts as long as the page (pending decision 205).

export interface MotionState {
  reduced: boolean;
  paused: boolean;
  hidden: boolean;
}

type Listener = (state: MotionState, previous: MotionState) => void;

export interface MotionController {
  readonly state: MotionState;
  subscribe(listener: Listener): () => void;
  setPaused(paused: boolean): void;
  /** Whether a component may start an animation by itself (autoplay, scroll-driven builds). */
  autoplayAllowed(): boolean;
}

function create(): MotionController {
  const query = matchMedia('(prefers-reduced-motion: reduce)');
  let state: MotionState = { reduced: query.matches, paused: false, hidden: document.visibilityState === 'hidden' };
  const listeners = new Set<Listener>();
  const update = (change: Partial<MotionState>) => {
    const previous = state;
    state = { ...state, ...change };
    if (previous.reduced === state.reduced && previous.paused === state.paused && previous.hidden === state.hidden) return;
    document.documentElement.toggleAttribute('data-motion-paused', state.paused);
    for (const listener of [...listeners]) listener(state, previous);
  };
  query.addEventListener('change', () => update({ reduced: query.matches }));
  document.addEventListener('visibilitychange', () => update({ hidden: document.visibilityState === 'hidden' }));
  return {
    get state() {
      return state;
    },
    subscribe(listener) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    setPaused(paused) {
      update({ paused });
    },
    autoplayAllowed() {
      return !state.reduced && !state.paused && !state.hidden;
    },
  };
}

const KEY = Symbol.for('marketing-site.motion');

/** The page's controller (one per document, whichever bundle asks first creates it). */
export function motion(): MotionController {
  const registry = globalThis as unknown as Record<symbol, MotionController | undefined>;
  registry[KEY] ??= create();
  return registry[KEY]!;
}
