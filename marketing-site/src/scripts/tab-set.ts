// <tab-set>: the ARIA tabs pattern (roving tabindex, arrow keys, Home and End) over panels that
// are all visible without JavaScript, each with its own heading. With JavaScript the headings
// become tabs and only the selected panel is shown.
class TabSet extends HTMLElement {
  connectedCallback(): void {
    const panels = [...this.querySelectorAll<HTMLElement>(':scope > [data-tab-panel]')];
    if (panels.length < 2 || this.querySelector(':scope > [role="tablist"]')) return;
    const list = document.createElement('div');
    list.setAttribute('role', 'tablist');
    list.setAttribute('aria-label', this.dataset.label ?? '');
    list.className = 'tab-set__list';
    const tabs = panels.map((panel, index) => {
      const tab = document.createElement('button');
      tab.type = 'button';
      tab.setAttribute('role', 'tab');
      tab.id = `${panel.id}-tab`;
      tab.textContent = panel.dataset.tabLabel ?? String(index + 1);
      tab.setAttribute('aria-controls', panel.id);
      panel.setAttribute('role', 'tabpanel');
      panel.setAttribute('aria-labelledby', tab.id);
      panel.querySelector('[data-tab-heading]')?.setAttribute('hidden', '');
      list.append(tab);
      return tab;
    });
    const select = (index: number, focus: boolean): void => {
      tabs.forEach((tab, position) => {
        const selected = position === index;
        tab.setAttribute('aria-selected', String(selected));
        tab.tabIndex = selected ? 0 : -1;
        panels[position]!.hidden = !selected;
      });
      if (focus) tabs[index]!.focus();
    };
    list.addEventListener('click', (event) => {
      const index = tabs.indexOf((event.target as HTMLElement).closest('button') as HTMLButtonElement);
      if (index >= 0) select(index, false);
    });
    list.addEventListener('keydown', (event) => {
      const current = tabs.findIndex((tab) => tab.getAttribute('aria-selected') === 'true');
      const next = { ArrowRight: current + 1, ArrowLeft: current - 1, Home: 0, End: tabs.length - 1 }[event.key];
      if (next === undefined) return;
      event.preventDefault();
      select((next + tabs.length) % tabs.length, true);
    });
    this.prepend(list);
    this.classList.add('tab-set--enhanced');
    select(0, false);
  }
}

if (!customElements.get('tab-set')) customElements.define('tab-set', TabSet);
