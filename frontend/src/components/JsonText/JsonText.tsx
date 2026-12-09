'use client';

import { ChevronDown, ChevronUp, Download } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import type { MouseEvent } from 'react';

import { button } from '#components/Button/Button.tsx';
import { previewUtf8 } from '#lib/json-source.ts';

import styles from './JsonText.module.css';

/** Data above this many UTF-8 bytes shows its first part only (docs/design/dashboard.md D.14). */
export const PREVIEW_BYTES = 64 * 1024;

export interface JsonTextProps {
  /** The formatted JSON text (every number with its original digits, `#lib/json-source.ts`). */
  readonly text: string;
  /** The download's file name, for example `event-41c7aa08.json`. */
  readonly fileName: string;
  readonly label?: string;
}

const kib = (bytes: number): string => new Intl.NumberFormat('en-IN').format(Math.ceil(bytes / 1024));

/**
 * Event data as text (docs/FRONTEND_PLAN.md F.6 H.2, design D.14): a text child of `<pre><code>`
 * that React escapes, so no markup, script or link can come from it: no raw HTML insertion (the
 * ESLint rule react/no-danger and check-frontend.py rule 6 forbid it), no Markdown, no syntax
 * highlighting. Above 64 KiB of UTF-8 it shows the first 64 KiB (cut at a
 * code-point boundary) with "Show all" and "Download JSON": an `a[download]` whose `Blob` URL
 * (`application/json`, made from this text) is created on the click and revoked right after the
 * click has been dispatched, and again on unmount.
 */
export function JsonText({ text, fileName, label = 'Event data' }: JsonTextProps) {
  const [expanded, setExpanded] = useState(false);
  const blobUrl = useRef<string | null>(null);
  const { preview, truncated, totalBytes } = previewUtf8(text, PREVIEW_BYTES);

  const revoke = (): void => {
    if (blobUrl.current !== null) {
      URL.revokeObjectURL(blobUrl.current);
      blobUrl.current = null;
    }
  };
  useEffect(() => revoke, []);

  function download(event: MouseEvent<HTMLAnchorElement>): void {
    revoke();
    const url = URL.createObjectURL(new Blob([text], { type: 'application/json' }));
    blobUrl.current = url;
    const link = event.currentTarget;
    link.href = url;
    // The browser starts the download as the default action of this click, after the handlers; the
    // URL is released in the next task, when the click has been dispatched.
    setTimeout(() => {
      if (blobUrl.current === url) {
        revoke();
      }
      link.href = '#';
    }, 0);
  }

  return (
    <div className={styles['json']}>
      {/* A focusable, labelled region, so keyboard users can scroll it (design D.14). */}
      <pre className={styles['pre']} role="region" tabIndex={0} aria-label={label}>
        <code>{truncated && !expanded ? preview : text}</code>
      </pre>
      {truncated ? (
        <div className={styles['actions']}>
          <p className={styles['note']}>
            {expanded ? `Showing all ${kib(totalBytes)} KiB.` : `Showing the first 64 KiB of ${kib(totalBytes)} KiB.`}
          </p>
          <button type="button" className={button.secondary} aria-expanded={expanded} onClick={() => setExpanded((current) => !current)}>
            {expanded ? <ChevronUp className={button.icon} /> : <ChevronDown className={button.icon} />}
            {expanded ? 'Show less' : 'Show all'}
          </button>
          <a href="#" download={fileName} className={button.secondary} onClick={download}>
            <Download className={button.icon} />
            Download JSON
          </a>
        </div>
      ) : null}
    </div>
  );
}
