// <copy-button>: copies the text of the listing it names (data-for: the id of an element whose
// data-copy holds the exact text) and reports the result in its own status region, which is not
// cleared on a timer (plan 8.6). Rendered hidden; shown only when the Clipboard API exists, so a
// visitor without JavaScript never sees a dead button.
class CopyButton extends HTMLElement {
  connectedCallback(): void {
    const button = this.querySelector('button');
    const status = this.querySelector<HTMLElement>('[role="status"]');
    const target = this.dataset.for ? document.getElementById(this.dataset.for) : null;
    if (button === null || status === null || target === null || !navigator.clipboard) return;
    button.addEventListener('click', () => {
      const text = target.dataset.copy ?? target.textContent ?? '';
      navigator.clipboard.writeText(text).then(
        () => { status.textContent = this.dataset.copied ?? ''; },
        () => { status.textContent = this.dataset.failed ?? ''; },
      );
    });
    this.hidden = false;
  }
}

if (!customElements.get('copy-button')) customElements.define('copy-button', CopyButton);
