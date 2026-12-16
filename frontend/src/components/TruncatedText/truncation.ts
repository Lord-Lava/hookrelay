/**
 * Whether a one-line value is cut, measured again whenever it can change (F.9 PR reviews 2 and 6):
 * when the element's box changes (`ResizeObserver`), and when web fonts finish loading
 * (`document.fonts.ready` and each `loadingdone`), because the web font's swap changes the text's width
 * without changing a box that is already at its maximum width. The environment is a parameter so
 * the unit tests can drive it.
 */

export interface TruncationEnvironment {
  readonly ResizeObserver: new (callback: () => void) => { observe(target: Element): void; disconnect(): void };
  readonly fonts?: {
    readonly ready: Promise<unknown>;
    addEventListener(type: 'loadingdone', listener: () => void): void;
    removeEventListener(type: 'loadingdone', listener: () => void): void;
  };
}

/** A value is cut when its text is wider than its box. */
export function isCut(element: { readonly scrollWidth: number; readonly clientWidth: number }): boolean {
  return element.scrollWidth > element.clientWidth;
}

/** Reports `isCut(element)` now and on every change; returns the function that stops watching. */
export function watchTruncation(element: Element, onChange: (cut: boolean) => void, environment: TruncationEnvironment): () => void {
  let active = true;
  const measure = (): void => {
    if (active) {
      onChange(isCut(element));
    }
  };
  measure();
  const observer = new environment.ResizeObserver(measure);
  observer.observe(element);
  const fonts = environment.fonts;
  fonts?.addEventListener('loadingdone', measure);
  void fonts?.ready.then(measure, () => undefined);
  return () => {
    active = false;
    observer.disconnect();
    fonts?.removeEventListener('loadingdone', measure);
  };
}
