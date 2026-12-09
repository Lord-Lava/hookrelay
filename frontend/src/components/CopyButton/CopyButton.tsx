'use client';

import { Check, Copy } from 'lucide-react';
import { useState } from 'react';

import { button, classes } from '#components/Button/Button.tsx';

import styles from './CopyButton.module.css';

export interface CopyButtonProps {
  readonly value: string;
  /** The accessible name naming the kind of value, for example "Copy project ID" (design F.4). */
  readonly label: string;
}

/**
 * An icon-only copy button for an identifier (design sections D.5 and F.4): 36 × 36 px with an
 * accessible name; the result is announced in a status line next to it.
 */
export function CopyButton({ value, label }: CopyButtonProps) {
  const [copy, setCopy] = useState<'idle' | 'copied' | 'failed'>('idle');

  async function copyValue(): Promise<void> {
    try {
      await navigator.clipboard.writeText(value);
      setCopy('copied');
    } catch {
      setCopy('failed');
    }
  }

  return (
    <span className={styles['wrapper']}>
      <button type="button" className={classes(button.ghost, styles['button'])} aria-label={label} onClick={() => void copyValue()}>
        {copy === 'copied' ? <Check className={button.icon} /> : <Copy className={button.icon} />}
      </button>
      <span role="status" className={styles['status']}>
        {copy === 'copied' ? 'Copied to clipboard.' : copy === 'failed' ? 'Copy failed. Select the value and copy it with your keyboard.' : ''}
      </span>
    </span>
  );
}
