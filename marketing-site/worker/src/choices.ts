// The design-partner choice and the optional answers in SQL: what holds for an entry, and how it is recorded
// that the person took them back while the entry stays (ADR-042, amendment of step MW.8). Used by the
// withdrawal and the unsubscribe (src/ops.ts) and by the restore (src/restore.ts).
//
// Where the choice stands: a PENDING entry's is in its latest `submitted` consent event, because it takes
// effect at the confirmation; every other entry's is its design_partner_contact column.
//
// A withdrawal is a consent event of its own with the purpose `waitlist` and the channel `email_link`
// (`system` when a restore repeats it). It has the kind of the step whose choice it changes: `submitted` before the
// confirmation, `follow_up_saved` after it. So a confirmation reads the withdrawn choice as it reads any
// other, also in an earlier version of this code after a rollback, and no migration is needed.

/** The id of an entry's latest submission event. */
export const latestSubmitted = (entry: string) =>
  `(SELECT l.id FROM consent_event l WHERE l.entry_id = ${entry} AND l.kind = 'submitted' ORDER BY l.occurred_at DESC, l.id DESC LIMIT 1)`;

/** Whether the design-partner choice stands for the entry `e` (1 or 0). */
export const choiceStands = (e: string) => `CASE WHEN ${e}.status = 'pending'
  THEN EXISTS (SELECT 1 FROM consent_event c WHERE c.id = ${latestSubmitted(`${e}.id`)} AND c.purposes = 'waitlist+design_partner')
  ELSE ${e}.design_partner_contact END`;

/** Whether the entry `e` has optional answers (1 or 0). */
export const hasAnswers = (e: string) => `EXISTS (SELECT 1 FROM follow_up_answer a WHERE a.entry_id = ${e}.id)`;

/**
 * The withdrawal's event for every entry `e` that `where` selects, with the notice and form of its latest
 * submission `s`. Its time is never before that submission's, so it is the later one whatever the clocks say.
 */
export const withdrawalEventSql = (purposes: string, where: string) => `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, occurred_at)
  SELECT e.id, CASE WHEN e.status = 'pending' THEN 'submitted' ELSE 'follow_up_saved' END, s.notice_version, s.notice_sha256, s.form_version, ${purposes}, :channel, max(:now, s.occurred_at)
  FROM waitlist_entry e JOIN consent_event s ON s.id = ${latestSubmitted('e.id')} WHERE ${where}`;
