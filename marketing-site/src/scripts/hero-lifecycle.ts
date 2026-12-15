// <hero-lifecycle>: plays Figure 1 (plan 8.2 to 8.4) from the choreography the build computed with
// the simulation engine (data-choreography). Web Animations on opacity, transform and stroke
// offset only; the markup is the final frame, so cancelling every animation returns the figure to
// its static rendering (the rest frame, also the no-JavaScript and reduced-motion rendering).
// - Controls: Pause (a toggle with aria-pressed, first in the figure), Previous step, Next step
//   (aria-disabled at the ends), Play from the start. No key handlers of its own, no focus trap.
// - The status region speaks only after a step the visitor chose; autoplay never announces.
// - Autoplay only when motion is welcome (no prefers-reduced-motion, no Save-Data or
//   prefers-reduced-data, no slow-update screen, more than two cores, and smooth first frames), and
//   only while the figure is on screen; it pauses off screen and in a hidden tab, plays once and
//   stops at the rest frame. Under reduced motion the steps jump without tweening.
// - Text: none of its own. Every string it shows is already in the page (registered copy).

interface Cue {
  key: string;
  kind: 'reveal' | 'travel' | 'pulse' | 'draw' | 'emerge';
  at: number;
  duration: number;
  step: number;
}

interface Choreography {
  cues: Cue[];
  steps: { start: number; end: number }[];
  total: number;
}

type State = 'rest' | 'playing' | 'paused';

const SVG_NS = 'http://www.w3.org/2000/svg';
const EASE = 'cubic-bezier(0.2, 0, 0, 1)';
const REWIND_MS = 360;
const PROBE_FRAMES = 30;
const SLOW_FRAME_MS = 50;

function motionWelcome(): boolean {
  const connection = (navigator as Navigator & { connection?: { saveData?: boolean } }).connection;
  return !matchMedia('(prefers-reduced-motion: reduce)').matches
    && !matchMedia('(prefers-reduced-data: reduce)').matches
    && !matchMedia('(update: slow)').matches
    && connection?.saveData !== true
    && (navigator.hardwareConcurrency === undefined || navigator.hardwareConcurrency > 2);
}

/** Resolves true when the first frames come at a smooth rate. */
function smoothFrames(): Promise<boolean> {
  return new Promise((resolve) => {
    let count = 0;
    let first = 0;
    const frame = (time: number) => {
      if (count === 0) first = time;
      count += 1;
      if (count < PROBE_FRAMES) requestAnimationFrame(frame);
      else resolve((time - first) / (PROBE_FRAMES - 1) <= SLOW_FRAME_MS);
    };
    requestAnimationFrame(frame);
  });
}

class HeroLifecycle extends HTMLElement {
  private choreography: Choreography = { cues: [], steps: [], total: 0 };
  private animations: Animation[] = [];
  private particles: Element[] = [];
  private fading: Animation[] = [];
  private clock: Animation | null = null;
  private state: State = 'rest';
  private autoPaused = false;
  private started = false;
  private inView = false;
  private shownStep = -1;
  private frame = 0;
  private reduced = matchMedia('(prefers-reduced-motion: reduce)');
  private toggle: HTMLButtonElement | null = null;
  private previous: HTMLButtonElement | null = null;
  private next: HTMLButtonElement | null = null;
  private status: HTMLElement | null = null;

  connectedCallback(): void {
    if (this.dataset.ready !== undefined) return;
    try {
      this.choreography = JSON.parse(this.dataset.choreography ?? '') as Choreography;
    } catch {
      return;
    }
    if (typeof Element.prototype.animate !== 'function' || this.choreography.steps.length === 0) return;
    this.toggle = this.querySelector('[data-action="toggle"]');
    this.previous = this.querySelector('[data-action="previous"]');
    this.next = this.querySelector('[data-action="next"]');
    this.status = this.querySelector('[data-hero-status]');
    // The transcript carries the figure for assistive technology while the drawing changes.
    for (const svg of this.querySelectorAll('svg.fig')) svg.setAttribute('aria-hidden', 'true');
    this.toggle?.addEventListener('click', () => this.onToggle());
    this.previous?.addEventListener('click', () => this.step(-1));
    this.next?.addEventListener('click', () => this.step(1));
    this.querySelector('[data-action="restart"]')?.addEventListener('click', () => this.restart());
    // The compositions switch on a container query (the page's width in rem, so enlarged text
    // counts too): rebuild when the composition shown changes.
    let shown = this.visibleSvg();
    new ResizeObserver(() => {
      const now = this.visibleSvg();
      if (now !== shown) {
        shown = now;
        this.relayout();
      }
    }).observe(this);
    // Reduced motion switched on while the figure plays: stop at the rest frame at once.
    this.reduced.addEventListener('change', () => {
      if (!this.reduced.matches) return;
      this.autoPaused = false;
      for (const animation of this.fading) animation.cancel();
      this.showRest();
      this.querySelector<HTMLDetailsElement>('[data-transcript]')?.setAttribute('open', '');
    });
    document.addEventListener('visibilitychange', () => this.onVisibility());
    if (this.reduced.matches) this.querySelector<HTMLDetailsElement>('[data-transcript]')?.setAttribute('open', '');
    this.dataset.ready = '';
    this.showRest();
    // The drawing itself decides (not the caption below it), less the sticky header's height (the
    // page's scroll-padding-top, plan 5.6).
    const header = Number.parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) || 0;
    new IntersectionObserver((entries) => this.onIntersect(entries[0]!), {
      threshold: Array.from({ length: 21 }, (_, index) => index / 20), rootMargin: `-${Math.round(header)}px 0px 0px 0px`,
    }).observe(this.querySelector('.instrument__stage') ?? this);
  }

  // ==================== AUTOPLAY ====================

  private onIntersect(entry: IntersectionObserverEntry): void {
    // Wide screens play once a third of the figure shows; narrow ones once it is (almost) fully
    // in view, or as much of it as the viewport can hold (plan 8.4).
    const viewport = entry.rootBounds?.height ?? innerHeight;
    const needed = this.visibleSvg()?.classList.contains('fig--wide') ? 0.35 : Math.min(0.9, (0.9 * viewport) / Math.max(1, entry.boundingClientRect.height));
    this.inView = entry.intersectionRatio >= needed;
    if (entry.intersectionRatio < 0.15 && this.state === 'playing') {
      this.pause();
      this.autoPaused = true;
      return;
    }
    if (!this.inView) return;
    if (this.autoPaused && document.visibilityState === 'visible') {
      this.autoPaused = false;
      this.play();
      return;
    }
    if (!this.started && motionWelcome()) {
      this.started = true;
      void smoothFrames().then((smooth) => {
        // Motion may have stopped being welcome during the probe (re-review N4).
        if (smooth && motionWelcome() && this.state === 'rest' && this.shownStep === this.lastStep()) void this.rewindAndPlay();
      });
    }
  }

  private onVisibility(): void {
    if (document.visibilityState === 'hidden' && this.state === 'playing') {
      this.pause();
      this.autoPaused = true;
    } else if (document.visibilityState === 'visible' && this.autoPaused && this.inView) {
      this.autoPaused = false;
      this.play();
    }
  }

  /** From the rest frame, fade the drawing back to its first frame, then play. */
  private async rewindAndPlay(): Promise<void> {
    const svg = this.visibleSvg();
    if (svg === null) return;
    const emerging = new Set(this.choreography.cues.filter((cue) => cue.kind === 'emerge').map((cue) => cue.key));
    const fading = this.fading = [...svg.querySelectorAll<SVGElement>('[data-k]')].map((element) =>
      element.animate([{ opacity: 1 }, { opacity: emerging.has(element.dataset.k ?? '') ? 0.22 : 0 }],
        { duration: this.reduced.matches ? 0 : REWIND_MS, easing: EASE, fill: 'forwards' }));
    await Promise.allSettled(fading.map((animation) => animation.finished));
    for (const animation of fading) animation.cancel();
    this.fading = [];
    // Reduced motion turned on, or the visitor pressed a control, during the rewind (re-review N4).
    if (!motionWelcome() || this.state !== 'rest') {
      if (this.state === 'rest') this.showRest();
      return;
    }
    this.build(0);
    this.play();
  }

  // ==================== CONTROLS ====================

  private onToggle(): void {
    this.autoPaused = false;
    if (this.state === 'playing') this.pause();
    else if (this.state === 'paused') this.play();
    else this.restart();
  }

  private restart(): void {
    this.autoPaused = false;
    this.build(0);
    this.play();
  }

  /** Shows the end frame of the previous or next step, paused, and says what it shows. */
  private step(direction: -1 | 1): void {
    this.autoPaused = false;
    const time = this.time();
    const current = this.stepAt(time);
    const complete = time >= this.frameOf(current);
    // Next completes the step in progress, or shows the following one; previous shows the step
    // before the one in progress or shown.
    const target = direction > 0 ? (complete ? current + 1 : current) : current - 1;
    if (target < 0 || target > this.lastStep() || (complete && target === current)) return;
    this.seek(this.frameOf(target));
    this.setState('paused');
    if (target === this.lastStep()) this.showRest();
    this.showStep(target);
    if (this.status !== null) {
      const line = this.querySelector(`[data-transcript-step="${target + 1}"]`)?.textContent ?? '';
      this.status.textContent = line.replace(/\s+/g, ' ').trim();
    }
  }

  // ==================== PLAYBACK ====================

  private play(): void {
    if (this.clock === null) this.build(0);
    if (this.time() >= this.choreography.total) this.build(0);
    for (const animation of this.animations) animation.play();
    this.clock?.play();
    this.setState('playing');
    this.tick();
  }

  private pause(): void {
    // Hold every animation at one instant now (a pause is otherwise pending until the next frame).
    const time = this.time();
    for (const animation of [...this.animations, ...(this.clock === null ? [] : [this.clock])]) {
      animation.pause();
      animation.currentTime = time;
    }
    this.setState('paused');
  }

  private seek(time: number): void {
    if (this.clock === null) this.build(time);
    for (const animation of [...this.animations, this.clock!]) {
      animation.pause();
      animation.currentTime = time;
    }
  }

  private time(): number {
    const current = this.clock?.currentTime;
    if (this.clock === null || current === null || current === undefined) return this.choreography.total;
    return Number(current);
  }

  private tick(): void {
    cancelAnimationFrame(this.frame);
    const update = () => {
      if (this.state !== 'playing') return;
      this.showStep(this.stepAt(this.time()));
      this.frame = requestAnimationFrame(update);
    };
    this.frame = requestAnimationFrame(update);
  }

  /** The rest frame: no animation at all, so the figure is its static markup. */
  private showRest(): void {
    this.teardown();
    this.setState('rest');
    this.showStep(this.lastStep());
  }

  private relayout(): void {
    if (this.clock === null) return;
    const time = this.time();
    const playing = this.state === 'playing';
    this.build(time);
    if (playing) this.play();
    else this.seek(time);
  }

  // ==================== ANIMATIONS ====================

  private visibleSvg(): SVGSVGElement | null {
    return [...this.querySelectorAll<SVGSVGElement>('svg.fig')].find((svg) => svg.getBoundingClientRect().width > 0) ?? null;
  }

  private teardown(): void {
    for (const animation of this.animations) animation.cancel();
    this.clock?.cancel();
    for (const particle of this.particles) particle.remove();
    this.animations = [];
    this.particles = [];
    this.clock = null;
  }

  /** Creates every animation of the visible composition, paused at `time`. */
  private build(time: number): void {
    this.teardown();
    const svg = this.visibleSvg();
    const { cues, total } = this.choreography;
    const instant = this.reduced.matches;
    this.clock = new Animation(new KeyframeEffect(null, [], { duration: total, fill: 'both' }));
    this.clock.onfinish = () => {
      if (this.state === 'playing') this.showRest();
    };
    if (svg !== null) {
      for (const cue of cues) {
        const timing: KeyframeEffectOptions = { delay: cue.at, duration: instant ? 1 : cue.duration, easing: EASE, fill: 'both' };
        if (cue.kind === 'travel') {
          if (!instant) this.travel(svg, cue, timing);
          continue;
        }
        if (cue.kind === 'pulse' && instant) continue;
        for (const element of svg.querySelectorAll(`[data-k="${cue.key}"]`)) {
          this.animations.push(element.animate(this.keyframes(cue.kind), timing));
        }
      }
    }
    this.seek(time);
  }

  private keyframes(kind: Cue['kind']): Keyframe[] {
    // A drawn route: its stroke grows along the path (pathLength 1); hidden until it starts, so a
    // round line cap leaves no dot behind.
    if (kind === 'draw') {
      return [{ strokeDasharray: '1', strokeDashoffset: '1', opacity: 0 }, { strokeDasharray: '1', strokeDashoffset: '0.95', opacity: 1, offset: 0.05 },
        { strokeDasharray: '1', strokeDashoffset: '0', opacity: 1 }];
    }
    if (kind === 'pulse') return [{ opacity: 0, transform: 'scale(0.7)' }, { opacity: 0.85, transform: 'scale(1)', offset: 0.25 }, { opacity: 0, transform: 'scale(1.7)' }];
    // A route of the frame stays faintly visible before its step, so the layout reads at once.
    if (kind === 'emerge') return [{ opacity: 0.22 }, { opacity: 1 }];
    return [{ opacity: 0 }, { opacity: 1 }];
  }

  /** A particle along a track: transform keyframes sampled from the path, faded in and out. */
  private travel(svg: SVGSVGElement, cue: Cue, timing: KeyframeEffectOptions): void {
    const track = svg.querySelector<SVGPathElement>(`[data-path="${cue.key}"]`);
    if (track === null || track.parentNode === null) return;
    const length = track.getTotalLength();
    if (!(length > 0)) return;
    const particle = document.createElementNS(SVG_NS, 'circle');
    particle.setAttribute('r', '4');
    particle.setAttribute('class', cue.key.includes('replay') || cue.key === 'c-hop-2' ? 'particle particle--accent' : 'particle');
    track.parentNode.append(particle);
    this.particles.push(particle);
    const samples = Math.max(2, Math.min(12, Math.ceil(length / 24)));
    const frames: Keyframe[] = [];
    for (let index = 0; index <= samples; index += 1) {
      const point = track.getPointAtLength((length * index) / samples);
      const offset = index / samples;
      frames.push({ offset, transform: `translate(${point.x.toFixed(1)}px, ${point.y.toFixed(1)}px)`, opacity: index === 0 || index === samples ? 0 : 1 });
    }
    this.animations.push(particle.animate(frames, { ...timing, easing: 'linear' }));
  }

  // ==================== STATE ====================

  private lastStep(): number {
    return this.choreography.steps.length - 1;
  }

  private stepAt(time: number): number {
    const index = this.choreography.steps.findIndex((step) => time < step.end);
    return index < 0 ? this.lastStep() : index;
  }

  /** The time whose frame shows a step complete. */
  private frameOf(step: number): number {
    return step >= this.lastStep() ? this.choreography.total : this.choreography.steps[step]!.end - 1;
  }

  private setState(state: State): void {
    this.state = state;
    // At rest the toggle is a plain "Play" button; playing or paused it is the "Pause" toggle.
    if (state === 'rest') this.toggle?.removeAttribute('aria-pressed');
    else this.toggle?.setAttribute('aria-pressed', String(state === 'paused'));
    this.dataset.state = state;
  }

  private showStep(step: number): void {
    if (step !== this.shownStep) {
      this.shownStep = step;
      for (const item of this.querySelectorAll('[data-transcript-step]')) {
        if (item.getAttribute('data-transcript-step') === String(step + 1)) item.setAttribute('aria-current', 'step');
        else item.removeAttribute('aria-current');
      }
      for (const chip of this.querySelectorAll<HTMLElement>('[data-chip]')) {
        const number = Number(chip.dataset.chip) - 1;
        chip.dataset.state = number < step ? 'done' : number === step ? 'current' : 'later';
      }
    }
    const atStart = step <= 0;
    const atEnd = step >= this.lastStep() && this.time() >= this.choreography.total - 1;
    this.previous?.setAttribute('aria-disabled', String(atStart));
    this.next?.setAttribute('aria-disabled', String(atEnd));
  }
}

customElements.define('hero-lifecycle', HeroLifecycle);
