// <confirm-page>: /confirm (MW.4; plan 6.4, 11.4; MW-D06, SEC-10). The token travels in the link's
// fragment, which no server, log or Referer sees; the page reads it, removes it from the address bar
// at once, and confirms only when the visitor presses the button (a POST), never on load, because
// link scanners prefetch links. The optional answers go once, with the follow-up token of the answer.
import { failureState, postJson, showState, takeFragmentToken } from './waitlist-api.ts';

class ConfirmPage extends HTMLElement {
  private followUpToken: string | null = null;

  connectedCallback(): void {
    const token = takeFragmentToken();
    const button = this.querySelector<HTMLButtonElement>('[data-confirm]');
    const questions = this.querySelector<HTMLFormElement>('[data-questions]');
    if (button === null || questions === null) return;
    if (token === null) {
      showState(this, 'noToken', false);
      return;
    }
    this.querySelector<HTMLElement>('[data-start]')!.hidden = false;
    button.addEventListener('click', () => void this.confirm(token, button));
    questions.addEventListener('submit', (event) => {
      event.preventDefault();
      void this.save(questions);
    });
  }

  private async confirm(token: string, button: HTMLButtonElement): Promise<void> {
    if (button.getAttribute('aria-disabled') === 'true') return;
    button.setAttribute('aria-disabled', 'true');
    const answer = await postJson(this.dataset.api ?? '', { token });
    button.setAttribute('aria-disabled', 'false');
    if (answer.status === 200) {
      this.querySelector<HTMLElement>('[data-start]')!.hidden = true;
      if (typeof answer.body.followUpToken === 'string') {
        this.followUpToken = answer.body.followUpToken;
        showState(this, 'confirmed');
        this.querySelector<HTMLElement>('[data-questions-section]')!.hidden = false;
      } else {
        showState(this, 'already');
      }
      return;
    }
    if (answer.status === 410) return this.finish('expired');
    if (answer.status === 400) return this.finish('invalid');
    showState(this, failureState(answer));
  }

  private finish(state: string): void {
    this.querySelector<HTMLElement>('[data-start]')!.hidden = true;
    showState(this, state);
  }

  private async save(questions: HTMLFormElement): Promise<void> {
    if (this.followUpToken === null) return;
    const value = (name: string) => {
      const field = questions.elements.namedItem(name) as HTMLSelectElement | null;
      return field === null || field.value === '' ? undefined : field.value;
    };
    const answer = await postJson(this.dataset.followUp ?? '', {
      followUpToken: this.followUpToken,
      formVersion: this.dataset.form,
      useCase: value('useCase'),
      monthlyVolume: value('monthlyVolume'),
      receiverRegion: value('receiverRegion'),
      // The box starts empty whatever the visitor chose on the form, so an empty box is no answer, never "no".
      designPartnerContact: (questions.elements.namedItem('designPartnerContact') as HTMLInputElement).checked ? true : undefined,
    });
    const section = this.querySelector<HTMLElement>('[data-questions-section]')!;
    if (answer.status === 204) {
      this.followUpToken = null;
      section.hidden = true;
      return showState(this, 'saved');
    }
    if (answer.status === 410 || answer.status === 400) {
      section.hidden = true;
      return showState(this, 'questionsExpired');
    }
    showState(this, failureState(answer));
  }
}

if (!customElements.get('confirm-page')) customElements.define('confirm-page', ConfirmPage);
