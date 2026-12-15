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
      // Only the checked copy text (scripts/check-code.ts) is ever copied; no fallback to the page text.
      const text = target.dataset.copy;
      if (text === undefined) {
        status.textContent = this.dataset.failed ?? '';
        return;
      }
      navigator.clipboard.writeText(text).then(
        () => { status.textContent = this.dataset.copied ?? ''; },
        () => { status.textContent = this.dataset.failed ?? ''; },
      );
    });
    this.hidden = false;
  }
}

if (!customElements.get('copy-button')) customElements.define('copy-button', CopyButton);
