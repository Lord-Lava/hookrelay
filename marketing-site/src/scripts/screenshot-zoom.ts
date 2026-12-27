// <screenshot-zoom>: opens the full-size image of a screenshot link in a modal dialog. Without
// JavaScript the links open the image itself. The dialog is the browser's own: it keeps the focus inside,
// closes with Escape and gives the focus back to the link.
class ScreenshotZoom extends HTMLElement {
  connectedCallback(): void {
    const dialog = this.querySelector('dialog');
    const frame = this.querySelector('[data-zoom-frame]');
    if (dialog === null || frame === null) return;
    this.addEventListener('click', (event) => {
      const target = event.target as Element;
      if (target.closest('[data-zoom-close]') || target === dialog) {
        dialog.close();
        return;
      }
      const link = target.closest<HTMLAnchorElement>('a[data-zoom]');
      // A modified click keeps its meaning (a new tab, a download).
      if (link === null || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
      event.preventDefault();
      const image = document.createElement('img');
      image.width = Number(link.dataset.width);
      image.height = Number(link.dataset.height);
      image.alt = link.closest('.shot__theme')?.querySelector('img')?.alt ?? '';
      image.src = link.href;
      frame.replaceChildren(image);
      dialog.showModal();
      frame.scrollTo(0, 0);
    });
  }
}

if (!customElements.get('screenshot-zoom')) customElements.define('screenshot-zoom', ScreenshotZoom);
