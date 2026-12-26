// <manage-page>: /manage (MW.4; plan 6.4, 11.4; ADR-042 decision 6; SEC-10). The manage token travels
// in the link's fragment and is removed from the address bar as soon as it is read. Unsubscribe and
// erasure each ask for a confirmation before the POST.
import { failureState, postJson, showState, takeFragmentToken } from './waitlist-api.ts';

class ManagePage extends HTMLElement {
  connectedCallback(): void {
    const token = takeFragmentToken();
    const actions = this.querySelector<HTMLElement>('[data-actions]');
    if (actions === null) return;
    if (token === null) {
      showState(this, 'noToken', false);
      return;
    }
    actions.hidden = false;
    for (const action of ['unsubscribe', 'erase'] as const) {
      const ask = this.querySelector<HTMLElement>(`[data-ask="${action}"]`)!;
      this.querySelector<HTMLButtonElement>(`[data-start="${action}"]`)!.addEventListener('click', () => {
        for (const other of this.querySelectorAll<HTMLElement>('[data-ask]')) other.hidden = other !== ask;
        ask.hidden = false;
        ask.querySelector<HTMLButtonElement>('[data-yes]')!.focus();
      });
      ask.querySelector<HTMLButtonElement>('[data-no]')!.addEventListener('click', () => {
        ask.hidden = true;
        this.querySelector<HTMLButtonElement>(`[data-start="${action}"]`)!.focus();
      });
      ask.querySelector<HTMLButtonElement>('[data-yes]')!.addEventListener('click', () => void this.run(action, token, ask));
    }
  }

  private async run(action: 'unsubscribe' | 'erase', token: string, ask: HTMLElement): Promise<void> {
    const yes = ask.querySelector<HTMLButtonElement>('[data-yes]')!;
    if (yes.getAttribute('aria-disabled') === 'true') return;
    yes.setAttribute('aria-disabled', 'true');
    const answer = await postJson((action === 'erase' ? this.dataset.erasure : this.dataset.unsubscribe) ?? '', { manageToken: token });
    yes.setAttribute('aria-disabled', 'false');
    ask.hidden = true;
    if (answer.status === 200) {
      if (action === 'erase') this.querySelector<HTMLElement>('[data-actions]')!.hidden = true;
      return showState(this, action === 'erase' ? 'erased' : 'unsubscribed');
    }
    if (answer.status === 400) {
      this.querySelector<HTMLElement>('[data-actions]')!.hidden = true;
      return showState(this, 'invalid');
    }
    showState(this, failureState(answer));
  }
}

if (!customElements.get('manage-page')) customElements.define('manage-page', ManagePage);
