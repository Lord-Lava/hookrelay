// <signature-lab>: the interactive part of the signature lab (src/components/SignatureLab.astro). It
// reads the published vectors from the element's own inline code (checked against the contract by
// scripts/check-code.ts), shows the instrument the page renders hidden, and re-verifies the request
// on every change with src/scripts/signature-verify.ts. Every word it shows is already on the page
// (the copy registry checks it): the script only chooses which one is visible and fills in values.
// Nothing is stored, logged or sent: the fields are cleared when the page is hidden, no value enters
// the URL, and the only clock read is the device's, when the visitor chooses it.
import { constantTimeEqual, sameJson, tamper, v1Signatures, verifyRequest, type LabRequest, type Verification } from './signature-verify.ts';

type FieldName = keyof LabRequest;
const FIELD_NAMES = ['secret', 'id', 'timestamp', 'signatureHeader', 'body'] as const satisfies readonly FieldName[];
/** The data-field and data-part name of each request member. */
const DOM_NAME: Record<FieldName, string> = { secret: 'secret', id: 'id', timestamp: 'timestamp', signatureHeader: 'signature', body: 'body' };
const ANNOUNCE_DELAY = 600;
const ANNOUNCE_REPEAT_DELAY = 50;

/** A request read member by member through its DOM name. */
function readRequest(get: (domName: string) => string): LabRequest {
  return { secret: get('secret'), id: get('id'), timestamp: get('timestamp'), signatureHeader: get('signature'), body: get('body') };
}
/** When a verification's result is announced: never (the first one, on load), at once, or after typing pauses. */
type Announce = 'silent' | 'now' | 'later';

type Preset = LabRequest;

class SignatureLab extends HTMLElement {
  readonly #presets = new Map<string, Preset>();
  readonly #fields = new Map<FieldName, HTMLInputElement | HTMLTextAreaElement>();
  #loaded: Preset | null = null;
  #run = 0;
  #announced = '';
  #announceTimer: ReturnType<typeof setTimeout> | undefined;
  #listeners: AbortController | null = null;

  connectedCallback(): void {
    const instrument = this.querySelector<HTMLElement>('[data-lab-instrument]');
    if (instrument === null) return;
    if (!globalThis.crypto?.subtle) {
      // WebCrypto exists only in secure contexts: say so instead of leaving the lab silently absent.
      const notice = this.querySelector<HTMLElement>('[data-lab-unsupported]');
      if (notice !== null) notice.hidden = false;
      return;
    }
    for (const block of this.querySelectorAll<HTMLElement>('[data-preset]')) {
      const part = (name: string): string => block.querySelector(`[data-part="${name}"]`)?.textContent ?? '';
      this.#presets.set(block.dataset.preset ?? '', readRequest(part));
    }
    for (const name of FIELD_NAMES) {
      const element = this.querySelector<HTMLInputElement | HTMLTextAreaElement>(`[data-field="${DOM_NAME[name]}"]`);
      if (element === null) return;
      this.#fields.set(name, element);
    }
    if (this.#presets.size === 0) return;
    this.#listeners = new AbortController();
    const { signal } = this.#listeners;
    this.addEventListener('input', (event) => {
      if (event.target instanceof HTMLTextAreaElement || (event.target instanceof HTMLInputElement && event.target.type === 'text')) this.#verify('later');
    }, { signal });
    // webhook-id, the signature header and the secret are one-line values: Enter adds no line break.
    this.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' && event.target instanceof HTMLTextAreaElement && event.target.dataset.field !== 'body') event.preventDefault();
    }, { signal });
    this.addEventListener('change', (event) => {
      if (!(event.target instanceof HTMLInputElement) || event.target.type !== 'radio') return;
      if (event.target.name === 'lab-vector') this.#load(event.target.dataset.presetKey ?? '');
      this.#verify('now');
    }, { signal });
    this.addEventListener('click', (event) => {
      const button = event.target instanceof Element ? event.target.closest('button') : null;
      if (button === null || !this.contains(button)) return;
      if (button.hasAttribute('data-reset')) this.#reset();
      else if (button.dataset.tamper) this.#change(button.dataset.tamper);
      else return;
      this.#verify('now');
    }, { signal });
    // Typed values never outlive the page: cleared when it is hidden, the vector reloaded if it returns.
    window.addEventListener('pagehide', () => this.#clear(), { signal });
    window.addEventListener('pageshow', (event) => {
      if (event.persisted) {
        this.#reset();
        this.#verify('silent');
      }
    }, { signal });
    this.#reset();
    instrument.hidden = false;
    for (const note of this.querySelectorAll<HTMLElement>('[data-lab-live]')) note.hidden = false;
    this.#verify('silent');
  }

  disconnectedCallback(): void {
    this.#listeners?.abort();
    this.#listeners = null;
    clearTimeout(this.#announceTimer);
  }

  #value(name: FieldName): string {
    return this.#fields.get(name)?.value ?? '';
  }

  #request(): LabRequest {
    return { secret: this.#value('secret'), id: this.#value('id'), timestamp: this.#value('timestamp'),
      signatureHeader: this.#value('signatureHeader'), body: this.#value('body') };
  }

  #load(key: string): void {
    const preset = this.#presets.get(key);
    if (preset === undefined) return;
    this.#loaded = preset;
    for (const name of FIELD_NAMES) {
      const field = this.#fields.get(name);
      if (field !== undefined) field.value = preset[name];
    }
  }

  #reset(): void {
    const first = this.querySelector<HTMLInputElement>('input[name="lab-vector"]');
    if (first !== null) first.checked = true;
    const vectorClock = this.querySelector<HTMLInputElement>('input[data-clock="vector"]');
    if (vectorClock !== null) vectorClock.checked = true;
    this.#load(first?.dataset.presetKey ?? '');
  }

  #change(action: string): void {
    const tolerance = Number(this.dataset.tolerance);
    const set = (name: FieldName, value: string): void => {
      const field = this.#fields.get(name);
      if (field !== undefined) field.value = value;
    };
    if (action === 'byte') set('body', tamper.oneByte(this.#value('body')));
    else if (action === 'pretty') set('body', tamper.prettyPrint(this.#value('body')));
    else if (action === 'signature') set('signatureHeader', tamper.signature(this.#value('signatureHeader')));
    else if (action === 'id') set('id', tamper.webhookId(this.#value('id')));
    else if (action === 'timestamp') set('timestamp', tamper.laterTimestamp(this.#value('timestamp'), tolerance));
  }

  #clockIsDevice(): boolean {
    return this.querySelector<HTMLInputElement>('input[name="lab-clock"]:checked')?.dataset.clock === 'device';
  }

  #verify(announce: Announce): void {
    const run = ++this.#run;
    const request = this.#request();
    const device = this.#clockIsDevice();
    const now = device ? Math.floor(Date.now() / 1000) : Number(this.dataset.vectorTime);
    verifyRequest(request, { now, tolerance: Number(this.dataset.tolerance) }).then((result) => {
      // A later change may have finished first: only the newest verification is shown.
      if (run === this.#run) this.#show(request, result, device, announce);
    }, () => {
      if (run === this.#run) this.#show(request, null, device, announce);
    });
  }

  #show(request: LabRequest, result: Verification | null, device: boolean, announce: Announce): void {
    const loaded = this.#loaded;
    const edited = FIELD_NAMES.filter((name) => loaded !== null && request[name] !== loaded[name]);
    const verdict = result?.accepted ? 'accepted' : 'rejected';
    const verdictElement = this.querySelector<HTMLElement>('[data-lab-verdict]');
    if (verdictElement !== null) {
      verdictElement.dataset.state = verdict;
      this.#choose(verdictElement, verdict);
    }
    const states = {
      timestamp: [result?.timestamp ?? 'malformed', result?.timestamp === 'within' ? 'pass' : 'fail'],
      secret: [result?.secret ?? 'malformed', result?.secret === 'valid' ? 'pass' : 'fail'],
      signature: [result?.signature ?? 'not-computed', result?.signature === 'match' ? 'pass' : result?.signature === 'not-computed' || result === null ? 'skip' : 'fail'],
    } as const;
    for (const [name, [state, mark]] of Object.entries(states)) {
      const row = this.querySelector<HTMLElement>(`[data-check="${name}"]`);
      if (row === null) continue;
      row.dataset.state = mark;
      this.#choose(row, state);
    }
    this.#output('skew', result?.skewSeconds === null || result === null ? '' : String(result.skewSeconds));
    this.#output('v1-items', result === null ? '' : String(result.v1Items));
    this.#output('body-bytes', result === null ? '' : String(result.bodyBytes));
    this.#output('signed-bytes', result === null ? '' : String(result.signedBytes));
    this.#output('computed', result?.computed ?? '');
    this.#trace(request, edited);
    this.#items(request, result);

    const bodyChangedOnlyInBytes = loaded !== null && request.body !== loaded.body && sameJson(request.body, loaded.body);
    const reasons = new Set<string>();
    if (result?.accepted) reasons.add('accepted');
    if (result?.timestamp === 'outside') reasons.add('outside');
    if (result?.timestamp === 'outside' && device && loaded !== null && request.timestamp === loaded.timestamp) reasons.add('device-clock');
    if (result?.timestamp === 'malformed') reasons.add('malformed-timestamp');
    if (result?.secret === 'malformed') reasons.add('secret');
    if (result?.signature === 'no-v1-item') reasons.add('no-v1-item');
    if (result?.signature === 'mismatch') reasons.add('mismatch');
    if (result?.signature === 'mismatch' && bodyChangedOnlyInBytes) reasons.add('same-json');
    if (edited.length > 0) reasons.add('edited');
    for (const item of this.querySelectorAll<HTMLElement>('[data-why]')) item.hidden = !reasons.has(item.dataset.why ?? '');
    for (const name of FIELD_NAMES) {
      const isEdited = edited.includes(name);
      const marker = this.querySelector<HTMLElement>(`[data-edited-for="${DOM_NAME[name]}"]`);
      if (marker !== null) marker.hidden = !isEdited;
      const listed = this.querySelector<HTMLElement>(`[data-edited-name="${DOM_NAME[name]}"]`);
      if (listed !== null) listed.hidden = !isEdited;
    }
    this.#announce(announce);
  }

  /** Shows the child whose data-when is `state` and hides its siblings with a data-when. */
  #choose(container: HTMLElement, state: string): void {
    for (const option of container.querySelectorAll<HTMLElement>(':scope [data-when]')) {
      if (option.closest('[data-check], [data-lab-verdict]') === container) option.hidden = option.dataset.when !== state;
    }
  }

  /** Empties every field and every value shown from them (pagehide), so nothing typed stays in a cached page. */
  #clear(): void {
    this.#run += 1;
    clearTimeout(this.#announceTimer);
    for (const field of this.#fields.values()) field.value = '';
    for (const element of this.querySelectorAll<HTMLElement>('[data-out]')) element.replaceChildren();
    const region = this.querySelector<HTMLElement>('[data-announce]');
    if (region !== null) region.textContent = '';
    this.#announced = '';
  }

  #output(name: string, value: string): void {
    const element = this.querySelector<HTMLElement>(`[data-out="${name}"]`);
    if (element !== null && element.textContent !== value) element.textContent = value;
  }

  /** The signed content in three marked segments, so each part and each edited part can be seen. */
  #trace(request: LabRequest, edited: readonly FieldName[]): void {
    const element = this.querySelector<HTMLElement>('[data-out="signed"]');
    if (element === null) return;
    const segment = (part: 'id' | 'timestamp' | 'body', text: string, name: FieldName): HTMLElement => {
      const span = document.createElement('span');
      span.className = `lab__segment lab__segment--${part}`;
      if (edited.includes(name)) span.dataset.edited = '';
      span.textContent = text;
      return span;
    };
    const dot = (): HTMLElement => {
      const span = document.createElement('span');
      span.className = 'lab__dot';
      span.textContent = '.';
      return span;
    };
    element.replaceChildren(segment('id', request.id, 'id'), dot(), segment('timestamp', request.timestamp, 'timestamp'), dot(),
      segment('body', request.body, 'body'));
  }

  /** Each v1 item of the header, marked as equal to the computed signature or not. */
  #items(request: LabRequest, result: Verification | null): void {
    const list = this.querySelector<HTMLElement>('[data-out="items"]');
    const template = this.querySelector<HTMLTemplateElement>('template[data-item-template]');
    if (list === null || template === null) return;
    const computed = result?.computed?.slice('v1,'.length) ?? null;
    list.replaceChildren(...v1Signatures(request.signatureHeader).map((signature) => {
      const item = template.content.firstElementChild?.cloneNode(true);
      if (!(item instanceof HTMLElement)) return document.createElement('li');
      item.dataset.state = computed === null ? 'skip' : constantTimeEqual(signature, computed) ? 'pass' : 'fail';
      const value = item.querySelector('[data-item-value]');
      if (value !== null) value.textContent = `v1,${signature}`;
      return item;
    }));
  }

  /**
   * One polite message with the verdict and each failing check, in the page's own words: at once for a
   * button, a preset or the clock, and after typing pauses, so a screen reader is not interrupted at
   * every key.
   */
  #announce(when: Announce): void {
    clearTimeout(this.#announceTimer);
    const say = (): void => {
      const region = this.querySelector<HTMLElement>('[data-announce]');
      if (region === null) return;
      const visibleText = (selector: string): string[] => [...this.querySelectorAll<HTMLElement>(selector)]
        .filter((element) => !element.hidden).map((element) => (element.textContent ?? '').trim()).filter((text) => text !== '');
      const verdict = visibleText('[data-lab-verdict] [data-when]');
      const failing = [...this.querySelectorAll<HTMLElement>('[data-check][data-state="fail"], [data-check][data-state="skip"]')]
        .flatMap((row) => [...row.querySelectorAll<HTMLElement>('.lab__check-state [data-when]')])
        .filter((element) => !element.hidden).map((element) => (element.textContent ?? '').trim());
      const message = [...verdict, ...failing].map((text) => `${text}.`).join(' ');
      if (when === 'silent' || (when === 'later' && message === this.#announced)) {
        this.#announced = message;
        return;
      }
      this.#announced = message;
      // A button press is always answered, even with the same result: the region is emptied first,
      // so the repeated message is a change that assistive technology announces.
      region.textContent = '';
      this.#announceTimer = setTimeout(() => { region.textContent = message; }, ANNOUNCE_REPEAT_DELAY);
    };
    if (when === 'later') this.#announceTimer = setTimeout(say, ANNOUNCE_DELAY);
    else say();
  }
}

if (!customElements.get('signature-lab')) customElements.define('signature-lab', SignatureLab);
