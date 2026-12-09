'use client';

import { useEffect, useRef } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';

export interface ErrorSummaryProps {
  /** The form's state object: a new failed submission is a new object, which moves focus again. */
  readonly result: object;
  readonly message?: string | undefined;
  /** Field ID to message, in the form's order; each becomes a link to its field. */
  readonly errors: readonly (readonly [fieldId: string, message: string])[];
}

/**
 * The error summary of docs/design/dashboard.md section D.9: "There is a problem", a link to each
 * invalid field, focused after a failed submission (focus moving announces it, so there is no
 * `role="alert"`).
 */
export function ErrorSummary({ result, message, errors }: ErrorSummaryProps) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    ref.current?.focus();
  }, [result]);
  return (
    <Banner tone="danger" title="There is a problem" focusable ref={ref}>
      {message === undefined || (errors.length > 0 && message === 'Check the highlighted fields.') ? null : <p>{message}</p>}
      {errors.length === 0 ? null : (
        <ul>
          {errors.map(([fieldId, text]) => (
            <li key={fieldId}>
              <a href={`#${fieldId}`}>{text}</a>
            </li>
          ))}
        </ul>
      )}
    </Banner>
  );
}
