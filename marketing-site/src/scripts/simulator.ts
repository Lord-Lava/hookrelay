// <delivery-simulator>: the delivery playground's instrument (MW.3 workstream C, authorisation
// section 11). It runs the twelve scenarios of src/sim/playground.ts through the one engine, in this
// page only: no request, no storage, no clock (time is the run's simulated time).
// - A run is simulated whole, then read step by step; it opens at its final step (the complete
//   story, as Figure 1's rest frame). Previous and Next step through it; Play walks it at a fixed
//   pace (never by itself); actions (send an event, request a replay, other answers, another
//   jitter draw) simulate the run again from the start, deterministically.
// - Motion: marks settle in over the shared duration tokens. Playback follows the page's motion
//   controller (src/scripts/motion.ts): reduced motion stops it (Play then steps without tweening),
//   the page-level pause stops it unless the visitor presses Play for the simulator, its own Pause
//   wins, and a hidden tab or scrolling away pauses and resumes it.
// - Text: every sentence is registered (data-text, from src/content/simulator.ts); the script fills
//   in values of the run. Announcements only follow a step or an action the visitor chose.
import type { TextOf } from '../content/copy.ts';
import type { simulator } from '../content/simulator.ts';
import type { EventOf, SimEvent } from '../sim/engine.ts';
import { checkEventInput, checkReplayInput, type InputVerdict, type ReplayInputProblem } from '../sim/event-input.ts';
import { illustrative } from '../sim/illustrative.ts';
import { duration, fill, narrate } from '../sim/narrate.ts';
import { actionTime, answerPatternIds, presets, run, sendsOf, stateAt, steps, type Action, type AnswerPattern, type State, type Step } from '../sim/playground.ts';
import { policy } from '../sim/policy.ts';
import { motion, type MotionState } from './motion.ts';

type Text = TextOf<typeof simulator>;
type PausedBy = 'none' | 'user' | 'page' | 'auto';

const SVG_NS = 'http://www.w3.org/2000/svg';
/** The pace of Play: one step per this many milliseconds (not a product time). */
const STEP_MS = 1100;
const LANE = 46;
/** The drawn width of a gap of `seconds` between two moments of the run (a logarithmic scale; 0 for none). */
function gap(seconds: number): number {
  return seconds <= 0 ? 0 : 0.6 + Math.log1p(seconds / 0.05);
}
const DAY_SECONDS = 86_400;
const TOP = 30;

function h<K extends keyof HTMLElementTagNameMap>(tag: K, attributes: Record<string, string> = {}, ...children: (Node | string)[]): HTMLElementTagNameMap[K] {
  const element = document.createElement(tag);
  for (const [name, value] of Object.entries(attributes)) element.setAttribute(name, value);
  element.append(...children);
  return element;
}

function svg(tag: string, attributes: Record<string, string | number> = {}, ...children: (Node | string)[]): SVGElement {
  const element = document.createElementNS(SVG_NS, tag);
  for (const [name, value] of Object.entries(attributes)) element.setAttribute(name, String(value));
  element.append(...children);
  return element;
}

type GlyphKind = 'delivered' | 'retry' | 'dead' | 'pending';

/** The shapes of a status glyph (figures.css), centred on (0, 0): shape carries the state, colour is redundant. */
function glyphShapes(kind: GlyphKind): SVGElement[] {
  const knock = (d: string) => svg('path', { d, class: 'glyph__knock' });
  if (kind === 'delivered') return [svg('circle', { r: 8, class: 'glyph__fill' }), knock('M -3.6 0.1 L -1.1 2.7 L 3.8 -2.5')];
  if (kind === 'dead') return [svg('rect', { x: -7.5, y: -7.5, width: 15, height: 15, rx: 1.5, class: 'glyph__fill' }), knock('M -3.2 -3.2 L 3.2 3.2 M 3.2 -3.2 L -3.2 3.2')];
  if (kind === 'retry') return [svg('circle', { r: 7, class: 'glyph__ring' }), svg('path', { d: 'M0 -3.8 V0 H2.9', class: 'glyph__hands' })];
  return [svg('circle', { r: 7, class: 'glyph__ring' })];
}

function glyph(kind: GlyphKind): SVGElement {
  return svg('svg', { class: `status-glyph status-glyph--${kind === 'pending' ? 'retry' : kind}`, viewBox: '-9 -9 18 18', 'aria-hidden': 'true' }, ...glyphShapes(kind));
}

class DeliverySimulator extends HTMLElement {
  private text!: Text;
  private preset = 0;
  private answers: Record<string, AnswerPattern> = {};
  private actions: Action[] = [];
  private seedShift = 0;
  private events: SimEvent[] = [];
  private stepList: Step[] = [];
  private current = 0;
  private stepOfEvent: number[] = [];
  private playing = false;
  private pausedBy: PausedBy = 'none';
  private override = false;
  private inView = true;
  private timer = 0;
  private wide = true;
  private frame = 0;
  private finalDeliveries: State['deliveries'] = [];
  private times: number[] = [];
  private positions: number[] = [];
  private wiring: AbortController | null = null;
  private cleanups: (() => void)[] = [];

  connectedCallback(): void {
    if (this.dataset.ready !== undefined) return;
    try {
      this.text = JSON.parse(this.dataset.text ?? '') as Text;
    } catch {
      return;
    }
    this.wiring = new AbortController();
    const { signal } = this.wiring;
    const on = (selector: string, type: string, handler: (event: Event) => void) => this.querySelector(selector)?.addEventListener(type, handler, { signal });
    on('[data-sim-scenario]', 'change', (event) => this.choose(Number((event.target as HTMLSelectElement).value)));
    on('[data-sim-reset]', 'click', () => this.choose(this.preset));
    on('[data-sim-redraw]', 'click', () => {
      this.seedShift += 1;
      if (this.rerun(true) === null) return;
      this.seedShift -= 1;
      this.rerun(true);
    });
    // Enter in a one-line field sends its form, as in a text input.
    on('.sim__forms', 'keydown', (event) => {
      const target = event.target as HTMLElement;
      const key = event as KeyboardEvent;
      // Not while an input method is composing: there, Enter confirms the composed text.
      if (key.key === 'Enter' && !key.shiftKey && !key.isComposing && target.matches('textarea[rows="1"]')) {
        event.preventDefault();
        target.closest('form')?.requestSubmit();
      }
    });
    on('[data-action="previous"]', 'click', () => this.stepBy(-1));
    on('[data-action="next"]', 'click', () => this.stepBy(1));
    on('[data-action="toggle"]', 'click', () => this.onToggle());
    on('[data-sim-send]', 'submit', (event) => this.onSend(event));
    on('[data-sim-replay]', 'submit', (event) => this.onReplay(event));
    // Typed text never outlives the page (no storage; cleared when the page is left).
    addEventListener('pagehide', () => {
      for (const field of this.querySelectorAll<HTMLInputElement | HTMLTextAreaElement>('input, textarea')) field.value = '';
    }, { signal });
    // Back from the page cache: the cleared fields get the scenario's event again.
    addEventListener('pageshow', (event) => {
      if (event.persisted) this.choose(this.preset);
    }, { signal });
    const limit = this.querySelector('[data-sim-limit]');
    if (limit !== null) limit.textContent = fill(this.text.send.limit, { kib: illustrative.playgroundMaxDataBytes / 1024 });

    const stage = this.querySelector<HTMLElement>('[data-sim-timeline]')!;
    // Redrawn in the next frame, never inside the observer's own delivery (no resize loop).
    const resize = new ResizeObserver(() => {
      cancelAnimationFrame(this.frame);
      this.frame = requestAnimationFrame(() => {
        const wide = stage.getBoundingClientRect().width >= 600;
        if (wide === this.wide) return;
        this.wide = wide;
        this.drawTimeline();
        this.show(false);
      });
    });
    resize.observe(stage);
    const visibility = new IntersectionObserver((entries) => this.onIntersect(entries[0]!.isIntersecting));
    visibility.observe(stage);
    this.cleanups.push(() => resize.disconnect(), () => visibility.disconnect(), motion().subscribe((state, previous) => this.onMotion(state, previous)));

    this.wide = stage.getBoundingClientRect().width >= 600;
    this.querySelector('[data-sim-instrument]')?.removeAttribute('hidden');
    this.dataset.ready = '';
    this.choose(0);
  }

  disconnectedCallback(): void {
    this.wiring?.abort();
    this.wiring = null;
    for (const cleanup of this.cleanups.splice(0)) cleanup();
    cancelAnimationFrame(this.frame);
    this.stop('none');
    delete this.dataset.ready;
  }

  // ==================== RUNS ====================

  private choose(index: number): void {
    this.stop('none');
    this.preset = index;
    this.answers = {};
    this.actions = [];
    this.seedShift = 0;
    const preset = presets[index]!;
    const sent = preset.sends[0]!.event;
    const send = this.querySelector<HTMLFormElement>('[data-sim-send]')!;
    (send.elements.namedItem('eventType') as HTMLTextAreaElement).value = sent.eventType;
    (send.elements.namedItem('key') as HTMLTextAreaElement).value = sent.idempotencyKey;
    (send.elements.namedItem('data') as HTMLTextAreaElement).value = sent.data;
    const replay = this.querySelector<HTMLFormElement>('[data-sim-replay]')!;
    (replay.elements.namedItem('key') as HTMLTextAreaElement).value = 'replay-1';
    (replay.elements.namedItem('reason') as HTMLTextAreaElement).value = 'receiver fixed';
    for (const verdict of this.querySelectorAll<HTMLElement>('.sim__verdict')) {
      verdict.textContent = '';
      delete verdict.dataset.state;
    }
    const select = this.querySelector<HTMLSelectElement>('[data-sim-scenario]');
    if (select !== null) select.value = String(index);
    // A new scenario preselects its dead-lettered delivery, not the previous scenario's choice.
    this.querySelector<HTMLSelectElement>('[data-sim-replay-delivery]')?.replaceChildren();
    this.drawAnswers();
    this.rerun(true);
  }

  /**
   * Simulates the run again from the start; `toEnd` shows its last step, else the step `focusAt`
   * finds, else the current one. Returns the engine's refusal of the run, if it refuses it.
   */
  private rerun(toEnd: boolean, focusAt?: (step: Step) => boolean): Error | null {
    const preset = presets[this.preset]!;
    let events: SimEvent[];
    try {
      events = run({ preset: { ...preset, seed: preset.seed + this.seedShift }, answers: this.answers, actions: this.actions });
    } catch (error) {
      return error instanceof Error ? error : new Error(String(error));
    }
    this.events = events;
    this.stepList = steps(events);
    this.stepOfEvent = [];
    this.stepList.forEach((step, index) => {
      for (let event = step.from; event <= step.to; event += 1) this.stepOfEvent[event] = index;
    });
    this.finalDeliveries = stateAt(events, events.length - 1).deliveries;
    // The narration keeps room for the run's longest step, so stepping does not move the page.
    const longest = Math.max(1, ...this.stepList.map((step) => narrate(events, step, sendsOf({ preset, actions: this.actions }), this.text).length));
    this.querySelector<HTMLElement>('[data-sim-narration]')?.style.setProperty('--sim-lines', String(longest));
    const found = focusAt === undefined ? -1 : this.stepList.findIndex(focusAt);
    this.current = found >= 0 ? found : toEnd ? this.stepList.length - 1 : Math.min(this.current, this.stepList.length - 1);
    this.drawTimeline();
    this.drawReplayChoices();
    this.show(false);
    return null;
  }

  private drawAnswers(): void {
    const list = this.querySelector('[data-sim-answers]')!;
    list.replaceChildren(...presets[this.preset]!.endpoints.map((endpoint) => {
      const select = h('select', { class: 'sim__select', 'data-endpoint': endpoint.id },
        ...answerPatternIds.map((id) => h('option', { value: id }, this.text.patterns[id])));
      select.value = endpoint.answers;
      select.addEventListener('change', () => {
        const before = this.answers[endpoint.id];
        this.answers[endpoint.id] = select.value as AnswerPattern;
        this.stop('none');
        if (this.rerun(true) === null) return;
        // The engine refused the run (no scenario is known to): back to the answers shown before.
        if (before === undefined) delete this.answers[endpoint.id];
        else this.answers[endpoint.id] = before;
        select.value = before ?? endpoint.answers;
        this.rerun(true);
      });
      return h('label', { class: 'sim__answer' }, h('span', {}, fill(this.text.endpoint, { id: endpoint.id })), select);
    }));
  }

  private drawReplayChoices(): void {
    const select = this.querySelector<HTMLSelectElement>('[data-sim-replay-delivery]')!;
    const previous = select.value;
    const deliveries = stateAt(this.events, this.events.length - 1).deliveries;
    select.replaceChildren(...deliveries.map((delivery) => h('option', { value: `${delivery.endpoint}:${delivery.submission}` },
      fill(this.text.replay.option, { endpoint: delivery.endpoint, n: delivery.submission + 1 }))));
    if (deliveries.some((delivery) => `${delivery.endpoint}:${delivery.submission}` === previous)) select.value = previous;
    else {
      const dead = deliveries.find((delivery) => delivery.status === 'DEAD_LETTERED');
      if (dead !== undefined) select.value = `${dead.endpoint}:${dead.submission}`;
    }
  }

  // ==================== ACTIONS ====================

  private onSend(event: Event): void {
    event.preventDefault();
    const form = event.target as HTMLFormElement;
    const value = (name: string) => (form.elements.namedItem(name) as HTMLTextAreaElement).value;
    const input = { eventType: value('eventType'), idempotencyKey: value('key'), data: value('data') };
    const out = this.querySelector<HTMLElement>('[data-sim-send-verdict]')!;
    let verdict: InputVerdict;
    try {
      verdict = checkEventInput(input);
    } catch {
      // Nothing the editor takes should reach here; if it does, say so instead of failing.
      this.verdict(out, this.text.verdicts.notSimulated, true);
      return;
    }
    if (verdict.verdict !== 'simulated') {
      this.verdict(out, this.refusal(verdict), true);
      return;
    }
    const at = actionTime(this.stepList, this.current);
    this.actions.push({ kind: 'send', at, event: input });
    const submission = sendsOf({ preset: presets[this.preset]!, actions: this.actions }).length - 1;
    this.stop('none');
    const refused = this.rerun(false, (step) => step.kind === 'sent' && (this.events[step.from] as EventOf<'submitted'>).submission === submission);
    if (refused !== null) {
      this.actions.pop();
      // The one refusal a valid event can meet: a repeat after the idempotency window, which the
      // contract states as "at least", so the engine does not decide it.
      this.verdict(out, /idempotency window/.test(refused.message)
        ? fill(this.text.verdicts.idempotencyWindow, { days: Math.round(policy.ingest.idempotencyWindowSeconds / DAY_SECONDS) }) : this.text.verdicts.notSimulated, true);
      return;
    }
    this.verdict(out, `${this.text.verdicts.simulated} ${fill(this.text.verdicts.sent, { t: duration(at, this.text.units) })}`, false);
    this.announce();
  }

  private onReplay(event: Event): void {
    event.preventDefault();
    const form = event.target as HTMLFormElement;
    const value = (name: string) => (form.elements.namedItem(name) as HTMLTextAreaElement | HTMLSelectElement).value;
    const input = { idempotencyKey: value('key'), reason: value('reason') };
    const out = this.querySelector<HTMLElement>('[data-sim-replay-verdict]')!;
    const problem = checkReplayInput(input);
    if (problem !== null) {
      this.verdict(out, this.replayRefusal(problem), true);
      return;
    }
    const [endpoint, submission] = value('delivery').split(':');
    if (endpoint === undefined || submission === undefined) return;
    const at = actionTime(this.stepList, this.current);
    this.actions.push({ kind: 'replay', at, endpoint, submission: Number(submission), ...input });
    this.stop('none');
    const refused = this.rerun(false, (step) => {
      const requested = this.events[step.from];
      return step.kind === 'replay' && requested?.t === at && requested.kind === 'replay-requested' && requested.endpoint === endpoint;
    });
    if (refused !== null) {
      this.actions.pop();
      this.verdict(out, this.text.verdicts.notSimulated, true);
      return;
    }
    this.verdict(out, fill(this.text.verdicts.requested, { t: duration(at, this.text.units) }), false);
    this.announce();
  }

  private verdict(out: HTMLElement, message: string, refused: boolean): void {
    out.textContent = message;
    if (refused) out.dataset.state = 'refused';
    else delete out.dataset.state;
  }

  private refusal(verdict: Exclude<InputVerdict, { verdict: 'simulated' }>): string {
    const v = this.text.verdicts;
    const key = policy.ingest.idempotencyKey;
    switch (verdict.reason) {
      case 'event-type': return `${v.eventType} ${v.eventTypeRule}`;
      case 'idempotency-key': return fill(v.idempotencyKey, { min: key.minLength, max: key.maxLength });
      case 'not-json': return v.notJson;
      case 'data-not-object': return v.dataNotObject;
      case 'nul': return v.nul;
      case 'number-digits': return fill(v.numberDigits, { digits: policy.ingest.maxNumberDigits });
      case 'surrogate-name': return v.surrogateName;
      case 'surrogate-value': return v.surrogateValue;
      case 'nesting': return fill(v.nesting, { depth: illustrative.playgroundMaxNesting });
      case 'exponent': return v.exponent;
      case 'negative-zero': return v.negativeZero;
      case 'duplicate-name': return v.duplicateName;
      case 'over-playground-limit': return fill(v.overLimit, { kib: illustrative.playgroundMaxDataBytes / 1024 });
    }
  }

  private replayRefusal(problem: ReplayInputProblem): string {
    const v = this.text.verdicts;
    const key = policy.replay.idempotencyKey;
    switch (problem) {
      case 'replay-key': return fill(v.replayKey, { min: key.minLength, max: key.maxLength });
      case 'reason-length': return fill(v.reason, { max: policy.replay.reasonMaxLength });
      case 'reason-blank': return v.reasonBlank;
      case 'reason-surrogate': return v.reasonSurrogate;
      case 'reason-control': return v.reasonControl;
      case 'reason-spaces': return v.reasonSpaces;
    }
  }

  // ==================== STEPS AND PLAYBACK ====================

  private stepBy(direction: -1 | 1): void {
    const target = this.current + direction;
    if (target < 0 || target >= this.stepList.length) return;
    this.stop('user');
    this.current = target;
    this.show(true);
  }

  private onToggle(): void {
    if (this.playing) {
      this.stop('user');
      return;
    }
    // An explicit Play is honoured even under the page-level pause (for the simulator only).
    this.override = motion().state.paused;
    if (this.current >= this.stepList.length - 1) {
      this.current = 0;
      this.show(false);
    }
    this.start();
  }

  private start(): void {
    this.playing = true;
    this.pausedBy = 'none';
    this.renderToggle();
    clearTimeout(this.timer);
    this.timer = window.setTimeout(() => this.advance(), STEP_MS);
  }

  private advance(): void {
    if (!this.playing) return;
    if (this.current >= this.stepList.length - 1) {
      this.stop('none');
      this.override = false;
      return;
    }
    this.current += 1;
    this.show(false);
    this.timer = window.setTimeout(() => this.advance(), STEP_MS);
  }

  private stop(by: PausedBy): void {
    clearTimeout(this.timer);
    this.playing = false;
    this.pausedBy = by;
    this.renderToggle();
  }

  /** Whether a paused playback may resume now. Reduced motion does not stop the visitor's own Play (it steps without tweening). */
  private mayRun(): boolean {
    return !motion().state.hidden && this.inView && (!motion().state.paused || this.override);
  }

  private onMotion(state: MotionState, previous: MotionState): void {
    if (state.reduced && !previous.reduced && this.playing) this.stop('none');
    if (state.paused && !previous.paused) {
      this.override = false;
      if (this.playing || this.pausedBy === 'auto') {
        this.stop('page');
      }
    } else if (!state.paused && previous.paused && (this.pausedBy === 'page' || this.pausedBy === 'auto')) {
      if (this.mayRun()) this.start();
      else this.pausedBy = 'auto';
    }
    if (state.hidden && !previous.hidden && this.playing) this.stop('auto');
    else if (!state.hidden && previous.hidden && this.pausedBy === 'auto' && this.mayRun()) this.start();
  }

  private onIntersect(visible: boolean): void {
    this.inView = visible;
    this.toggleAttribute('data-in-view', visible);
    if (!visible && this.playing) this.stop('auto');
    else if (visible && this.pausedBy === 'auto' && this.mayRun()) this.start();
  }

  private renderToggle(): void {
    const toggle = this.querySelector<HTMLElement>('[data-action="toggle"]');
    // Its name says what it does: Play, or Pause while playing.
    toggle?.toggleAttribute('data-playing', this.playing);
    this.dataset.state = this.playing ? 'playing' : this.pausedBy === 'none' ? 'rest' : 'paused';
  }

  private announce(): void {
    const status = this.querySelector('[data-sim-status]');
    if (status !== null) status.textContent = this.narration().join(' ');
  }

  private narration(): string[] {
    const step = this.stepList[this.current];
    return step === undefined ? [] : narrate(this.events, step, sendsOf({ preset: presets[this.preset]!, actions: this.actions }), this.text);
  }

  // ==================== VIEW ====================

  /** Shows the current step; `announce` when the visitor chose it. */
  private show(announce: boolean): void {
    const step = this.stepList[this.current];
    if (step === undefined) return;
    const state = stateAt(this.events, step.to);
    const p = this.text.player;
    this.querySelector('[data-sim-step]')!.textContent = fill(p.stepOf, { n: this.current + 1, total: this.stepList.length });
    this.querySelector('[data-sim-time]')!.textContent = fill(p.time, { t: duration(step.t, this.text.units) });
    this.querySelector('[data-action="previous"]')?.setAttribute('aria-disabled', String(this.current === 0));
    this.querySelector('[data-action="next"]')?.setAttribute('aria-disabled', String(this.current >= this.stepList.length - 1));
    this.querySelector('[data-sim-narration]')!.replaceChildren(...this.narration().map((line) => h('li', {}, line)));
    this.renderDeliveries(state);
    this.renderHistory(state);
    for (const mark of this.querySelectorAll<SVGElement>('.sim__timeline .mark')) {
      const index = Number(mark.dataset.step);
      mark.classList.toggle('is-later', index > this.current);
      mark.classList.toggle('is-current', index === this.current);
    }
    const cursor = this.querySelector<SVGElement>('.sim__timeline .cursor');
    cursor?.setAttribute('transform', `translate(${this.x(step.t).toFixed(1)} 0)`);
    this.dataset.step = String(this.current);
    if (announce) this.announce();
  }

  private renderDeliveries(state: State): void {
    const d = this.text.deliveries;
    const body = this.querySelector('[data-sim-deliveries]')!;
    // One row for each delivery of the whole run, so the table keeps its height from step to step.
    const later = this.finalDeliveries.filter((final) => !state.deliveries.some((delivery) => delivery.id === final.id));
    const pending = later.map((delivery) => h('tr', { 'data-endpoint': delivery.endpoint, 'data-later': '' },
      h('td', {}, fill(this.text.endpoint, { id: delivery.endpoint })), h('td', { colspan: '5' }, d.notYet)));
    body.replaceChildren(...state.deliveries.map((delivery) => {
      const cycle = delivery.cycles.at(-1)!;
      const kind = delivery.status === 'DELIVERED' ? 'delivered' : delivery.status === 'DEAD_LETTERED' ? 'dead' : delivery.status === 'RETRY_SCHEDULED' ? 'retry' : 'pending';
      const next = cycle.retry !== undefined
        ? fill(d.retryAt, { n: cycle.retry.afterAttempt + 1, t: duration(cycle.retry.nextAttemptAt, this.text.units) })
        : cycle.end?.status === 'DEAD_LETTERED' ? cycle.end.reason : '';
      return h('tr', { 'data-endpoint': delivery.endpoint },
        h('td', {}, fill(this.text.endpoint, { id: delivery.endpoint })),
        h('td', {}, h('code', {}, delivery.webhookId.slice(0, 8))),
        h('td', {}, h('span', { class: 'sim__status' }, glyph(kind), h('code', {}, delivery.status))),
        h('td', {}, String(cycle.cycle)),
        h('td', {}, String(delivery.cycles.reduce((sum, entry) => sum + entry.attempts.length, 0))),
        h('td', {}, h('code', {}, next)));
    }), ...pending);
  }

  private renderHistory(state: State): void {
    const t = this.text.history;
    const items = state.deliveries.flatMap((delivery) => delivery.cycles.flatMap((cycle) => cycle.attempts.filter((attempt) => attempt.outcome !== undefined).map((attempt) =>
      h('li', {}, `${fill(this.text.endpoint, { id: delivery.endpoint })} · ${fill(t.attempt, { n: attempt.attempt })} · ${fill(t.inCycle, { cycle: attempt.cycle, k: attempt.cycleAttempt })} · `,
        h('code', {}, [attempt.httpStatus ?? attempt.errorCode, attempt.outcome].filter((part) => part !== undefined).join(' ')),
        ` · ${duration(attempt.startedAt, this.text.units)}`))));
    this.querySelector('[data-sim-history]')!.replaceChildren(h('ol', { class: 'sim__history-list' }, ...items));
  }

  // ==================== TIMELINE ====================

  private width(): number {
    return this.wide ? 960 : 340;
  }

  private left(): number {
    return this.wide ? 104 : 30;
  }

  /**
   * Simulated time to x. The drawing places the run's moments in order and gives each gap between
   * two of them a width that grows with the logarithm of its length (and is labelled with its
   * length), so a 20 ms commit, a 10 s retry and a replay 30 days later are all readable.
   */
  private x(t: number): number {
    const times = this.times;
    if (times.length === 0) return this.left();
    let index = 0;
    while (index + 1 < times.length && times[index + 1]! <= t) index += 1;
    const base = this.positions[index]!;
    const next = times[index + 1];
    const offset = next === undefined || t <= times[index]! ? 0 : (gap(t - times[index]!) / gap(next - times[index]!)) * (this.positions[index + 1]! - base);
    return this.left() + (this.width() - this.left() - 24) * ((base + offset) / Math.max(1, this.positions.at(-1)!));
  }

  private layOutTime(): void {
    this.times = [...new Set(this.events.map((event) => event.t))].sort((left, right) => left - right);
    this.positions = [0];
    for (let index = 1; index < this.times.length; index += 1) this.positions.push(this.positions[index - 1]! + gap(this.times[index]! - this.times[index - 1]!));
  }

  private drawTimeline(): void {
    this.layOutTime();
    const stage = this.querySelector('[data-sim-timeline]')!;
    const preset = presets[this.preset]!;
    const lanes = ['app', ...preset.endpoints.map((endpoint) => endpoint.id)];
    const width = this.width();
    const lane = this.wide ? LANE : LANE + 6;
    const height = TOP + lanes.length * lane + 6;
    const laneY = (id: string) => TOP + lanes.indexOf(id) * lane + lane / 2;
    const appY = laneY('app');
    const root = svg('svg', { class: `fig sim__drawing${this.wide ? '' : ' sim__drawing--narrow'}`, viewBox: `0 0 ${width} ${height}`, 'aria-hidden': 'true' });
    // A label near the right edge is set to end at its point, so it never leaves the drawing.
    const label = (x: number, y: number, className: string, content: string) =>
      svg('text', { class: className, x: x > width - 48 ? x - 4 : x + 4, y, 'text-anchor': x > width - 48 ? 'end' : 'start' }, content);
    // The time axis: each gap of a second or more between two moments, labelled with its length
    // where the label fits beside the previous one.
    const characterWidth = this.wide ? 6.6 : 7.4;
    let labelEnd = -Infinity;
    for (let index = 1; index < this.times.length; index += 1) {
      const span = this.times[index]! - this.times[index - 1]!;
      if (span < 1) continue;
      const from = this.x(this.times[index - 1]!);
      const to = this.x(this.times[index]!);
      root.append(svg('line', { class: 'tick', x1: to, x2: to, y1: TOP - 8, y2: height - 4 }));
      const text = `+${duration(span, this.text.units)}`;
      const half = (text.length * characterWidth) / 2;
      const middle = Math.min(Math.max((from + to) / 2, this.left() + half), width - half - 4);
      if (middle - half < labelEnd + 6) continue;
      labelEnd = middle + half;
      root.append(svg('text', { class: 'tick-label', x: middle, y: TOP - 12, 'text-anchor': 'middle' }, text));
    }
    for (const id of lanes) {
      const y = laneY(id);
      root.append(svg('line', { class: 'lane-rule', x1: this.left() - 8, x2: width - 8, y1: y, y2: y }),
        svg('text', { class: 'lane-label', x: 0, y: y + 4 }, id === 'app' ? (this.wide ? this.text.timeline.app : '') : this.wide ? fill(this.text.endpoint, { id }) : id));
    }
    const marks = svg('g');
    const mark = (event: number, ...children: SVGElement[]) => marks.append(svg('g', { class: 'mark', 'data-step': this.stepOfEvent[event] ?? 0 }, ...children));
    const at = (x: number, y: number, kind: GlyphKind, scale = 0.8) => svg('g', { transform: `translate(${x.toFixed(1)} ${y}) scale(${scale})`, class: `glyph glyph--${kind}` }, ...glyphShapes(kind));
    let requestX = -Infinity;
    this.events.forEach((event, index) => {
      const x = this.x(event.t);
      switch (event.kind) {
        case 'submitted':
          requestX = x;
          mark(index, svg('circle', { class: 'request mark-shape', cx: x, cy: appY, r: 6 }));
          break;
        case 'accepted':
        case 'conflict': {
          // The answer sits just after its request, which the scale may draw at the same point.
          const answerX = Math.max(x, requestX + 15);
          mark(index, svg('rect', { class: `${event.kind === 'conflict' ? 'answer--refused' : 'answer--ok'} mark-shape`, x: answerX - 4.5, y: appY - 4.5, width: 9, height: 9, rx: 1.5 }),
            svg('text', { class: 'mark-label', x: answerX, y: appY - 12 }, String(event.status)));
          break;
        }
        case 'fanned-out': {
          // Fan-out: one route from the event down to every endpoint's lane, later than the 202.
          const bottom = laneY(lanes.at(-1)!);
          mark(index, svg('path', { class: 'route route--quiet', d: `M${x.toFixed(1)} ${appY + 8} V${bottom}` }),
            ...lanes.slice(1).map((id) => svg('circle', { class: 'route-node', cx: x, cy: laneY(id), r: 2.5 })));
          break;
        }
        case 'attempt-finished': {
          const y = laneY(event.endpoint);
          const shape = event.outcome === 'SUCCEEDED' ? svg('circle', { class: 'attempt--ok mark-shape', cx: x, cy: y, r: 6.5 })
            : event.outcome === 'RETRYABLE_FAILURE' ? svg('circle', { class: 'attempt--retry mark-shape', cx: x, cy: y, r: 5.5 })
              : svg('rect', { class: 'attempt--failed mark-shape', x: x - 5.5, y: y - 5.5, width: 11, height: 11, rx: 1.5 });
          mark(index, shape, svg('text', { class: 'mark-label', x, y: y - 11 }, String(event.attempt)));
          break;
        }
        case 'retry-scheduled': {
          const y = laneY(event.endpoint);
          mark(index, svg('line', { class: 'wait', x1: x + 7, x2: Math.max(x + 7, this.x(event.nextAttemptAt) - 7), y1: y, y2: y }));
          break;
        }
        case 'dead-lettered':
          mark(index, at(x + 17, laneY(event.endpoint), 'dead'));
          break;
        case 'delivered':
          mark(index, at(x + 17, laneY(event.endpoint), 'delivered'));
          break;
        case 'replay-requested': {
          const y = laneY(event.endpoint) + 15;
          // Filled when the replay was admitted (202 or 200), hollow when it was refused.
          const answer = this.events.slice(index + 1).find((next) => next.kind === 'replay-answered') as EventOf<'replay-answered'> | undefined;
          const refused = answer !== undefined && answer.status !== 202 && answer.status !== 200;
          mark(index, svg('rect', { class: `replay-mark${refused ? ' replay-mark--refused' : ''} mark-shape`, x: x - 4.5, y: y - 4.5, width: 9, height: 9, rx: 1.5, transform: `rotate(45 ${x.toFixed(1)} ${y})` }));
          break;
        }
        case 'replay-answered': {
          if (event.status !== 202) break;
          const y = laneY(event.endpoint);
          mark(index, svg('line', { class: 'cycle-rule', x1: x, x2: x, y1: y - lane / 2 + 4, y2: y + lane / 2 - 4 }),
            label(x + 8, y + lane / 2 - 6, 'cycle-label', fill(this.text.timeline.cycle, { cycle: event.cycle ?? 0 })));
          break;
        }
        default:
          break;
      }
    });
    // The cursor is drawn under the marks, so it never covers their labels.
    root.append(svg('line', { class: 'cursor', x1: 0, x2: 0, y1: TOP - 4, y2: height - 4 }), marks);
    stage.replaceChildren(root);
  }
}

customElements.define('delivery-simulator', DeliverySimulator);
