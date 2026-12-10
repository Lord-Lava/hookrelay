'use client';

import { ChevronDown, ChevronUp, Download } from 'lucide-react';
import { useState } from 'react';

import { button } from '#components/Button/Button.tsx';

import styles from './JsonText.module.css';

export interface JsonTextProps {
  /** The text, or its first 64 KiB of UTF-8 (`eventDataPreview`); never more is sent with the page. */
  readonly preview: string;
  readonly truncated: boolean;
  /** The UTF-8 length of the whole text. */
  readonly totalBytes: number;
  /** False when the text is compact because indenting it would pass 4 MiB. */
  readonly indented: boolean;
  /** The event's data route, which answers the whole text (`#server/event-data.ts`). */
  readonly dataHref: string;
  /** The same route as an attachment. */
  readonly downloadHref: string;
  /** The download's file name, for example `event-41c7aa08….json`. */
  readonly fileName: string;
  readonly label?: string;
}

const kib = (bytes: number): string => new Intl.NumberFormat('en-IN').format(Math.ceil(bytes / 1024));

type Whole = { readonly kind: 'none' } | { readonly kind: 'loading' } | { readonly kind: 'failed' } | { readonly kind: 'loaded'; readonly text: string };

/**
 * Event data as text (docs/FRONTEND_PLAN.md F.6 H.2, design D.14): a text child of `<pre><code>`
 * that React escapes, so no markup, script or link can come from it: no raw HTML insertion (the
 * ESLint rule react/no-danger and check-frontend.py rule 6 forbid it), no Markdown, no syntax
 * highlighting. Above 64 KiB of UTF-8 the page holds only the first 64 KiB (cut at a code-point
 * boundary): "Show all" reads the whole text from the event's data route when it is pressed, and
 * "Download JSON" is a link to that route's attachment, so no Blob URL is made.
 */
export function JsonText({ preview, truncated, totalBytes, indented, dataHref, downloadHref, fileName, label = 'Event data' }: JsonTextProps) {
  const [expanded, setExpanded] = useState(false);
  const [whole, setWhole] = useState<Whole>({ kind: 'none' });

  async function showAll(): Promise<void> {
    if (whole.kind === 'loaded') {
      setExpanded(true);
      return;
    }
    setWhole({ kind: 'loading' });
    try {
      const response = await fetch(dataHref, { credentials: 'same-origin', cache: 'no-store', redirect: 'error', headers: { Accept: 'application/json' } });
      if (!response.ok) {
        setWhole({ kind: 'failed' });
        return;
      }
      setWhole({ kind: 'loaded', text: await response.text() });
      setExpanded(true);
    } catch {
      setWhole({ kind: 'failed' });
    }
  }

  const shown = expanded && whole.kind === 'loaded' ? whole.text : preview;
  return (
    <div className={styles['json']}>
      {indented ? null : <p className={styles['note']}>Shown without indentation: indented, this data would be larger than 4 MiB.</p>}
      {/* A focusable, labelled region, so keyboard users can scroll it (design D.14). */}
      <pre className={styles['pre']} role="region" tabIndex={0} aria-label={label}>
        <code>{shown}</code>
      </pre>
      {truncated ? (
        <div className={styles['actions']}>
          <p className={styles['note']}>
            {expanded ? `Showing all ${kib(totalBytes)} KiB.` : `Showing the first 64 KiB of ${kib(totalBytes)} KiB.`}
          </p>
          {expanded ? (
            <button type="button" className={button.secondary} aria-expanded onClick={() => setExpanded(false)}>
              <ChevronUp className={button.icon} />
              Show less
            </button>
          ) : (
            <button type="button" className={button.secondary} aria-expanded={false} disabled={whole.kind === 'loading'} onClick={() => void showAll()}>
              <ChevronDown className={button.icon} />
              {whole.kind === 'loading' ? 'Loading…' : 'Show all'}
            </button>
          )}
          <a href={downloadHref} download={fileName} className={button.secondary}>
            <Download className={button.icon} />
            Download JSON
          </a>
          {whole.kind === 'failed' ? (
            <p className={styles['note']} role="alert">
              The whole data could not be loaded. Try again, or download it.
            </p>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
