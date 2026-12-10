'use client';

import { useEffect, useId, useState } from 'react';

import Link from '#components/Link/Link.tsx';

import styles from './TruncatedText.module.css';

export interface TruncatedTextProps {
  /** The whole value; the cell shows as much as fits, then an ellipsis. */
  readonly text: string;
  /** The tooltip and accessible description; the whole value by default. */
  readonly description?: string;
  /** Makes the value the text of a link (an endpoint's URL to its page; the URL is never the href). */
  readonly href?: string;
  /** Mono text (URLs, event types, codes). */
  readonly mono?: boolean;
}

/**
 * A long value in a list (docs/design/dashboard.md F.4, "Identifiers"; D.13): one line cut with an
 * ellipsis, the whole value (or `description`) as the element's accessible description and as a
 * tooltip on hover and on keyboard focus, which stays while hovered and which Escape hides (WCAG
 * 1.4.13). The element is focusable (a link, or `tabindex="0"`) so keyboard users reach the tooltip.
 * Detail pages wrap long values instead.
 */
export function TruncatedText({ text, description = text, href, mono = true }: TruncatedTextProps) {
  const tooltipId = useId();
  const [dismissed, setDismissed] = useState(false);
  const [hovered, setHovered] = useState(false);
  useEffect(() => {
    if (!hovered) {
      return undefined;
    }
    const onKeyDown = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        setDismissed(true);
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => document.removeEventListener('keydown', onKeyDown);
  }, [hovered]);
  const shared = {
    className: `${styles['value'] ?? ''} ${mono ? (styles['mono'] ?? '') : ''}`,
    'aria-describedby': tooltipId,
    onKeyDown: (event: { key: string }) => {
      if (event.key === 'Escape') {
        setDismissed(true);
      }
    },
    onBlur: () => setDismissed(false),
  };
  return (
    <span
      className={`${styles['wrapper'] ?? ''} ${dismissed ? (styles['dismissed'] ?? '') : ''}`}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => {
        setHovered(false);
        setDismissed(false);
      }}
    >
      {href === undefined ? (
        <span tabIndex={0} {...shared}>
          {text}
        </span>
      ) : (
        <Link href={href} {...shared}>
          {text}
        </Link>
      )}
      <span role="tooltip" id={tooltipId} className={styles['tooltip']}>
        {description}
      </span>
    </span>
  );
}
