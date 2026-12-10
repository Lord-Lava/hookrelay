'use client';

import { Check, Copy } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { flushSync } from 'react-dom';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';

import { discardOnLeave } from './discard-on-leave.ts';
import styles from './OneTimeSecret.module.css';

export interface OneTimeSecretProps {
  /** "Copy this link now; it cannot be shown again." (design section F.2). */
  readonly warning: string;
  readonly label: string;
  readonly value: string;
  /** Sentences about the value (validity, who it works for). */
  readonly children?: ReactNode;
  /**
   * Discards the value: Done, and leaving the page (`pagehide`, committed before the page can be
   * frozen into the back-forward cache, and a `pageshow` from that cache), so a restore shows nothing.
   */
  readonly onDone: () => void;
}

/**
 * A value shown once (docs/design/dashboard.md D.12; docs/FRONTEND_PLAN.md section 5.4): it lives
 * only in the Server Action's result and this component's state, never in a URL, storage, a log
 * or an `<input>`. Leaving the page discards it, and reloading never shows it again. Each new value
 * moves focus to the warning (the submit button that created it is disabled while pending): the
 * warning alone, outside every live region, so a screen reader does not read the value aloud.
 */
export function OneTimeSecret({ warning, label, value, children, onDone }: OneTimeSecretProps) {
  const [copy, setCopy] = useState<'idle' | 'copied' | 'failed'>('idle');
  const warningRef = useRef<HTMLSpanElement>(null);

  useEffect(() => {
    warningRef.current?.focus();
  }, [value]);

  useEffect(() => discardOnLeave(window, onDone, flushSync), [onDone]);

  async function copyValue(): Promise<void> {
    try {
      await navigator.clipboard.writeText(value);
      setCopy('copied');
    } catch {
      setCopy('failed');
    }
  }

  return (
    <Banner
      tone="warning"
      title={
        <span ref={warningRef} tabIndex={-1}>
          {warning}
        </span>
      }
    >
      <div className={styles['panel']}>
        {children}
        <p className={styles['label']}>{label}</p>
        <code className={styles['value']}>{value}</code>
        <div className={styles['actions']}>
          <button type="button" className={button.secondary} onClick={() => void copyValue()}>
            {copy === 'copied' ? <Check className={styles['icon']} /> : <Copy className={styles['icon']} />}
            Copy
          </button>
          <button type="button" className={button.secondary} onClick={onDone}>
            Done
          </button>
        </div>
        <p role="status">
          {copy === 'copied' ? 'Copied to clipboard.' : copy === 'failed' ? 'Copy failed. Select the value and copy it with your keyboard.' : ''}
        </p>
      </div>
    </Banner>
  );
}
