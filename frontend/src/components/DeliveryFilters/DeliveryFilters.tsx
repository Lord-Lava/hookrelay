'use client';

import { ListFilter } from 'lucide-react';
import { useState, useSyncExternalStore } from 'react';

import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { controlClass, SelectField, TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';
import { DELIVERY_STATUSES, localDateTimeToUtcIso, utcIsoToLocalDateTime } from '#lib/delivery-filters.ts';
import { deliveryStatusLabel } from '#lib/labels.ts';

import styles from './DeliveryFilters.module.css';

export interface EndpointChoice {
  readonly id: string;
  readonly url: string;
}

export interface DeliveryFiltersProps {
  /** The deliveries page's path; the form is a GET form to it (bookmarkable). */
  readonly path: string;
  readonly limit: number;
  /** The query's values as the page received them (raw, so a refused value is shown again). */
  readonly values: Readonly<Record<'status' | 'endpointId' | 'createdAfter' | 'createdBefore', string>>;
  /** Field errors of the query (no request was made). */
  readonly errors: Readonly<Record<string, string>>;
  /** The project's endpoints (`GET …/endpoints?size=100`), or null above 100: then an ID field (Q-D6). */
  readonly endpoints: readonly EndpointChoice[] | null;
  readonly activeCount: number;
}

const noSubscription = (): (() => void) => () => undefined;

/** The browser's time zone; null on the server and in the hydration render (no mismatch). */
function useTimeZone(): string | null {
  return useSyncExternalStore(
    noSubscription,
    () => Intl.DateTimeFormat().resolvedOptions().timeZone,
    () => null,
  );
}

/** "GMT+5:30" for the hint (design E.16), from the browser. */
function offsetName(timeZone: string): string {
  const part = new Intl.DateTimeFormat('en-GB', { timeZone, timeZoneName: 'shortOffset' }).formatToParts(new Date()).find((entry) => entry.type === 'timeZoneName');
  return part?.value ?? timeZone;
}

interface DateTimeFieldProps {
  readonly id: string;
  /** The UTC instant's query parameter, sent by a hidden field. */
  readonly name: 'createdAfter' | 'createdBefore';
  readonly label: string;
  readonly instant: string;
  readonly error: string | undefined;
  readonly timeZone: string | null;
}

/**
 * A `datetime-local` control for a UTC query value: the visible control has no name; a hidden
 * field sends the UTC ISO instant the browser converts it to. Without JavaScript the hidden field
 * keeps the current value.
 */
function DateTimeField({ id, name, label, instant, error, timeZone }: DateTimeFieldProps) {
  const [local, setLocal] = useState<string | null>(null);
  const shown = local ?? (timeZone === null || instant === '' ? '' : (utcIsoToLocalDateTime(instant, timeZone) ?? ''));
  const sent = local === null || timeZone === null ? instant : local === '' ? '' : (localDateTimeToUtcIso(local, timeZone) ?? '');
  return (
    <div className={styles['field']}>
      <label htmlFor={id} className={styles['label']}>
        {label}
      </label>
      <input
        id={id}
        type="datetime-local"
        step={1}
        className={controlClass}
        value={shown}
        onChange={(event) => setLocal(event.target.value)}
        aria-describedby={error === undefined ? 'delivery-filter-zone' : `delivery-filter-zone ${id}-error`}
        aria-invalid={error === undefined ? undefined : true}
      />
      {error === undefined ? null : (
        <p id={`${id}-error`} className={styles['error']}>
          <span className="visuallyHidden">Error: </span>
          {error}
        </p>
      )}
      <input type="hidden" name={name} value={sent} />
    </div>
  );
}

/**
 * The filters of the deliveries page (docs/FRONTEND_PLAN.md F.6 D and H.1, design E.16 and E.24):
 * a GET form with the six statuses ("Dead-lettered" is the dead-letter view), the endpoint (a
 * choice list of the project's endpoints, or an ID field above 100) and the created range, whose
 * `datetime-local` values the browser converts to UTC ISO instants. The page validates every value
 * before any request; refused values come back as field errors. Below 768 px the filters sit behind
 * a disclosure button that counts the active ones.
 */
export function DeliveryFilters({ path, limit, values, errors, endpoints, activeCount }: DeliveryFiltersProps) {
  const timeZone = useTimeZone();
  const invalid = Object.keys(errors).length > 0;
  const [expanded, setExpanded] = useState(invalid);
  const summary: [string, string][] = [];
  const fieldIds: Readonly<Record<string, string>> = {
    status: 'delivery-filter-status',
    endpointId: 'delivery-filter-endpoint',
    createdAfter: 'delivery-filter-created-after',
    createdBefore: 'delivery-filter-created-before',
  };
  for (const [name, message] of Object.entries(errors)) {
    const id = fieldIds[name];
    if (id !== undefined) {
      summary.push([id, message]);
    }
  }
  const statusOptions = [{ value: '', label: 'All statuses' }, ...DELIVERY_STATUSES.map((status) => ({ value: status, label: deliveryStatusLabel(status).label }))];
  return (
    <section aria-label="Filters" className={styles['filters']}>
      <button
        type="button"
        className={`${button.secondary} ${styles['toggle'] ?? ''}`}
        aria-expanded={expanded}
        aria-controls="delivery-filters"
        onClick={() => setExpanded((current) => !current)}
      >
        <ListFilter className={button.icon} />
        Filters{activeCount > 0 ? ` (${activeCount} active)` : ''}
      </button>
      <form id="delivery-filters" method="get" action={path} className={`${styles['form'] ?? ''} ${expanded ? (styles['expanded'] ?? '') : ''}`}>
        {invalid ? <ErrorSummary result={errors} errors={summary} /> : null}
        <input type="hidden" name="limit" value={String(limit)} />
        <div className={styles['fields']}>
          <SelectField id="delivery-filter-status" name="status" label="Status" options={statusOptions} defaultValue={values.status} error={errors['status']} />
          {endpoints === null ? (
            <TextField
              id="delivery-filter-endpoint"
              name="endpointId"
              label="Endpoint ID"
              hint="This project has more than 100 endpoints; enter one's ID."
              defaultValue={values.endpointId}
              error={errors['endpointId']}
              autoComplete="off"
            />
          ) : (
            <SelectField
              id="delivery-filter-endpoint"
              name="endpointId"
              label="Endpoint"
              options={[{ value: '', label: 'All endpoints' }, ...endpoints.map((endpoint) => ({ value: endpoint.id, label: endpoint.url }))]}
              defaultValue={values.endpointId.toLowerCase()}
              error={errors['endpointId']}
            />
          )}
          <DateTimeField
            id="delivery-filter-created-after"
            name="createdAfter"
            label="Created from"
            instant={values.createdAfter}
            error={errors['createdAfter']}
            timeZone={timeZone}
          />
          <DateTimeField
            id="delivery-filter-created-before"
            name="createdBefore"
            label="Created before"
            instant={values.createdBefore}
            error={errors['createdBefore']}
            timeZone={timeZone}
          />
        </div>
        <p id="delivery-filter-zone" className={styles['hint']}>
          {timeZone === null ? 'Times are in your time zone.' : `Times are in your time zone (${offsetName(timeZone)}).`}
        </p>
        <div className={styles['actions']}>
          <button type="submit" className={button.primary}>
            Apply filters
          </button>
          <Link href={`${path}?${new URLSearchParams({ limit: String(limit) }).toString()}`}>Clear filters</Link>
        </div>
      </form>
    </section>
  );
}
