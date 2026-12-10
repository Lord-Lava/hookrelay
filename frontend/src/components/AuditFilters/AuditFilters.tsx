import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { SelectField, TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';

import styles from './AuditFilters.module.css';

export interface ProjectChoice {
  readonly id: string;
  /** The project's name with its environment ("checkout-api (Production)"). */
  readonly label: string;
}

export interface AuditFiltersProps {
  /** The audit page's path; the form is a GET form to it (bookmarkable). */
  readonly path: string;
  readonly limit: number;
  /** The query's `projectId` as the page received it (raw, so a refused value is shown again). */
  readonly projectId: string;
  /** Field errors of the query (no request was made). */
  readonly errors: Readonly<Record<string, string>>;
  /** The organization's projects (`GET …/projects`, decision Q-D6), or null above 100: then an ID field. */
  readonly projects: readonly ProjectChoice[] | null;
}

const FIELD_ID = 'audit-filter-project';

/**
 * The audit log's project filter (docs/FRONTEND_PLAN.md F.7 H, design E.19): a GET form with
 * "All projects" and the organization's projects. The page validates the value before any
 * request; a refused value comes back as a field error, shown in the error summary.
 */
export function AuditFilters({ path, limit, projectId, errors, projects }: AuditFiltersProps) {
  const error = errors['projectId'];
  const invalid = Object.keys(errors).length > 0;
  return (
    <form method="get" action={path} className={styles['filters']} aria-label="Filter the audit log">
      {invalid ? <ErrorSummary result={errors} errors={error === undefined ? [] : [[FIELD_ID, error]]} message="Check the highlighted fields." /> : null}
      <input type="hidden" name="limit" value={String(limit)} />
      <div className={styles['row']}>
        {projects === null ? (
          <TextField
            id={FIELD_ID}
            name="projectId"
            label="Project ID"
            hint="This organization has more than 100 projects; enter one's ID, or leave it empty for all."
            defaultValue={projectId}
            error={error}
            autoComplete="off"
            spellCheck={false}
          />
        ) : (
          <SelectField
            id={FIELD_ID}
            name="projectId"
            label="Project"
            options={[{ value: '', label: 'All projects' }, ...projects.map((project) => ({ value: project.id, label: project.label }))]}
            defaultValue={projectId.toLowerCase()}
            error={error}
          />
        )}
        <div className={styles['actions']}>
          <button type="submit" className={button.secondary}>
            Apply
          </button>
          {projectId === '' ? null : <Link href={`${path}?${new URLSearchParams({ limit: String(limit) }).toString()}`}>All projects</Link>}
        </div>
      </div>
    </form>
  );
}
