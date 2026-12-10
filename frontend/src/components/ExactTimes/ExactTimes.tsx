'use client';

import { createContext, useContext, useState } from 'react';
import type { ReactNode } from 'react';

import { button, classes } from '#components/Button/Button.tsx';

import styles from './ExactTimes.module.css';

const ExactTimesContext = createContext(false);

/** Whether the list around a timestamp shows exact times instead of relative ones. */
export function useExactTimes(): boolean {
  return useContext(ExactTimesContext);
}

export interface ExactTimesProps {
  /** The list's caption, which names the toggle for screen readers when a page has several lists. */
  readonly caption: string;
  readonly children: ReactNode;
}

/**
 * "Show exact times" for one list (docs/design/dashboard.md D.13, decision Q-D8 as refined in F.9):
 * a list's timestamps are not Tab stops, so a sighted keyboard user reads their exact times by
 * pressing this one button above the list instead of tabbing to every time. Its text says what it
 * does next ("Show relative times" once pressed), so the state is in words, not in a colour; screen
 * readers get the exact time with each relative one either way, and hear "Exact times shown" or
 * "Exact times hidden" from a polite live region beside the button (F.9 PR review 16; not the
 * page's status region, which takes focus and exists on few pages). The state lives in the browser.
 */
export function ExactTimes({ caption, children }: ExactTimesProps) {
  const [exact, setExact] = useState(false);
  const [announcement, setAnnouncement] = useState('');
  return (
    <ExactTimesContext value={exact}>
      <div className={styles['toolbar']}>
        <button
          type="button"
          className={classes(button.ghost, button.compact)}
          onClick={() => {
            setExact(!exact);
            setAnnouncement(exact ? 'Exact times hidden' : 'Exact times shown');
          }}
        >
          {exact ? 'Show relative times' : 'Show exact times'}
          <span className="visuallyHidden"> in {caption}</span>
        </button>
        <span aria-live="polite" className="visuallyHidden">
          {announcement}
        </span>
      </div>
      {children}
    </ExactTimesContext>
  );
}
