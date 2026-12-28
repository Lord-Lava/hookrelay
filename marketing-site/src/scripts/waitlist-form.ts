// <waitlist-form>: the waitlist form's behaviour (MW.4; plan 6.4, 11.5, 11.8; A11Y-8). The fieldset
// is enabled only when this script runs. Turnstile's script is requested only after the visitor
// focuses the form (SEC-3). A submission is a same-origin JSON POST with an Idempotency-Key that is
// replaced after every answer and every edit (MW-D29); errors go to an error summary that takes
// focus, and an invalid address or a required box left empty is also marked on its field (aria-invalid,
// aria-describedby).
import { failureState, postJson } from './waitlist-api.ts';

interface TurnstileApi {
  render(container: HTMLElement, options: Record<string, unknown>): string;
  reset(widget: string): void;
}

const ADDRESS = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

/** The fields that can be wrong, each with the text that always describes it. */
const FIELDS = { email: 'email-hint', statement: '' } as const;

class WaitlistForm extends HTMLElement {
  private key = crypto.randomUUID();
  private token: string | null = null;
  private widget: string | null = null;
  private challenge: 'idle' | 'loading' | 'ready' | 'failed' = 'idle';
  private sending = false;

  connectedCallback(): void {
    const form = this.querySelector('form');
    const fields = this.querySelector<HTMLFieldSetElement>('[data-fields]');
    if (form === null || fields === null) return;
    if (this.dataset.closes !== undefined && Date.now() >= Number(this.dataset.closes)) return this.close();
    fields.disabled = false;
    form.addEventListener('focusin', () => this.loadChallenge(), { once: true });
    // A corrected field is a new request, never a conflict with the earlier one.
    form.addEventListener('input', () => { this.key = crypto.randomUUID(); });
    form.addEventListener('change', () => { this.key = crypto.randomUUID(); });
    form.addEventListener('submit', (event) => {
      event.preventDefault();
      void this.submit();
    });
  }

  /** The waitlist has ended: its words take the form's place, also for a page that was open over the end. */
  private close(focus = false): void {
    this.querySelector<HTMLElement>('form')!.hidden = true;
    this.querySelector<HTMLElement>('[data-summary]')!.hidden = true;
    const closed = this.querySelector<HTMLElement>('[data-closed]');
    if (closed === null) return;
    closed.hidden = false;
    if (focus) closed.focus();
  }

  private message(key: string): string {
    return this.querySelector<HTMLTemplateElement>('template[data-messages]')?.content.querySelector(`[data-key="${key}"]`)?.textContent ?? '';
  }

  private script: HTMLScriptElement | null = null;

  private loadChallenge(): void {
    if (this.challenge !== 'idle') return;
    this.challenge = 'loading';
    const script = document.createElement('script');
    script.src = this.dataset.script ?? '';
    script.async = true;
    script.addEventListener('error', () => { this.challenge = 'failed'; });
    script.addEventListener('load', () => this.renderChallenge());
    this.script = script;
    document.head.append(script);
  }

  /** After a failed load, the next attempt asks for the script again, without a page reload. */
  private retryChallenge(): void {
    this.script?.remove();
    this.script = null;
    this.challenge = 'idle';
    this.loadChallenge();
  }

  private renderChallenge(): void {
    const api = (window as unknown as { turnstile?: TurnstileApi }).turnstile;
    const container = this.querySelector<HTMLElement>('[data-challenge]');
    if (api === undefined || container === null) {
      this.challenge = 'failed';
      return;
    }
    try {
      this.widget = api.render(container, {
        sitekey: this.dataset.sitekey,
        theme: 'auto',
        callback: (token: string) => this.setToken(token),
        'expired-callback': () => this.setToken(null),
        'error-callback': () => this.setToken(null),
      });
      this.challenge = 'ready';
    } catch {
      this.challenge = 'failed';
    }
  }

  /** data-ready marks a solved challenge (for assistive scripts and tests); the token stays private. */
  private setToken(token: string | null): void {
    this.token = token;
    this.toggleAttribute('data-ready', token !== null);
  }

  private resetChallenge(): void {
    this.setToken(null);
    const api = (window as unknown as { turnstile?: TurnstileApi }).turnstile;
    if (api !== undefined && this.widget !== null) api.reset(this.widget);
  }

  private clearErrors(): void {
    for (const [field, described] of Object.entries(FIELDS)) {
      const input = this.querySelector<HTMLInputElement>(`#${field}`)!;
      input.removeAttribute('aria-invalid');
      if (described === '') input.removeAttribute('aria-describedby');
      else input.setAttribute('aria-describedby', described);
      this.querySelector<HTMLElement>(`#${field}-error`)!.hidden = true;
    }
    this.querySelector<HTMLElement>('[data-summary]')!.hidden = true;
  }

  /** Shows the error summary with one message and moves focus to it; the error of a field is also marked there, and links to it. */
  private showError(key: string, field?: keyof typeof FIELDS): void {
    const text = this.message(key);
    const summary = this.querySelector<HTMLElement>('[data-summary]')!;
    const item = document.createElement('li');
    if (field === undefined) {
      item.textContent = text;
    } else {
      const input = this.querySelector<HTMLInputElement>(`#${field}`)!;
      const error = this.querySelector<HTMLElement>(`#${field}-error`)!;
      error.textContent = text;
      error.hidden = false;
      input.setAttribute('aria-invalid', 'true');
      input.setAttribute('aria-describedby', `${FIELDS[field]} ${field}-error`.trim());
      const link = document.createElement('a');
      link.href = `#${field}`;
      link.textContent = text;
      link.addEventListener('click', (event) => {
        event.preventDefault();
        input.focus();
      });
      item.append(link);
    }
    summary.querySelector('[data-summary-list]')!.replaceChildren(item);
    summary.hidden = false;
    summary.focus();
  }

  private busy(on: boolean): void {
    this.sending = on;
    const button = this.querySelector<HTMLButtonElement>('button[type="submit"]')!;
    button.setAttribute('aria-disabled', String(on));
    this.querySelector<HTMLElement>('[data-idle]')!.hidden = on;
    this.querySelector<HTMLElement>('[data-busy]')!.hidden = !on;
  }

  private async submit(): Promise<void> {
    if (this.sending) return;
    this.clearErrors();
    const email = this.querySelector<HTMLInputElement>('#email')!;
    const address = email.value.trim();
    if (address === '') return this.showError('emailMissing', 'email');
    if (!ADDRESS.test(address)) return this.showError('emailInvalid', 'email');
    const statement = this.querySelector<HTMLInputElement>('#statement')!.checked;
    if (!statement) return this.showError('statementMissing', 'statement');
    this.loadChallenge();
    if (this.challenge === 'failed') {
      this.retryChallenge();
      return this.showError('challengeLoad');
    }
    if (this.token === null) return this.showError('challengePending');
    this.busy(true);
    const answer = await postJson(this.dataset.api ?? '', {
      email: address,
      challengeToken: this.token,
      noticeVersion: this.dataset.notice,
      formVersion: this.dataset.form,
      ageAndCountryConfirmed: statement,
      designPartnerContact: this.querySelector<HTMLInputElement>('input[name="design-partner"]')!.checked,
      company: this.querySelector<HTMLInputElement>('input[name="company"]')!.value,
    }, { 'Idempotency-Key': this.key });
    if (answer.status === 202) {
      window.location.assign(`${this.dataset.next ?? '/'}${answer.body.mailDelayed === true ? '#delayed' : ''}`);
      return;
    }
    if (answer.code === 'waitlist-closed') return this.close(true);
    // Every answer consumed this attempt: the next one gets a new key and a new challenge token.
    this.key = crypto.randomUUID();
    this.resetChallenge();
    this.busy(false);
    if (answer.code === 'invalid-email') return this.showError('emailInvalid', 'email');
    if (answer.code === 'country-not-open') return this.showError('countryNotOpen');
    if (answer.code === 'country-unknown') return this.showError('countryUnknown');
    if (answer.code === 'challenge-failed') return this.showError('challengeFailed');
    this.showError(failureState(answer));
  }
}

if (!customElements.get('waitlist-form')) customElements.define('waitlist-form', WaitlistForm);
