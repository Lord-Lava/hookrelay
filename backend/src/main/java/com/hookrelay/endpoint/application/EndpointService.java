package com.hookrelay.endpoint.application;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.endpoint.application.EndpointMutationListener.EndpointMutation;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import com.hookrelay.security.SigningSecretService;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.security.ssrf.SsrfUrlValidator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class EndpointService {

  /**
   * Nondeleted endpoints per project. It equals the fan-out recipient bound, the {@code
   * recipient_count BETWEEN 0 AND 1000} CHECK on {@code event_fanouts} (V9) and its mirror in
   * {@code FanoutStore}, so one event can always fan out to every endpoint of a project. Change the
   * two together (remediation step R5.2 owns either change).
   */
  public static final int MAX_ENDPOINTS_PER_PROJECT = 1000;

  /** Longest wait of a deletion for its control row or endpoint row (PostgreSQL interval). */
  static final String DELETE_LOCK_TIMEOUT = "5s";

  /** Longest statement of a deletion (PostgreSQL interval). */
  static final String DELETE_STATEMENT_TIMEOUT = "10s";

  private final WebhookEndpointRepository endpointRepository;
  private final SigningSecretService signingSecretService;
  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;
  private final SsrfUrlValidator ssrfUrlValidator;
  private final TransactionTemplate transactions;
  private final EndpointDeliveryHooks deliveryHooks;
  private final EndpointMutationListener mutationListener;

  /**
   * The service with a mutation listener: {@code organization}'s console audit when the console is
   * enabled, otherwise {@link NoOpEndpointMutationListener} (step A.6 of {@code
   * docs/AUTH_PLAN.md}).
   */
  @Autowired
  public EndpointService(
      WebhookEndpointRepository endpointRepository,
      SigningSecretService signingSecretService,
      JdbcTemplate jdbcTemplate,
      ObjectMapper objectMapper,
      SsrfUrlValidator ssrfUrlValidator,
      TransactionTemplate transactions,
      EndpointDeliveryHooks deliveryHooks,
      EndpointMutationListener mutationListener) {
    this.endpointRepository = endpointRepository;
    this.signingSecretService = signingSecretService;
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
    this.ssrfUrlValidator = ssrfUrlValidator;
    this.transactions = transactions;
    this.deliveryHooks = deliveryHooks;
    this.mutationListener = mutationListener;
  }

  /**
   * The service without a mutation listener ({@link NoOpEndpointMutationListener}), as the
   * application runs with the console disabled; for tests and harnesses that build the service
   * themselves.
   */
  public EndpointService(
      WebhookEndpointRepository endpointRepository,
      SigningSecretService signingSecretService,
      JdbcTemplate jdbcTemplate,
      ObjectMapper objectMapper,
      SsrfUrlValidator ssrfUrlValidator,
      TransactionTemplate transactions,
      EndpointDeliveryHooks deliveryHooks) {
    this(
        endpointRepository,
        signingSecretService,
        jdbcTemplate,
        objectMapper,
        ssrfUrlValidator,
        transactions,
        deliveryHooks,
        new NoOpEndpointMutationListener());
  }

  /**
   * Creates an endpoint and generates a new signing secret. The plaintext secret is returned once
   * alongside the persisted endpoint; it is never stored in plaintext. The URL's DNS resolution
   * runs before the transaction (ADR-008); the mutation listener's {@link
   * EndpointMutationListener#beforeMutation} is the transaction's first statement.
   */
  public CreatedEndpointResult createEndpoint(UUID projectId, String url, String description) {
    ssrfUrlValidator.validate(url);
    return transactions.execute(
        status -> createValidatedEndpoint(projectId, EndpointUrls.canonical(url), description));
  }

  private CreatedEndpointResult createValidatedEndpoint(
      UUID projectId, String url, String description) {
    mutationListener.beforeMutation(projectId, EndpointMutation.CREATE);
    if (!signingSecretService.isConfigured()) throw new SigningUnavailableException();

    jdbcTemplate.queryForObject(
        "SELECT id FROM projects WHERE id=? FOR UPDATE", UUID.class, projectId);
    if (endpointRepository.countByProject(projectId) >= MAX_ENDPOINTS_PER_PROJECT)
      throw new EndpointCapacityException();
    // The ciphertext is bound to the endpoint id, so the id is chosen before encryption.
    UUID endpointId = UUID.randomUUID();
    String plaintextSecret = signingSecretService.generateSecret();
    EncryptedSecret encrypted =
        signingSecretService.encrypt(plaintextSecret, new SecretBinding(projectId, endpointId));

    WebhookEndpoint endpoint =
        WebhookEndpoint.builder()
            .id(endpointId)
            .projectId(projectId)
            .url(url)
            .description(description)
            .signingSecretCiphertext(encrypted.ciphertext())
            .nonce(encrypted.nonce())
            .keyVersion(encrypted.keyVersion())
            .signingSecretFormat(encrypted.format())
            .enabled(true)
            .createdAt(null)
            .updatedAt(null)
            .deletedAt(null)
            .build();
    requireNoNullBytes(description);
    WebhookEndpoint saved;
    try {
      saved = endpointRepository.insert(endpoint);
    } catch (DataIntegrityViolationException exception) {
      throw new EndpointAlreadyExistsException(
          "Endpoint URL already exists for this project", exception);
    }
    mutationListener.onEndpointCreated(projectId, saved.id());
    return new CreatedEndpointResult(saved, plaintextSecret);
  }

  public int countEndpoints(UUID projectId) {
    return endpointRepository.countByProject(projectId);
  }

  public List<WebhookEndpoint> listEndpoints(UUID projectId, int page, int size) {
    if (page < 0 || size < 1 || size > 100) throw new InvalidRequestException("Invalid pagination");
    long offset = (long) page * size;
    return endpointRepository.findByProjectPaginated(projectId, offset, size);
  }

  public WebhookEndpoint getEndpoint(UUID id, UUID projectId) {
    return endpointRepository
        .findByIdAndProject(id, projectId)
        .orElseThrow(() -> new EndpointNotFoundException("Endpoint not found: " + id));
  }

  /**
   * Updates an endpoint's URL, description or enabled flag; a null argument keeps the current
   * value. DNS validation of a new URL runs before the transaction (ADR-008).
   *
   * <p>A patch that changes nothing (no field, or the current values again) returns the endpoint as
   * read, without a transaction: no lock, no write and no mutation-listener call (so no console
   * audit row). Otherwise the change runs in the update transaction, which compares again under the
   * endpoint's row lock.
   *
   * <p>A URL that differs from the current one in canonical form retargets the endpoint's
   * non-terminal deliveries ({@code PENDING}, {@code RETRY_SCHEDULED}, {@code IN_PROGRESS}) in the
   * same transaction; attempts already made keep their history (ADR-019).
   */
  public WebhookEndpoint updateEndpoint(
      UUID id, UUID projectId, String url, String description, Boolean enabled) {
    WebhookEndpoint current = getEndpoint(id, projectId);
    if (url != null) ssrfUrlValidator.validate(url);
    String canonicalUrl = url == null ? null : EndpointUrls.canonical(url);
    if (!changes(current, canonicalUrl, description, enabled)) {
      if (Boolean.TRUE.equals(enabled)) requireSecret(current);
      return current;
    }
    return transactions.execute(
        status -> updateValidatedEndpoint(id, projectId, canonicalUrl, description, enabled));
  }

  /** Whether a patch of {@code endpoint} with these values (null: keep) changes a field. */
  private static boolean changes(
      WebhookEndpoint endpoint, String canonicalUrl, String description, Boolean enabled) {
    return (canonicalUrl != null && !canonicalUrl.equals(endpoint.url()))
        || (description != null && !description.equals(endpoint.description()))
        || (enabled != null && enabled != endpoint.enabled());
  }

  /**
   * Runs in the update transaction. Lock order (ADR-017): a request with a URL may touch
   * deliveries, so it first takes the endpoint's dispatch control row, then the {@code endpoints}
   * row, and retargets delivery rows last; a description- or enabled-only update locks the {@code
   * endpoints} row alone.
   *
   * <p>The mutation listener hears what changed under the lock: {@link
   * EndpointMutationListener#onEndpointUpdated} for the URL or description, {@link
   * EndpointMutationListener#onEndpointEnabled} or {@link
   * EndpointMutationListener#onEndpointDisabled} when the flag flipped (both for a patch that does
   * both), and nothing when a concurrent change already made the patch a no-op.
   */
  private WebhookEndpoint updateValidatedEndpoint(
      UUID id, UUID projectId, String url, String description, Boolean enabled) {
    mutationListener.beforeMutation(projectId, EndpointMutation.UPDATE);
    if (url != null) deliveryHooks.lockDispatchControl(projectId, id);
    WebhookEndpoint existing = lockEndpoint(id, projectId);

    if (Boolean.TRUE.equals(enabled)) requireSecret(existing);
    String resolvedUrl = url != null ? url : existing.url();
    String resolvedDescription = description != null ? description : existing.description();
    boolean resolvedEnabled = enabled != null ? enabled : existing.enabled();
    requireNoNullBytes(resolvedDescription);
    boolean fieldsChanged =
        !resolvedUrl.equals(existing.url())
            || !Objects.equals(resolvedDescription, existing.description());
    boolean flagChanged = resolvedEnabled != existing.enabled();
    if (!fieldsChanged && !flagChanged) {
      return existing;
    }
    WebhookEndpoint updated =
        WebhookEndpoint.builder()
            .id(existing.id())
            .projectId(existing.projectId())
            .url(resolvedUrl)
            .description(resolvedDescription)
            .signingSecretCiphertext(existing.signingSecretCiphertext())
            .nonce(existing.nonce())
            .keyVersion(existing.keyVersion())
            .signingSecretFormat(existing.signingSecretFormat())
            .enabled(resolvedEnabled)
            .createdAt(existing.createdAt())
            .updatedAt(null)
            .deletedAt(existing.deletedAt())
            .build();
    WebhookEndpoint saved;
    try {
      saved = endpointRepository.save(updated);
    } catch (DataIntegrityViolationException exception) {
      throw new EndpointAlreadyExistsException(
          "Endpoint URL already exists for this project", exception);
    }
    if (!resolvedUrl.equals(existing.url()))
      deliveryHooks.retargetNonTerminalDeliveries(projectId, id, resolvedUrl);
    if (fieldsChanged) mutationListener.onEndpointUpdated(projectId, id);
    if (flagChanged) {
      if (resolvedEnabled) {
        mutationListener.onEndpointEnabled(projectId, id);
      } else {
        mutationListener.onEndpointDisabled(projectId, id);
      }
    }
    return saved;
  }

  private WebhookEndpoint lockEndpoint(UUID id, UUID projectId) {
    return endpointRepository
        .findForUpdateAndProject(id, projectId)
        .orElseThrow(() -> new EndpointNotFoundException("Endpoint not found"));
  }

  /**
   * Resumes claiming the endpoint's queued deliveries. Nothing about them is reset: attempt
   * budgets, cycle deadlines and due times stay as they were when the endpoint was disabled
   * (ADR-019).
   */
  @Transactional
  public void enableEndpoint(UUID id, UUID projectId) {
    mutationListener.beforeMutation(projectId, EndpointMutation.ENABLE);
    WebhookEndpoint existing = lockEndpoint(id, projectId);
    requireSecret(existing);
    if (existing.enabled()) {
      return;
    }
    WebhookEndpoint updated =
        WebhookEndpoint.builder()
            .id(existing.id())
            .projectId(existing.projectId())
            .url(existing.url())
            .description(existing.description())
            .signingSecretCiphertext(existing.signingSecretCiphertext())
            .nonce(existing.nonce())
            .keyVersion(existing.keyVersion())
            .signingSecretFormat(existing.signingSecretFormat())
            .enabled(true)
            .createdAt(existing.createdAt())
            .updatedAt(null)
            .deletedAt(existing.deletedAt())
            .build();
    endpointRepository.save(updated);
    mutationListener.onEndpointEnabled(projectId, id);
  }

  /**
   * Pauses the endpoint: no new fan-out and no claim of its queued deliveries. The cycle horizon
   * keeps running, so a queued delivery whose cycle deadline passes while the endpoint is disabled
   * is dead-lettered with {@code ENDPOINT_DISABLED_HORIZON_EXPIRED}; an attempt that has already
   * started still records its result (ADR-019).
   */
  @Transactional
  public void disableEndpoint(UUID id, UUID projectId) {
    mutationListener.beforeMutation(projectId, EndpointMutation.DISABLE);
    WebhookEndpoint existing = lockEndpoint(id, projectId);
    if (!existing.enabled()) {
      return;
    }
    WebhookEndpoint updated =
        WebhookEndpoint.builder()
            .id(existing.id())
            .projectId(existing.projectId())
            .url(existing.url())
            .description(existing.description())
            .signingSecretCiphertext(existing.signingSecretCiphertext())
            .nonce(existing.nonce())
            .keyVersion(existing.keyVersion())
            .signingSecretFormat(existing.signingSecretFormat())
            .enabled(false)
            .createdAt(existing.createdAt())
            .updatedAt(null)
            .deletedAt(existing.deletedAt())
            .build();
    endpointRepository.save(updated);
    mutationListener.onEndpointDisabled(projectId, id);
  }

  /**
   * Soft-deletes the endpoint and cancels its queued deliveries ({@code PENDING}, {@code
   * RETRY_SCHEDULED}) with {@code ENDPOINT_DELETED}, in one transaction (ADR-019). A delivery whose
   * attempt is in flight is left alone: the attempt records its real result, and the delivery then
   * ends {@code DELIVERED} or {@code CANCELLED}. The request cancels at most 10,000 deliveries and
   * skips rows another transaction holds; the delivery engine's deleted-endpoint sweep cancels the
   * rest within seconds.
   *
   * <p>Lock order (ADR-017), the same as a URL change: the endpoint's dispatch control row, then
   * the {@code endpoints} row, then delivery rows ({@code SKIP LOCKED}). No path takes two of these
   * in the opposite order: claims skip a held control row and never lock {@code endpoints}, workers
   * lock only their delivery row, and a replay locks the {@code endpoints} row before its delivery
   * row. Waiting for a lock is bounded by {@value #DELETE_LOCK_TIMEOUT}, which surfaces as {@code
   * CannotAcquireLockException} (a 503 with {@code Retry-After}); every statement is bounded by
   * {@value #DELETE_STATEMENT_TIMEOUT}. The mutation listener's {@link
   * EndpointMutationListener#beforeMutation} takes the deletion's first lock, right after the two
   * timeouts are set, so they bound its wait too.
   *
   * @throws EndpointNotFoundException when the endpoint does not exist in {@code projectId} or is
   *     already deleted
   */
  public void deleteEndpoint(UUID id, UUID projectId) {
    deleteEndpoint(id, projectId, () -> {});
  }

  /**
   * {@link #deleteEndpoint(UUID, UUID)} with a test hook that runs inside the deletion's
   * transaction once the control row and the {@code endpoints} row are locked, before the soft
   * delete. Tests only; production code calls the public overload.
   */
  void deleteEndpoint(UUID id, UUID projectId, Runnable afterLocks) {
    transactions.executeWithoutResult(status -> {
      jdbcTemplate.execute("SET LOCAL lock_timeout = '" + DELETE_LOCK_TIMEOUT + "'");
      jdbcTemplate.execute("SET LOCAL statement_timeout = '" + DELETE_STATEMENT_TIMEOUT + "'");
      mutationListener.beforeMutation(projectId, EndpointMutation.DELETE);
      deliveryHooks.lockDispatchControl(projectId, id);
      endpointRepository
          .findForUpdateAndProject(id, projectId)
          .orElseThrow(() -> new EndpointNotFoundException("Endpoint not found: " + id));
      afterLocks.run();
      if (endpointRepository.softDelete(id, projectId) != 1)
        throw new IllegalStateException("Locked endpoint was not soft-deleted");
      deliveryHooks.cancelQueuedDeliveries(projectId, id);
      mutationListener.onEndpointDeleted(projectId, id);
    });
  }

  /**
   * Decrypts and returns the plaintext signing secret for an endpoint. Used internally by delivery
   * signing; never exposed through API responses. A format-2 ciphertext decrypts only for the
   * endpoint it was encrypted for, so a ciphertext copied from another row fails with {@link
   * IllegalStateException}.
   */
  public String getSigningSecret(UUID id, UUID projectId) {
    if (!signingSecretService.isConfigured()) {
      throw new SigningUnavailableException();
    }
    WebhookEndpoint endpoint = getEndpoint(id, projectId);
    if (endpoint.signingSecretCiphertext() == null
        || endpoint.signingSecretCiphertext().isBlank()
        || endpoint.nonce() == null
        || endpoint.keyVersion() == null) {
      throw new IllegalStateException("Endpoint has no signing secret configured: " + id);
    }
    EncryptedSecret stored =
        new EncryptedSecret(
            endpoint.signingSecretCiphertext(),
            endpoint.nonce(),
            endpoint.keyVersion(),
            endpoint.signingSecretFormat());
    return signingSecretService.decrypt(stored, new SecretBinding(projectId, id));
  }

  /**
   * Rotates the signing secret for an endpoint atomically. Generates a fresh secret, encrypts it
   * bound to the endpoint (format 2), and persists the new ciphertext/nonce/key version/format in
   * the same transaction as an audit event. The plaintext secret is returned once; subsequent reads
   * never expose it.
   */
  @Transactional
  public RotateSecretResult rotateSigningSecret(UUID id, UUID projectId) {
    mutationListener.beforeMutation(projectId, EndpointMutation.ROTATE_SECRET);
    if (!signingSecretService.isConfigured()) {
      throw new SigningUnavailableException();
    }

    lockEndpoint(id, projectId);

    String plaintextSecret = signingSecretService.generateSecret();
    EncryptedSecret encrypted =
        signingSecretService.encrypt(plaintextSecret, new SecretBinding(projectId, id));

    WebhookEndpoint updated =
        endpointRepository.updateSigningSecret(
            id,
            projectId,
            encrypted.ciphertext(),
            encrypted.nonce(),
            encrypted.keyVersion(),
            encrypted.format());

    // Record audit event without storing any secret material.
    recordSecretRotationAudit(projectId, id);
    mutationListener.onSecretRotated(projectId, id);

    return new RotateSecretResult(updated, plaintextSecret);
  }

  private void requireSecret(WebhookEndpoint endpoint) {
    if (endpoint.signingSecretCiphertext() == null
        || endpoint.signingSecretCiphertext().isBlank()
        || endpoint.nonce() == null
        || endpoint.keyVersion() == null)
      throw new InvalidRequestException("Rotate the signing secret before enabling this endpoint");
  }

  private static void requireNoNullBytes(String value) {
    if (value != null && value.indexOf('\u0000') >= 0) {
      throw new InvalidRequestException("Value must not contain NUL bytes");
    }
  }

  private void recordSecretRotationAudit(UUID projectId, UUID endpointId) {
    jdbcTemplate.update(
        """
        INSERT INTO endpoint_audit_events (id, project_id, endpoint_id, action)
        VALUES (?, ?, ?, 'SECRET_ROTATED')
        """,
        UUID.randomUUID(),
        projectId,
        endpointId);
  }

  /** Holds the result of creating an endpoint, including the plaintext signing secret. */
  public record CreatedEndpointResult(WebhookEndpoint endpoint, String signingSecret) {
    @Override
    public String toString() {
      return "CreatedEndpointResult[redacted]";
    }
  }

  /** Holds the result of rotating a signing secret, including the new plaintext secret. */
  public record RotateSecretResult(WebhookEndpoint endpoint, String signingSecret) {
    @Override
    public String toString() {
      return "RotateSecretResult[redacted]";
    }
  }
}
