// <motion-control>: the page-level "Pause animations" toggle. Every instance on the page (the
// header's and the menu's) shows the controller's state; pressing one pauses or releases every
// animation of the page (src/scripts/motion.ts).
import { motion } from './motion.ts';

class MotionControl extends HTMLElement {
  private unsubscribe: (() => void) | null = null;
  private wiring: AbortController | null = null;

  connectedCallback(): void {
    const button = this.querySelector<HTMLButtonElement>('button');
    if (button === null) return;
    const render = () => button.setAttribute('aria-pressed', String(motion().state.paused));
    // One listener per connection: moving the element must not add a second one.
    this.wiring = new AbortController();
    button.addEventListener('click', () => motion().setPaused(!motion().state.paused), { signal: this.wiring.signal });
    this.unsubscribe = motion().subscribe(render);
    render();
    this.dataset.ready = '';
  }

  disconnectedCallback(): void {
    this.wiring?.abort();
    this.wiring = null;
    this.unsubscribe?.();
    this.unsubscribe = null;
  }
}

customElements.define('motion-control', MotionControl);
