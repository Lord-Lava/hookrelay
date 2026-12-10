'use client';

import { useEffect, useId, useRef, useState } from 'react';
import type { Ref } from 'react';

import Link from '#components/Link/Link.tsx';
import { useFixedTooltip } from '#components/Tooltip/useFixedTooltip.ts';

import { watchTruncation } from './truncation.ts';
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
 * ellipsis. Only when the value is actually cut (its scroll width exceeds its width, measured again
 * whenever its box changes and when web fonts finish loading: `truncation.ts`), or when
 * `description` says more than the text, is the whole value (or
 * `description`) its accessible description and a tooltip on hover and on keyboard focus, which
 * stays while hovered and which Escape hides (WCAG 1.4.13); a plain value is then also a Tab stop
 * (`tabindex="0"`) so keyboard users reach the tooltip. A value shown whole is neither focusable nor
 * described, so long lists keep few Tab stops (F.9 accessibility review A10). Detail pages wrap long
 * values instead.
 */
export function TruncatedText({ text, description = text, href, mono = true }: TruncatedTextProps) {
  const tooltipId = useId();
  const value = useRef<HTMLElement>(null);
  const tooltip = useRef<HTMLSpanElement>(null);
  const [truncated, setTruncated] = useState(false);
  const [dismissed, setDismissed] = useState(false);
  const [hovered, setHovered] = useState(false);
  const [focused, setFocused] = useState(false);
  const interactive = truncated || description !== text;
  useEffect(() => {
    const element = value.current;
    if (element === null) {
      return undefined;
    }
    return watchTruncation(element, setTruncated, { ResizeObserver, fonts: document.fonts });
  }, [text]);
  useFixedTooltip(tooltip, interactive && (hovered || focused));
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
    'aria-describedby': interactive ? tooltipId : undefined,
    onKeyDown: (event: { key: string }) => {
      if (event.key === 'Escape') {
        setDismissed(true);
      }
    },
    onFocus: () => setFocused(true),
    onBlur: () => {
      setFocused(false);
      setDismissed(false);
    },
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
        <span ref={value} tabIndex={interactive ? 0 : undefined} {...shared}>
          {text}
        </span>
      ) : (
        <Link ref={value as Ref<HTMLAnchorElement>} href={href} {...shared}>
          {text}
        </Link>
      )}
      {interactive ? (
        <span ref={tooltip} role="tooltip" id={tooltipId} className={styles['tooltip']}>
          {description}
        </span>
      ) : null}
    </span>
  );
}
