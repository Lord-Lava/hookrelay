package com.hookrelay.notification.repository;

import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.domain.EmailMessageState;
import com.hookrelay.notification.domain.EmailSubjectType;
import com.hookrelay.notification.domain.FailureReason;
import com.hookrelay.security.EmailContentCipher.EncryptedContent;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Persistence of the email outbox {@code email_messages} ({@code docs/EMAIL_PLAN.md} Sections 6.1
 * and 7; decisions D-E07, D-E10, D-E30). Rows are claimed fleet-wide: the dispatch loop works for
 * every tenant, so the loop's statements carry no tenant predicate, while the statements a tenant's
 * request causes (cancellation, the delivery status) are scoped by the authorized organization.
 *
 * <p>State machine. Every statement names its source states in its {@code WHERE} clause, so a
 * terminal row matches none of them; every write after a claim is fenced on the row's state, lease
 * owner and attempt number. No statement writes {@code expires_at} except the insert (R4), and
 * every statement that could move a row back to waiting fails it instead when {@code expires_at}
 * has passed, so {@code ck_email_expiry} cannot be violated (review H1). A statement that makes a
 * row terminal wipes its content and token hash (R8) and the address of a deleted recipient user
 * (Section 14.2).
 *
 * <p>Time. Every statement compares with the bound application time {@code :now} (D-E30). The claim
 * runs in a transaction of its own; every other statement joins the caller's transaction, if any.
 */
@Repository
public class EmailMessageRepository {

  /** Most rows one recovery or expiry statement handles. */
  public static final int MAX_HOUSEKEEPING_BATCH = 200;

  /** Most rows one claim takes. */
  public static final int MAX_CLAIM_BATCH = 20;

  /**
   * The monthly budget's window (decision D-E45 as changed by the maintainer on 2026-12-12): the 31
   * days before now, rolling. Any calendar month or billing cycle of the provider lies within 31
   * days, so the budget never allows more in one of them. Retention keeps SENT rows longer than
   * this ({@code RetentionStore.SENT_EMAIL_MIN_AGE}), so it never deletes a row the budget counts.
   */
  public static final Duration MONTHLY_WINDOW = Duration.ofDays(31);

  /** Queue counts saturate above this value. */
  public static final int QUEUE_COUNT_CAP = 100_000;

  /**
   * The advisory-lock key that serializes the budget check and claim fleet-wide: the first eight
   * bytes of the SHA-256 of {@code hookrelay.notification.email.budget}, the derivation of {@code
   * InvitationAddressLock}. A collision with an address key only serializes the two.
   */
  public static final long BUDGET_LOCK_KEY = lockKey("hookrelay.notification.email.budget");

  private static final String INSERT_COLUMNS =
      """
      INSERT INTO email_messages (id, kind, template_version, organization_id, recipient_user_id,
          recipient_address, subject_type, subject_id, subject_fingerprint, dedupe_key, priority,
          state, content_ciphertext, content_nonce, content_key_version, available_at, expires_at,
          last_error_code, request_id, created_at, terminal_at)
      """;

  private static final String INSERT_PENDING =
      INSERT_COLUMNS
          + """
          VALUES (:id, :kind, :templateVersion, :organizationId, :recipientUserId,
              :recipientAddress, :subjectType, :subjectId, :subjectFingerprint, :dedupeKey,
              :priority, 'PENDING', :ciphertext, :nonce, :keyVersion, :availableAt, :expiresAt,
              NULL, :requestId, :createdAt, NULL)
          """;

  /**
   * Enqueued while email is disabled: terminal at once, without content, token hash or address
   * (review L2: nothing was or will be sent, so the address is not kept for support either).
   */
  private static final String INSERT_CANCELLED =
      INSERT_COLUMNS
          + """
          VALUES (:id, :kind, :templateVersion, :organizationId, :recipientUserId,
              NULL, :subjectType, :subjectId, NULL, :dedupeKey, :priority,
              'CANCELLED', NULL, NULL, NULL, :availableAt, :expiresAt, :reason, :requestId,
              :createdAt, :createdAt)
          """;

  /** The code of a SENT row whose provider answer carried no message ID (review L2). */
  public static final String PROVIDER_ID_MISSING = "PROVIDER_ID_MISSING";

  private static final String ON_CONFLICT_DO_NOTHING = " ON CONFLICT (dedupe_key) DO NOTHING";

  /**
   * The address of a recipient user who has been deleted, and of a row the erasure found sending
   * ({@code erasure_pending}, review L3), is erased at every terminal transition.
   */
  private static final String ERASED_ADDRESS_WHEN_TERMINAL =
      """
      CASE WHEN m.erasure_pending
                OR EXISTS (SELECT 1 FROM users u WHERE u.id = m.recipient_user_id
                           AND u.status = 'DELETED')
           THEN NULL ELSE m.recipient_address END
      """;

  /** The columns every terminal transition writes (rule 1 of Section 7.1). */
  private static final String TERMINAL_SET =
      """
      last_error_code = :code, terminal_at = :now, locked_by = NULL, locked_until = NULL,
      content_ciphertext = NULL, content_nonce = NULL, content_key_version = NULL,
      subject_fingerprint = NULL, erasure_pending = false, recipient_address =
      """
          + ERASED_ADDRESS_WHEN_TERMINAL;

  /**
   * Back to waiting, or {@code FAILED EXPIRED} when the row's fixed deadline is not after the time
   * it would be due again (rule 2 of Section 7.1): one CASE per column, so no batch can abort on
   * {@code ck_email_expiry}. {@code :availableAt} NULL keeps the row's due time (a release
   * unchanged).
   */
  private static final String WAITING_OR_EXPIRED_SET =
      """
      state = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN 'FAILED' ELSE 'RETRY_SCHEDULED' END,
      available_at = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN m.available_at
              ELSE COALESCE(CAST(:availableAt AS timestamptz), m.available_at) END,
      retry_step = m.retry_step + :retryIncrement,
      outcome_unknown = m.outcome_unknown OR CAST(:outcomeUnknown AS boolean),
      attempts = m.attempts - :attemptRestore,
      last_error_code = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN 'EXPIRED' ELSE :code END,
      locked_by = NULL, locked_until = NULL,
      terminal_at = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN CAST(:now AS timestamptz) ELSE NULL END,
      content_ciphertext = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN NULL ELSE m.content_ciphertext END,
      content_nonce = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN NULL ELSE m.content_nonce END,
      content_key_version = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN NULL ELSE m.content_key_version END,
      subject_fingerprint = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN NULL ELSE m.subject_fingerprint END,
      erasure_pending = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN false ELSE m.erasure_pending END,
      recipient_address = CASE WHEN m.expires_at <= GREATEST(:now,
                   COALESCE(CAST(:availableAt AS timestamptz), m.available_at))
              THEN
      """
          + ERASED_ADDRESS_WHEN_TERMINAL
          + """
              ELSE m.recipient_address END
          """;

  /** Fenced on the claim: a row another owner took, or that changed since, is left untouched. */
  private static final String FENCE =
      " WHERE m.id = :id AND m.state = 'SENDING' AND m.locked_by = :owner"
          + " AND m.attempts = :attempts";

  /**
   * {@code :code} is null, or {@code PROVIDER_ID_MISSING} when the provider's answer carried no ID
   * (review L2): a SENT row never keeps the code of an earlier attempt.
   */
  private static final String MARK_SENT =
      "UPDATE email_messages AS m SET state = 'SENT', sent_at = :now, provider = :provider,"
          + " provider_message_id = :providerMessageId, "
          + TERMINAL_SET
          + FENCE;

  /**
   * Fails a claimed row; {@code :attemptRestore} gives the claim's attempt back when no request was
   * made ({@code attempts} counts provider requests); {@code :outcomeUnknown} sets the flag, which
   * no statement ever clears (core final review R3-1).
   */
  private static final String FAIL_CLAIMED =
      "UPDATE email_messages AS m SET state = 'FAILED', provider = :provider,"
          + " attempts = m.attempts - :attemptRestore,"
          + " outcome_unknown = m.outcome_unknown OR CAST(:outcomeUnknown AS boolean), "
          + TERMINAL_SET
          + FENCE;

  /**
   * Cancels a claimed row; the policy refused it before any request, so the attempt is given back.
   */
  private static final String CANCEL_CLAIMED =
      "UPDATE email_messages AS m SET state = 'CANCELLED', attempts = m.attempts - 1, "
          + TERMINAL_SET
          + FENCE;

  private static final String RETRY_OR_RELEASE =
      "UPDATE email_messages AS m SET " + WAITING_OR_EXPIRED_SET + FENCE + " RETURNING m.state";

  /**
   * Expired leases (a crash, or a lost database after a send): back to waiting, due at once, with
   * {@code LEASE_EXPIRED}, or failed when expired. The crashed attempt stays counted in {@code
   * attempts} (a request may have been sent) and is a counted failure ({@code retry_step + 1}), so
   * a message that crashes its worker every time meets the safety stop (review L5; {@link
   * #FAIL_EXHAUSTED_LEASES} runs first).
   */
  private static final String RECOVER_EXPIRED_LEASES =
      """
      WITH expired AS MATERIALIZED (
          SELECT id FROM email_messages
          WHERE state = 'SENDING' AND locked_until <= :now
          ORDER BY locked_until
          LIMIT :limit
          FOR UPDATE SKIP LOCKED
      )
      UPDATE email_messages AS m SET
      """
          + WAITING_OR_EXPIRED_SET
          + """
          WHERE m.id = ANY (ARRAY(SELECT e.id FROM expired e))
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  /**
   * Expired leases whose crashed attempt is the counted failure that reaches the safety stop {@code
   * retry.max-attempts}, and whose deadline has not passed (recovery fails those {@code EXPIRED}):
   * failed {@code MAX_ATTEMPTS}, content wiped.
   */
  private static final String FAIL_EXHAUSTED_LEASES =
      """
      WITH exhausted AS MATERIALIZED (
          SELECT id FROM email_messages
          WHERE state = 'SENDING' AND locked_until <= :now AND expires_at > :now
            AND retry_step + 1 >= :maxCountedFailures
          ORDER BY locked_until
          LIMIT :limit
          FOR UPDATE SKIP LOCKED
      )
      UPDATE email_messages AS m SET state = 'FAILED', retry_step = m.retry_step + 1,
          outcome_unknown = true,
      """
          + TERMINAL_SET
          + """
          WHERE m.id = ANY (ARRAY(SELECT x.id FROM exhausted x))
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  /**
   * Overdue rows: waiting rows past their deadline, and sending rows past it whose lease expired
   * too, so a row whose recovery is skipped still terminates. This is how held messages end when a
   * hold outlasts their deadline (Section 7.2, step 2).
   */
  private static final String EXPIRE_OVERDUE =
      """
      WITH overdue AS MATERIALIZED (
          SELECT id FROM email_messages
          WHERE expires_at <= :now
            AND (state IN ('PENDING', 'RETRY_SCHEDULED')
                 OR (state = 'SENDING' AND locked_until <= :now))
          ORDER BY expires_at
          LIMIT :limit
          FOR UPDATE SKIP LOCKED
      )
      UPDATE email_messages AS m SET state = 'FAILED',
          outcome_unknown = m.outcome_unknown OR m.state = 'SENDING',
      """
          + TERMINAL_SET
          + """
          WHERE m.id = ANY (ARRAY(SELECT o.id FROM overdue o))
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  private static final String LOCK_BUDGET = "SELECT pg_advisory_xact_lock(:key)";

  /**
   * A FAILED or CANCELLED row the budget counts (decision 54, D-E71 as clarified on 2026-12-13):
   * one of its provider requests may have been accepted without an answer saying so ({@code
   * outcome_unknown}: a crash or a lost database before the outcome write, a response timeout, a
   * total-deadline abort, a connection lost after it was set up or an unexpected failure after the
   * request). The flag is set-only: no later answer clears it, because a rate limit, a concurrent
   * request, a refusal, a quota or an authentication answer says nothing about that earlier
   * request, and a SENT row counts anyway (core final review R3-1). Rows whose answers were all
   * definitive were never sent and do not count. Counted at the terminal time, the closest time the
   * row records. {@code RetentionStore} keeps these rows as long as SENT ones, and the partial
   * index {@code idx_email_messages_outcome_unknown} of V36 has this same predicate (both are
   * tested).
   */
  public static final String BUDGET_COUNTED_UNSENT =
      "state IN ('FAILED', 'CANCELLED') AND outcome_unknown";

  /**
   * A waiting row the budget reserves, as it reserves a SENDING row (core final re-check 1): one of
   * its requests may have been accepted ({@code outcome_unknown}) and it waits for a retry. When it
   * ends it leaves this predicate for {@link #BUDGET_COUNTED_UNSENT} or SENT, and when it is
   * claimed again it is a SENDING row, so a query counts it once. Its retry needs no free unit: the
   * claim takes these rows first, without a budget check, because claiming one only moves its
   * reservation (core final review), so reservations that fill the budget never stall their own
   * retries. The partial index {@code idx_email_messages_waiting_outcome_unknown} of V36 has this
   * same predicate (tested) and the claim's order.
   */
  public static final String BUDGET_RESERVED_WAITING =
      "state IN ('PENDING', 'RETRY_SCHEDULED') AND outcome_unknown";

  /**
   * The budget already used: SENT rows of the current UTC day and of the rolling window {@link
   * #MONTHLY_WINDOW} and the terminal rows of {@link #BUDGET_COUNTED_UNSENT} in them, plus the
   * reserved rows: every SENDING row (an in-flight reservation; a crashed one stays reserved until
   * recovery, never under-counted) and every waiting row of {@link #BUDGET_RESERVED_WAITING}.
   */
  private static final String BUDGET_USE =
      """
      SELECT
          (SELECT count(*) FROM email_messages WHERE state = 'SENT' AND sent_at >= :dayStart)
          + (SELECT count(*) FROM email_messages
              WHERE %1$s AND terminal_at >= :dayStart) AS sent_today,
          (SELECT count(*) FROM email_messages WHERE state = 'SENT' AND sent_at > :windowStart)
          + (SELECT count(*) FROM email_messages
              WHERE %1$s AND terminal_at > :windowStart) AS sent_in_window,
          (SELECT count(*) FROM email_messages WHERE state = 'SENDING')
          + (SELECT count(*) FROM email_messages WHERE %2$s) AS reserved
      """
          .formatted(BUDGET_COUNTED_UNSENT, BUDGET_RESERVED_WAITING);

  /**
   * The claim: due waiting rows by priority and then due order (D-E46), except a row whose erasure
   * is pending (review L3; the tick's housekeeping cancels it). The MATERIALIZED CTE runs the
   * {@code LIMIT ... FOR UPDATE SKIP LOCKED} scan of {@code idx_email_messages_due} once, before
   * the UPDATE finds the rows by primary key (the {@code OutboxStore} idiom). It has no {@code
   * expires_at} predicate, which would steer the planner to {@code idx_email_messages_open_expiry}
   * and a sort (D-E63): the tick's expiry statement runs once at the start of the tick, so a
   * claimed row may have passed its deadline since; the loop checks it right before the request and
   * fails such a row instead of sending it (R4).
   */
  private static final String CLAIM =
      """
      WITH candidate AS MATERIALIZED (
          SELECT id FROM email_messages
          WHERE state IN ('PENDING', 'RETRY_SCHEDULED') AND available_at <= :now
            AND NOT erasure_pending AND %s
          ORDER BY priority, available_at, created_at
          LIMIT :limit
          FOR UPDATE SKIP LOCKED
      )
      UPDATE email_messages AS m
      SET state = 'SENDING', locked_by = :owner, locked_until = :lockedUntil,
          attempts = m.attempts + 1
      WHERE m.id = ANY (ARRAY(SELECT c.id FROM candidate c))
      RETURNING m.id, m.kind, m.organization_id, m.recipient_user_id, m.recipient_address,
          m.subject_id, m.subject_fingerprint, m.priority, m.content_ciphertext, m.content_nonce,
          m.content_key_version, m.attempts, m.retry_step, m.available_at, m.expires_at,
          m.created_at, m.locked_until, m.request_id
      """;

  /**
   * The claim's first part: due rows whose unit is already reserved ({@link
   * #BUDGET_RESERVED_WAITING}), walking {@code idx_email_messages_waiting_outcome_unknown} in the
   * same order. Claiming one moves its reservation to SENDING, so it needs no free unit (core final
   * review).
   */
  private static final String CLAIM_RESERVED = CLAIM.formatted("outcome_unknown");

  /** The claim's second part: every other due row, which needs a free unit of the budget. */
  private static final String CLAIM_UNRESERVED = CLAIM.formatted("NOT outcome_unknown");

  /** Transactional cancellation of a subject's waiting rows (Section 8.4, R7). */
  private static final String CANCEL_WAITING_FOR_SUBJECTS =
      """
      UPDATE email_messages AS m SET state = 'CANCELLED',
      """
          + TERMINAL_SET
          + """
          WHERE m.organization_id = :organizationId AND m.subject_type = :subjectType
            AND m.subject_id = ANY (:subjectIds) AND m.state IN ('PENDING', 'RETRY_SCHEDULED')
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  /**
   * Transactional cancellation of a former member's waiting mails of an organization (features
   * review M2): the user was removed or left. The deactivation notice is kept, as the send-time
   * check keeps it (features re-review N2).
   */
  private static final String CANCEL_WAITING_FOR_RECIPIENT =
      """
      UPDATE email_messages AS m SET state = 'CANCELLED',
      """
          + TERMINAL_SET
          + """
          WHERE m.organization_id = :organizationId AND m.recipient_user_id = :userId
            AND m.kind <> 'ORGANIZATION_DEACTIVATED'
            AND m.state IN ('PENDING', 'RETRY_SCHEDULED')
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  /**
   * The newest invitation email of each invitation, scoped by the authorized organization (review
   * M7). {@code updated_at} is the terminal time, or the creation time while it waits or sends.
   */
  private static final String INVITATION_DELIVERY_STATES =
      """
      SELECT DISTINCT ON (subject_id) subject_id, state,
          COALESCE(terminal_at, created_at) AS updated_at
      FROM email_messages
      WHERE organization_id = :organizationId AND subject_type = 'INVITATION'
        AND kind = 'INVITATION' AND subject_id = ANY (:subjectIds)
      ORDER BY subject_id, created_at DESC
      """;

  /**
   * The recipient load of an address (Section 15, R6): the invitation-kind rows to it that were
   * sent inside the trailing window, or are waiting or sending and due; a reminder scheduled for
   * later is not counted until it is due. {@code freed_*} is when the first counted row stops
   * counting: a sent row at {@code sent_at + window}, a due row not before {@code now + window}.
   */
  private static final String RECIPIENT_LOAD =
      """
      SELECT count(*) FILTER (WHERE organization_id = :organizationId) AS in_organization,
          count(*) AS everywhere,
          min(CASE WHEN state = 'SENT' THEN sent_at ELSE CAST(:now AS timestamptz) END)
              FILTER (WHERE organization_id = :organizationId) AS oldest_in_organization,
          min(CASE WHEN state = 'SENT' THEN sent_at ELSE CAST(:now AS timestamptz) END)
              AS oldest_everywhere
      FROM email_messages
      WHERE subject_type = 'INVITATION' AND recipient_address = :address
        AND id IS DISTINCT FROM CAST(:excluded AS uuid)
        AND ((state = 'SENT' AND sent_at > :windowStart)
             OR (state IN ('PENDING', 'RETRY_SCHEDULED', 'SENDING') AND available_at <= :now))
      """;

  /**
   * The security cap of Section 15: the organization's security-kind rows other than signing-secret
   * rotations created since {@code :since}, saturating at {@code :cap}
   * (idx_email_messages_org_created); no lock. Rotations are capped per recipient instead (decision
   * D-E69), so a burst of them never uses up this bucket.
   */
  private static final String SECURITY_LOAD =
      """
      SELECT count(*) FROM (SELECT 1 FROM email_messages
          WHERE organization_id = :organizationId AND subject_type <> 'INVITATION'
            AND kind <> 'ENDPOINT_SIGNING_SECRET_ROTATED'
            AND created_at > :since
          LIMIT :cap) recent
      """;

  /**
   * The rotation cap of Section 15 (decision D-E69 as amended, 2026-12-13): of {@code :recipients},
   * those who already have {@code :cap} signing-secret rotation rows of the organization created
   * since {@code :since} (idx_email_messages_org_created); no lock.
   */
  private static final String ROTATION_RECIPIENTS_AT_CAP =
      """
      SELECT recipient_user_id FROM email_messages
      WHERE organization_id = :organizationId AND kind = 'ENDPOINT_SIGNING_SECRET_ROTATED'
        AND created_at > :since AND recipient_user_id = ANY (:recipients)
      GROUP BY recipient_user_id
      HAVING count(*) >= :cap
      """;

  /**
   * Erasure step 1 of Section 14.2: the deleted user's waiting rows except the deletion notice,
   * and, for a confirmed address, the waiting invitation rows to it, cancelled and wiped.
   */
  private static final String ERASE_CANCEL_WAITING =
      """
      UPDATE email_messages AS m SET state = 'CANCELLED',
      """
          + TERMINAL_SET
          + """
          WHERE m.state IN ('PENDING', 'RETRY_SCHEDULED')
            AND ((m.recipient_user_id = :userId AND m.kind <> 'ACCOUNT_DELETION_REQUESTED')
                 OR (m.subject_type = 'INVITATION' AND m.recipient_address = :address))
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  /**
   * Erasure step 0 (review L3, core re-review N2): every non-terminal row the erasure takes is
   * marked first, in the erasure's transaction, which so holds its row lock. A row a worker is
   * sending keeps the mark through its fenced write (the write waits for the lock), so its terminal
   * transition clears the address and a row back to waiting is cancelled instead of claimed ({@link
   * #COMPLETE_PENDING_ERASURES}); no row can go from sending to waiting between this statement and
   * the cancellation of step 1 unmarked.
   */
  private static final String ERASE_MARK =
      """
      UPDATE email_messages AS m SET erasure_pending = true
      WHERE m.state IN ('PENDING', 'RETRY_SCHEDULED', 'SENDING')
        AND ((m.recipient_user_id = :userId AND m.kind <> 'ACCOUNT_DELETION_REQUESTED')
             OR (m.subject_type = 'INVITATION' AND m.recipient_address = :address))
      RETURNING m.state
      """;

  /**
   * The rest of the erasure of rows that were sending during it and went back to waiting: cancelled
   * {@code RECIPIENT_DELETED}, wiped, their address cleared.
   */
  private static final String COMPLETE_PENDING_ERASURES =
      """
      WITH pending AS MATERIALIZED (
          SELECT id FROM email_messages
          WHERE erasure_pending AND state IN ('PENDING', 'RETRY_SCHEDULED')
          LIMIT :limit
          FOR UPDATE SKIP LOCKED
      )
      UPDATE email_messages AS m SET state = 'CANCELLED',
      """
          + TERMINAL_SET
          + """
          WHERE m.id = ANY (ARRAY(SELECT p.id FROM pending p))
          RETURNING m.id, m.kind, m.state, m.last_error_code
          """;

  /**
   * Erasure step 2 of Section 14.2: the address of the deleted user's terminal rows, and of the
   * terminal invitation rows to a confirmed address (their recipient user is NULL).
   */
  private static final String ERASE_TERMINAL_ADDRESSES =
      """
      UPDATE email_messages SET recipient_address = NULL
      WHERE state IN ('SENT', 'FAILED', 'CANCELLED') AND recipient_address IS NOT NULL
        AND (recipient_user_id = :userId
             OR (subject_type = 'INVITATION' AND recipient_address = :address))
      """;

  /**
   * Saturating counts of the queue and the oldest due waiting row. {@code pending} counts due rows
   * only: a reminder scheduled for later is not backlog until it is due.
   */
  private static final String QUEUE_SAMPLE =
      """
      SELECT
          (SELECT count(*) FROM (SELECT 1 FROM email_messages
              WHERE state = 'PENDING' AND available_at <= :now LIMIT :cap) p) AS pending,
          (SELECT count(*) FROM (SELECT 1 FROM email_messages
              WHERE state = 'RETRY_SCHEDULED' LIMIT :cap) r) AS retry_scheduled,
          (SELECT count(*) FROM (SELECT 1 FROM email_messages
              WHERE state = 'SENDING' LIMIT :cap) s) AS sending,
          (SELECT min(available_at) FROM email_messages
              WHERE state IN ('PENDING', 'RETRY_SCHEDULED') AND available_at <= :now) AS oldest_due
      """;

  private final NamedParameterJdbcTemplate jdbc;
  private final TransactionTemplate claimTransaction;

  public EmailMessageRepository(
      NamedParameterJdbcTemplate jdbc, TransactionTemplate transactionTemplate) {
    this.jdbc = jdbc;
    // The claim always commits on its own, also when a caller has a transaction open.
    claimTransaction = new TransactionTemplate(transactionTemplate.getTransactionManager());
    claimTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * The claim statements exactly as {@link #claim} issues them (for the plan test): the reserved
   * retries' with {@code reserved}, the other rows' without.
   */
  static String claimStatement(boolean reserved) {
    return reserved ? CLAIM_RESERVED : CLAIM_UNRESERVED;
  }

  /** The budget statement exactly as {@link #budgetUse} issues it (for the plan test). */
  static String budgetUseStatement() {
    return BUDGET_USE;
  }

  // ==================== ENQUEUE AND CANCELLATION ====================

  /**
   * Inserts a waiting message, in the caller's transaction.
   *
   * @throws org.springframework.dao.DuplicateKeyException when its dedupe key exists
   */
  public void insertPending(NewEmailMessage message) {
    jdbc.update(INSERT_PENDING, pending(message));
  }

  /**
   * Inserts a waiting message unless its dedupe key exists, in the caller's transaction.
   *
   * @return whether a row was inserted
   */
  public boolean insertPendingIfAbsent(NewEmailMessage message) {
    return jdbc.update(INSERT_PENDING + ON_CONFLICT_DO_NOTHING, pending(message)) == 1;
  }

  /**
   * Inserts a message that is cancelled at once (email disabled), without content or address,
   * unless its dedupe key exists.
   *
   * @return whether a row was inserted
   */
  public boolean insertCancelledIfAbsent(NewEmailMessage message, CancelReason reason) {
    MapSqlParameterSource parameters = common(message).addValue("reason", reason.name());
    return jdbc.update(INSERT_CANCELLED + ON_CONFLICT_DO_NOTHING, parameters) == 1;
  }

  /**
   * Cancels the waiting messages of {@code subjectIds} of {@code subjectType} in the organization,
   * in the caller's transaction. A sending row is left to its worker (the send-time check is the
   * backstop).
   *
   * @return the cancelled rows
   */
  public List<Transition> cancelWaitingForSubjects(
      UUID organizationId,
      EmailSubjectType subjectType,
      Collection<UUID> subjectIds,
      CancelReason reason,
      Instant now) {
    Objects.requireNonNull(organizationId, "organizationId");
    if (subjectIds.isEmpty()) {
      return List.of();
    }
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("organizationId", organizationId)
            .addValue("subjectType", subjectType.name())
            .addValue("subjectIds", new SqlArrayValue("uuid", subjectIds.toArray()))
            .addValue("code", reason.name())
            .addValue("now", Timestamp.from(now));
    return jdbc.query(CANCEL_WAITING_FOR_SUBJECTS, parameters, EmailMessageRepository::transition);
  }

  /**
   * Cancels {@code userId}'s waiting messages of the organization, in the caller's transaction. A
   * sending row is left to its worker (the send-time check is the backstop).
   *
   * @return the cancelled rows
   */
  public List<Transition> cancelWaitingForRecipient(
      UUID organizationId, UUID userId, CancelReason reason, Instant now) {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(userId, "userId");
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("organizationId", organizationId)
            .addValue("userId", userId)
            .addValue("code", reason.name())
            .addValue("now", Timestamp.from(now));
    return jdbc.query(CANCEL_WAITING_FOR_RECIPIENT, parameters, EmailMessageRepository::transition);
  }

  /**
   * How many security-kind messages other than signing-secret rotations the organization had
   * created after {@code since}, at most {@code cap} (the security cap of Section 15; a plain read,
   * approximate under concurrency).
   */
  public int securityLoad(UUID organizationId, Instant since, int cap) {
    Objects.requireNonNull(organizationId, "organizationId");
    Integer count =
        jdbc.queryForObject(
            SECURITY_LOAD,
            new MapSqlParameterSource()
                .addValue("organizationId", organizationId)
                .addValue("since", Timestamp.from(since))
                .addValue("cap", cap),
            Integer.class);
    return count == null ? 0 : count;
  }

  /**
   * Of {@code recipients}, those who already had {@code cap} signing-secret rotation messages of
   * the organization created after {@code since} (the per-recipient rotation cap of Section 15,
   * D-E69; a plain read, approximate under concurrency).
   */
  public Set<UUID> rotationRecipientsAtCap(
      UUID organizationId, Instant since, Collection<UUID> recipients, int cap) {
    Objects.requireNonNull(organizationId, "organizationId");
    if (recipients.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(
        jdbc.queryForList(
            ROTATION_RECIPIENTS_AT_CAP,
            new MapSqlParameterSource()
                .addValue("organizationId", organizationId)
                .addValue("since", Timestamp.from(since))
                .addValue("recipients", new SqlArrayValue("uuid", recipients.toArray()))
                .addValue("cap", cap),
            UUID.class));
  }

  /**
   * Erases a deleted user's address from the queue (Section 14.2): cancels the user's waiting rows
   * except the deletion notice and, with {@code confirmedAddress}, the waiting invitation rows to
   * it ({@code RECIPIENT_DELETED}, content and fingerprint wiped), then clears the address of every
   * terminal row of the user and, with the address, of every terminal invitation row to it.
   *
   * @param confirmedAddress the live-confirmed normalized address, or null
   * @return the cancelled rows and how many terminal rows lost their address
   */
  public Erasure eraseForDeletedUser(UUID userId, String confirmedAddress, Instant now) {
    Objects.requireNonNull(userId, "userId");
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("userId", userId)
            .addValue("address", confirmedAddress, Types.VARCHAR)
            .addValue("code", CancelReason.RECIPIENT_DELETED.name())
            .addValue("now", Timestamp.from(now));
    // Mark first, then cancel what waits (core re-review N2)
    int deferred =
        (int)
            jdbc.query(ERASE_MARK, parameters, (rs, row) -> rs.getString("state")).stream()
                .filter("SENDING"::equals)
                .count();
    List<Transition> cancelled =
        jdbc.query(ERASE_CANCEL_WAITING, parameters, EmailMessageRepository::transition);
    int erased = jdbc.update(ERASE_TERMINAL_ADDRESSES, parameters);
    return new Erasure(cancelled, erased, deferred);
  }

  /**
   * Completes the erasure of up to {@code limit} rows that were sending when it ran and have gone
   * back to waiting: cancelled {@code RECIPIENT_DELETED} (review L3).
   */
  public List<Transition> completePendingErasures(Instant now, int limit) {
    checkHousekeeping(limit);
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("now", Timestamp.from(now))
            .addValue("code", CancelReason.RECIPIENT_DELETED.name())
            .addValue("limit", limit);
    return jdbc.query(COMPLETE_PENDING_ERASURES, parameters, EmailMessageRepository::transition);
  }

  /**
   * The state of the newest {@code INVITATION} message of each of {@code invitationIds} in the
   * organization; invitations without one are absent from the map.
   */
  public Map<UUID, DeliveryState> invitationDeliveryStates(
      UUID organizationId, Collection<UUID> invitationIds) {
    Objects.requireNonNull(organizationId, "organizationId");
    Map<UUID, DeliveryState> states = new HashMap<>();
    if (invitationIds.isEmpty()) {
      return states;
    }
    jdbc.query(
        INVITATION_DELIVERY_STATES,
        new MapSqlParameterSource()
            .addValue("organizationId", organizationId)
            .addValue("subjectIds", new SqlArrayValue("uuid", invitationIds.toArray())),
        rs -> {
          states.put(
              rs.getObject("subject_id", UUID.class),
              new DeliveryState(
                  EmailMessageState.valueOf(rs.getString("state")),
                  rs.getTimestamp("updated_at").toInstant()));
        });
    return states;
  }

  // ==================== THE DISPATCH LOOP ====================

  /**
   * Handles up to {@code limit} sending rows whose lease expired, counting the crashed attempt as a
   * failure: those that reach {@code maxCountedFailures} fail {@code MAX_ATTEMPTS}; the others
   * return to waiting (due at once) or, past their deadline, fail {@code EXPIRED}.
   *
   * @param maxCountedFailures {@code retry.max-attempts}
   */
  public List<Transition> recoverExpiredLeases(Instant now, int limit, int maxCountedFailures) {
    checkHousekeeping(limit);
    if (maxCountedFailures < 1) {
      throw new IllegalArgumentException("maxCountedFailures must be at least 1");
    }
    List<Transition> exhausted =
        jdbc.query(
            FAIL_EXHAUSTED_LEASES,
            new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("code", FailureReason.MAX_ATTEMPTS.name())
                .addValue("maxCountedFailures", maxCountedFailures)
                .addValue("limit", limit),
            EmailMessageRepository::transition);
    MapSqlParameterSource parameters =
        waitingOrExpired(new MapSqlParameterSource(), now, now, true, false, "LEASE_EXPIRED", true)
            .addValue("limit", limit);
    List<Transition> recovered =
        jdbc.query(RECOVER_EXPIRED_LEASES, parameters, EmailMessageRepository::transition);
    if (exhausted.isEmpty()) {
      return recovered;
    }
    List<Transition> all = new ArrayList<>(exhausted);
    all.addAll(recovered);
    return all;
  }

  /** Fails up to {@code limit} overdue rows as {@code EXPIRED}. */
  public List<Transition> expireOverdue(Instant now, int limit) {
    checkHousekeeping(limit);
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("now", Timestamp.from(now))
            .addValue("code", FailureReason.EXPIRED.name())
            .addValue("limit", limit);
    return jdbc.query(EXPIRE_OVERDUE, parameters, EmailMessageRepository::transition);
  }

  /**
   * Under the fleet-wide budget lock, in a transaction of its own that commits before this method
   * returns: counts the budget used in the current UTC day and the rolling 31-day window, then
   * claims for {@code owner}, leased until {@code now + lease}, each with {@code attempts + 1}:
   * first the due rows whose unit is already reserved (a retry whose earlier request may have been
   * accepted), up to {@code batch}, without a budget check, because claiming one only moves its
   * reservation; then at most {@code min(batch - those, daily remaining, monthly remaining)} other
   * due rows. With the budget used up only the reserved retries are claimed, so a burst of timeouts
   * that fills the budget with reservations never stalls their own retries; the other rows are
   * held, untouched (Section 7.5, core final review).
   *
   * @param dailyLimit emails per UTC day, 0 for no daily window
   * @param monthlyLimit emails per rolling {@link #MONTHLY_WINDOW}, 0 for no monthly window
   */
  public Claim claim(
      String owner, Instant now, Duration lease, int batch, int dailyLimit, int monthlyLimit) {
    checkOwner(owner);
    if (batch < 1 || batch > MAX_CLAIM_BATCH) {
      throw new IllegalArgumentException("An email claim takes 1 to " + MAX_CLAIM_BATCH + " rows");
    }
    return claimTransaction.execute(status -> {
      jdbc.queryForList(LOCK_BUDGET, Map.of("key", BUDGET_LOCK_KEY));
      BudgetUse use = budgetUse(now);
      List<ClaimedEmail> claimed =
          new ArrayList<>(claimRows(CLAIM_RESERVED, owner, now, lease, batch));
      int allowed =
          Math.min(batch - claimed.size(), remaining(dailyLimit, use.sentToday() + use.reserved()));
      allowed = Math.min(allowed, remaining(monthlyLimit, use.sentInWindow() + use.reserved()));
      if (allowed > 0) {
        claimed.addAll(claimRows(CLAIM_UNRESERVED, owner, now, lease, allowed));
      }
      return new Claim(List.copyOf(claimed), use);
    });
  }

  /**
   * The budget used in the UTC day of {@code now} and in the {@link #MONTHLY_WINDOW} before it (a
   * row sent exactly 31 days ago no longer counts), read without the lock.
   */
  public BudgetUse budgetUse(Instant now) {
    Instant dayStart = now.truncatedTo(ChronoUnit.DAYS);
    Instant windowStart = now.minus(MONTHLY_WINDOW);
    return jdbc.queryForObject(
        BUDGET_USE,
        new MapSqlParameterSource()
            .addValue("dayStart", Timestamp.from(dayStart))
            .addValue("windowStart", Timestamp.from(windowStart)),
        (rs, row) ->
            new BudgetUse(
                rs.getLong("sent_today"), rs.getLong("sent_in_window"), rs.getLong("reserved")));
  }

  /**
   * Marks a claimed row {@code SENT}.
   *
   * @return whether the fence held
   */
  public boolean markSent(Fence fence, String provider, String providerMessageId, Instant now) {
    MapSqlParameterSource parameters =
        fenced(fence, now)
            .addValue("provider", provider)
            .addValue("providerMessageId", providerMessageId)
            .addValue(
                "code", providerMessageId == null ? PROVIDER_ID_MISSING : null, Types.VARCHAR);
    return jdbc.update(MARK_SENT, parameters) == 1;
  }

  /**
   * Schedules a retry of a claimed row due at {@code availableAt}, or fails it as expired when its
   * deadline is not after that time.
   *
   * @param counted whether the failure counts towards the backoff ({@code retry_step + 1})
   * @return the row's new state, or empty when the fence failed
   */
  public Optional<EmailMessageState> scheduleRetry(
      Fence fence, Instant availableAt, boolean counted, String errorCode, Instant now) {
    Objects.requireNonNull(availableAt, "availableAt");
    return retryOrRelease(
        waitingOrExpired(fenced(fence, now), now, availableAt, counted, false, errorCode, false));
  }

  /**
   * Schedules a retry of a claimed row whose request may have been accepted without an answer
   * saying so (a response timeout, a total-deadline abort, a connection lost after it was set up,
   * an unexpected failure after the request): a counted failure with {@code outcome_unknown} set,
   * or {@code FAILED EXPIRED} when its deadline is not after {@code availableAt}.
   *
   * @return the row's new state, or empty when the fence failed
   */
  public Optional<EmailMessageState> scheduleRetryOutcomeUnknown(
      Fence fence, Instant availableAt, String errorCode, Instant now) {
    Objects.requireNonNull(availableAt, "availableAt");
    return retryOrRelease(
        waitingOrExpired(fenced(fence, now), now, availableAt, true, false, errorCode, true));
  }

  /**
   * Schedules a retry of a claimed row for which no provider request was made (the processing
   * failed before it): a counted failure ({@code retry_step + 1}) with the claim's attempt given
   * back, or {@code FAILED EXPIRED} when its deadline is not after {@code availableAt}.
   *
   * @return the row's new state, or empty when the fence failed
   */
  public Optional<EmailMessageState> scheduleRetryWithoutRequest(
      Fence fence, Instant availableAt, String errorCode, Instant now) {
    Objects.requireNonNull(availableAt, "availableAt");
    return retryOrRelease(
        waitingOrExpired(fenced(fence, now), now, availableAt, true, true, errorCode, false));
  }

  /**
   * Releases a claimed row unchanged: due as before, its attempt and retry step as before the claim
   * (no request was made, or the answer holds the instance: an authentication failure or an
   * exhausted quota, which says nothing about an earlier request, so {@code outcome_unknown} stays
   * as it was), or fails it as expired.
   *
   * @return the row's new state, or empty when the fence failed
   */
  public Optional<EmailMessageState> releaseUnchanged(Fence fence, String code, Instant now) {
    return retryOrRelease(
        waitingOrExpired(fenced(fence, now), now, null, false, true, code, false));
  }

  /**
   * Fails a claimed row for good.
   *
   * @param provider the provider that answered, or null when no request was made (the claim's
   *     attempt is then given back)
   * @return whether the fence held
   */
  public boolean failClaimed(Fence fence, FailureReason reason, String provider, Instant now) {
    return failClaimed(fence, reason, provider, false, now);
  }

  /**
   * Fails a claimed row for good, as {@link #failClaimed(Fence, FailureReason, String, Instant)};
   * with {@code outcomeUnknown} the last request may have been accepted without an answer saying so
   * (the safety stop after an ambiguous failure), so the row counts against the budget. Without it
   * the flag stays as the earlier attempts left it.
   *
   * @return whether the fence held
   */
  public boolean failClaimed(
      Fence fence, FailureReason reason, String provider, boolean outcomeUnknown, Instant now) {
    MapSqlParameterSource parameters =
        fenced(fence, now)
            .addValue("code", reason.name())
            .addValue("provider", provider, Types.VARCHAR)
            .addValue("attemptRestore", provider == null ? 1 : 0)
            // Set-only: a request whose outcome is unknown sets the flag; nothing clears it
            .addValue("outcomeUnknown", provider != null && outcomeUnknown, Types.BOOLEAN);
    return jdbc.update(FAIL_CLAIMED, parameters) == 1;
  }

  /**
   * Cancels a claimed row (the send-time policy refused it, before any request: the claim's attempt
   * is given back).
   *
   * @return whether the fence held
   */
  public boolean cancelClaimed(Fence fence, CancelReason reason, Instant now) {
    return jdbc.update(CANCEL_CLAIMED, fenced(fence, now).addValue("code", reason.name())) == 1;
  }

  /**
   * The recipient load of {@code address} at {@code now} over the trailing {@code window}, in
   * {@code organizationId} and everywhere, leaving out {@code excluded} (a reminder checking
   * itself), read without a lock.
   */
  public RecipientLoad recipientLoad(
      String address, UUID organizationId, Instant now, Duration window, UUID excluded) {
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(organizationId, "organizationId");
    return jdbc.queryForObject(
        RECIPIENT_LOAD,
        new MapSqlParameterSource()
            .addValue("address", address)
            .addValue("organizationId", organizationId)
            .addValue("now", Timestamp.from(now))
            .addValue("windowStart", Timestamp.from(now.minus(window)))
            .addValue("excluded", excluded, Types.OTHER),
        (rs, row) -> {
          Timestamp inOrganization = rs.getTimestamp("oldest_in_organization");
          Timestamp everywhere = rs.getTimestamp("oldest_everywhere");
          return new RecipientLoad(
              rs.getInt("in_organization"),
              rs.getInt("everywhere"),
              inOrganization == null ? null : inOrganization.toInstant(),
              everywhere == null ? null : everywhere.toInstant());
        });
  }

  /** Samples the queue gauges. */
  public QueueSample queueSample(Instant now) {
    return jdbc.queryForObject(
        QUEUE_SAMPLE,
        new MapSqlParameterSource()
            .addValue("now", Timestamp.from(now))
            .addValue("cap", QUEUE_COUNT_CAP + 1),
        (rs, row) -> {
          Timestamp oldest = rs.getTimestamp("oldest_due");
          return new QueueSample(
              rs.getLong("pending"),
              rs.getLong("retry_scheduled"),
              rs.getLong("sending"),
              oldest == null ? null : oldest.toInstant());
        });
  }

  // ==================== HELPERS ====================

  private List<ClaimedEmail> claimRows(
      String statement, String owner, Instant now, Duration lease, int limit) {
    MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("now", Timestamp.from(now))
            .addValue("lockedUntil", Timestamp.from(now.plus(lease)))
            .addValue("owner", owner)
            .addValue("limit", limit);
    return jdbc.query(statement, parameters, EmailMessageRepository::claimed);
  }

  private Optional<EmailMessageState> retryOrRelease(MapSqlParameterSource parameters) {
    List<EmailMessageState> states =
        jdbc.query(
            RETRY_OR_RELEASE,
            parameters,
            (rs, row) -> EmailMessageState.valueOf(rs.getString("state")));
    return states.stream().findFirst();
  }

  /**
   * @param outcomeUnknown whether this attempt's outcome is unknown, which sets {@code
   *     outcome_unknown}; false keeps the flag as it was (it is never cleared)
   */
  private static MapSqlParameterSource waitingOrExpired(
      MapSqlParameterSource parameters,
      Instant now,
      Instant availableAt,
      boolean counted,
      boolean restoreAttempt,
      String code,
      boolean outcomeUnknown) {
    return parameters
        .addValue("outcomeUnknown", outcomeUnknown, Types.BOOLEAN)
        .addValue("now", Timestamp.from(now))
        .addValue(
            "availableAt",
            availableAt == null ? null : Timestamp.from(availableAt),
            Types.TIMESTAMP)
        .addValue("retryIncrement", counted ? 1 : 0)
        .addValue("attemptRestore", restoreAttempt ? 1 : 0)
        .addValue("code", code);
  }

  private static MapSqlParameterSource fenced(Fence fence, Instant now) {
    checkOwner(fence.owner());
    return new MapSqlParameterSource()
        .addValue("id", fence.id())
        .addValue("owner", fence.owner())
        .addValue("attempts", fence.attempts())
        .addValue("now", Timestamp.from(now));
  }

  private static MapSqlParameterSource pending(NewEmailMessage message) {
    Objects.requireNonNull(message.content(), "content");
    return common(message)
        .addValue("subjectFingerprint", message.subjectFingerprint())
        .addValue("ciphertext", message.content().ciphertext())
        .addValue("nonce", message.content().nonce())
        .addValue("keyVersion", message.content().keyVersion());
  }

  private static MapSqlParameterSource common(NewEmailMessage message) {
    EmailKind kind = message.kind();
    return new MapSqlParameterSource()
        .addValue("id", message.id())
        .addValue("kind", kind.name())
        .addValue("templateVersion", kind.templateVersion())
        .addValue("organizationId", message.organizationId())
        .addValue("recipientUserId", message.recipientUserId())
        .addValue("recipientAddress", message.recipientAddress())
        .addValue("subjectType", kind.subjectType().name())
        .addValue("subjectId", message.subjectId())
        .addValue("dedupeKey", message.dedupeKey())
        .addValue("priority", kind.priority())
        .addValue("availableAt", Timestamp.from(message.availableAt()))
        .addValue("expiresAt", Timestamp.from(message.expiresAt()))
        .addValue("requestId", message.requestId())
        .addValue("createdAt", Timestamp.from(message.createdAt()));
  }

  private static int remaining(int limit, long used) {
    return limit == 0 ? Integer.MAX_VALUE : (int) Math.max(0, limit - used);
  }

  private static void checkHousekeeping(int limit) {
    if (limit < 1 || limit > MAX_HOUSEKEEPING_BATCH) {
      throw new IllegalArgumentException(
          "An email housekeeping statement takes 1 to " + MAX_HOUSEKEEPING_BATCH + " rows");
    }
  }

  private static void checkOwner(String owner) {
    if (owner == null || owner.isBlank() || owner.length() > 80) {
      throw new IllegalArgumentException("An email lease owner is 1 to 80 characters");
    }
  }

  private static Transition transition(ResultSet rs, int row) throws SQLException {
    return new Transition(
        rs.getObject("id", UUID.class),
        EmailKind.valueOf(rs.getString("kind")),
        EmailMessageState.valueOf(rs.getString("state")),
        rs.getString("last_error_code"));
  }

  private static ClaimedEmail claimed(ResultSet rs, int row) throws SQLException {
    return new ClaimedEmail(
        rs.getObject("id", UUID.class),
        EmailKind.valueOf(rs.getString("kind")),
        rs.getObject("organization_id", UUID.class),
        rs.getObject("recipient_user_id", UUID.class),
        rs.getString("recipient_address"),
        rs.getObject("subject_id", UUID.class),
        rs.getString("subject_fingerprint"),
        new EncryptedContent(
            rs.getBytes("content_ciphertext"),
            rs.getBytes("content_nonce"),
            rs.getString("content_key_version")),
        rs.getInt("attempts"),
        rs.getInt("retry_step"),
        rs.getTimestamp("available_at").toInstant(),
        rs.getTimestamp("expires_at").toInstant(),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("locked_until").toInstant(),
        rs.getString("request_id"));
  }

  private static long lockKey(String label) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(label.getBytes(StandardCharsets.UTF_8));
      return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException("SHA-256 is not available", missing);
    }
  }

  // ==================== VALUES ====================

  /**
   * A message to insert. {@code subjectFingerprint} is the invitation token's hash for invitation
   * kinds and null otherwise; {@code content} is null only for a message cancelled at enqueue.
   */
  public record NewEmailMessage(
      UUID id,
      EmailKind kind,
      UUID organizationId,
      UUID recipientUserId,
      String recipientAddress,
      UUID subjectId,
      String subjectFingerprint,
      String dedupeKey,
      EncryptedContent content,
      Instant availableAt,
      Instant expiresAt,
      String requestId,
      Instant createdAt) {

    @Override
    public String toString() {
      return "NewEmailMessage[id=" + id + ", kind=" + kind + "]";
    }
  }

  /** A row this instance claimed: what the send needs, and its fence. */
  public record ClaimedEmail(
      UUID id,
      EmailKind kind,
      UUID organizationId,
      UUID recipientUserId,
      String recipientAddress,
      UUID subjectId,
      String subjectFingerprint,
      EncryptedContent content,
      int attempts,
      int retryStep,
      Instant availableAt,
      Instant expiresAt,
      Instant createdAt,
      Instant lockedUntil,
      String requestId) {

    /** The fence of this claim. */
    public Fence fence(String owner) {
      return new Fence(id, owner, attempts);
    }

    @Override
    public String toString() {
      return "ClaimedEmail[id=" + id + ", kind=" + kind + ", attempts=" + attempts + "]";
    }
  }

  /** The claim's fence: the row, the lease owner and the attempt number it was claimed with. */
  public record Fence(UUID id, String owner, int attempts) {}

  /** A row a housekeeping or cancellation statement changed, with its new state and code. */
  public record Transition(UUID id, EmailKind kind, EmailMessageState state, String errorCode) {}

  /** The claimed rows and the budget use counted before the claim. */
  public record Claim(List<ClaimedEmail> messages, BudgetUse budgetUse) {}

  /**
   * The rows counted as sent in the current UTC day and in the rolling window, and the rows
   * reserved (SENDING, and waiting with an unknown outcome).
   */
  public record BudgetUse(long sentToday, long sentInWindow, long reserved) {}

  /** The sampled queue: saturating counts and the oldest due time (null when nothing is due). */
  public record QueueSample(long pending, long retryScheduled, long sending, Instant oldestDue) {}

  /**
   * Invitation-kind mails counted against an address's caps, and the start of the oldest counted
   * one (null when none counts).
   */
  public record RecipientLoad(
      int inOrganization, int everywhere, Instant oldestInOrganization, Instant oldestEverywhere) {}

  /** The state of a message and when it last changed. */
  public record DeliveryState(EmailMessageState state, Instant updatedAt) {}

  /**
   * The outcome of {@link #eraseForDeletedUser}.
   *
   * @param cancelled the waiting rows cancelled
   * @param addressesErased how many terminal rows lost their address
   */
  public record Erasure(List<Transition> cancelled, int addressesErased, int deferred) {}
}
