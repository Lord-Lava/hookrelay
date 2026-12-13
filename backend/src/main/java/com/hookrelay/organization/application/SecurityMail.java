package com.hookrelay.organization.application;

import com.hookrelay.auth.Actor;
import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.UserActor;
import com.hookrelay.console.Role;
import com.hookrelay.notification.application.EmailComposer;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.notification.domain.EmailAddresses;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.template.DashboardLinks;
import com.hookrelay.notification.template.EmailParameter;
import com.hookrelay.notification.template.TemplateId;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.EmailRecipientRepository;
import com.hookrelay.organization.repository.EmailRecipientRepository.KeyFacts;
import com.hookrelay.organization.repository.EmailRecipientRepository.Recipient;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import com.hookrelay.project.domain.Project;
import com.hookrelay.project.repository.ProjectRepository;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The security notifications ({@code docs/EMAIL_PLAN.md} Section 8.1, E4; decisions D-E14, D-E29,
 * D-E43): nine kinds, each queued in its trigger's transaction to the recipients Section 8 names.
 * Recipients are derived here, never from a request: the organization's eligible owners and admins
 * (the security group, owners first, by membership age) and the acting or affected user where the
 * kind says so; only {@code ACTIVE}, verified, unconflicted users, one mail each, at most {@code
 * limits.recipients-per-event} per event, the named users first.
 *
 * <p>A notification never fails or rolls back its action (D-E29, R10): its lookups run in a
 * savepoint of the caller's transaction (a failed statement aborts only the savepoint), every mail
 * is rendered and encrypted before its insert, each insert has a savepoint of its own and ignores a
 * repeated dedupe key, and any failure is counted ({@code outcome="enqueue_failed"}) and logged
 * without an address instead of thrown. Every event gets a fresh ID in its dedupe keys ({@code
 * <KIND>:<eventId>:<recipientUserId>}), so a second role change or rotation gets its own mails. The
 * security cap of Section 15 suppresses the mails of an organization over it without refusing the
 * action or taking a lock.
 */
public class SecurityMail {

  /** How a member without an active account (being or already deleted) is named. */
  static final String FORMER_MEMBER = "A former member";

  /** How an actor without an active account is named. */
  static final String UNKNOWN_ACTOR = "A member of the organization";

  private static final String MEMBERS = "members";

  private final EmailNotificationService emails;
  private final EmailComposer composer;
  private final DashboardLinks links;
  private final NotificationEmailProperties properties;
  private final EmailRecipientRepository recipients;
  private final OrganizationRepository organizations;
  private final ProjectRepository projects;
  private final MembershipRepository memberships;
  private final Clock clock;
  private final TransactionTemplate savepoint;

  public SecurityMail(
      EmailNotificationService emails,
      EmailComposer composer,
      DashboardLinks links,
      NotificationEmailProperties properties,
      EmailRecipientRepository recipients,
      OrganizationRepository organizations,
      ProjectRepository projects,
      MembershipRepository memberships,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.emails = Objects.requireNonNull(emails, "emails");
    this.composer = Objects.requireNonNull(composer, "composer");
    this.links = Objects.requireNonNull(links, "links");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.recipients = Objects.requireNonNull(recipients, "recipients");
    this.organizations = Objects.requireNonNull(organizations, "organizations");
    this.projects = Objects.requireNonNull(projects, "projects");
    this.memberships = Objects.requireNonNull(memberships, "memberships");
    this.clock = Objects.requireNonNull(clock, "clock");
    savepoint = new TransactionTemplate(transactionManager);
    savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  // ==================== MEMBERSHIPS ====================

  /**
   * Cancels the waiting mails of a user who is no longer a member of the organization (removed or
   * left), in the caller's transaction, before the removal's own notices are queued (features
   * review M2). Not best effort: like the invitation cancellations of Section 8.4 it commits or
   * rolls back with the removal.
   */
  public void cancelForFormerMember(UUID organizationId, UUID userId) {
    emails.cancelForRecipient(organizationId, userId, CancelReason.RECIPIENT_INELIGIBLE);
  }

  /** {@code MEMBER_JOINED}: the security group, without the joining user. */
  public void memberJoined(UUID organizationId, UUID memberId, Role role) {
    notify(
        EmailKind.MEMBER_JOINED,
        organizationId,
        memberId,
        () -> {
          Optional<String> organization = organizationName(organizationId);
          if (organization.isEmpty()) {
            return List.of();
          }
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("organization", EmailParameter.text(organization.get()));
          parameters.put("member", member(memberId));
          parameters.put("role", EmailParameter.fixed(role.databaseValue()));
          parameters.put("time", now());
          parameters.put("link", EmailParameter.link(links.organization(organizationId, MEMBERS)));
          return letters(
              pick(organizationId, List.of(), Set.of(memberId)),
              TemplateId.MEMBER_JOINED,
              parameters);
        });
  }

  /** {@code MEMBER_ROLE_CHANGED}: the affected member and the security group. */
  public void roleChanged(UUID organizationId, UUID memberId, Role from, Role to, UUID actorId) {
    notify(
        EmailKind.MEMBER_ROLE_CHANGED,
        organizationId,
        memberId,
        () -> {
          Optional<String> organization = organizationName(organizationId);
          if (organization.isEmpty()) {
            return List.of();
          }
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("organization", EmailParameter.text(organization.get()));
          parameters.put("member", member(memberId));
          parameters.put("fromRole", EmailParameter.fixed(from.databaseValue()));
          parameters.put("role", EmailParameter.fixed(to.databaseValue()));
          parameters.put("actor", user(actorId));
          parameters.put("time", now());
          parameters.put("link", EmailParameter.link(links.organization(organizationId, MEMBERS)));
          return letters(
              pick(organizationId, List.of(memberId), Set.of()),
              TemplateId.MEMBER_ROLE_CHANGED,
              parameters);
        });
  }

  /**
   * {@code MEMBER_REMOVED}: the removed user gets the variant without the remover's address (review
   * L9), the security group the variant with it.
   */
  public void memberRemoved(UUID organizationId, UUID memberId, Role formerRole, UUID actorId) {
    notify(
        EmailKind.MEMBER_REMOVED,
        organizationId,
        memberId,
        () -> {
          Optional<String> organization = organizationName(organizationId);
          if (organization.isEmpty()) {
            return List.of();
          }
          EmailParameter time = now();
          Map<String, EmailParameter> removed = new HashMap<>();
          removed.put("organization", EmailParameter.text(organization.get()));
          removed.put("role", EmailParameter.fixed(formerRole.databaseValue()));
          removed.put("time", time);
          removed.put("link", EmailParameter.link(links.route("/organizations")));
          Map<String, EmailParameter> group = new HashMap<>(removed);
          group.put("member", member(memberId));
          group.put("actor", user(actorId));
          group.put("link", EmailParameter.link(links.organization(organizationId, MEMBERS)));
          List<Letter> letters = new ArrayList<>();
          for (Recipient recipient : pick(organizationId, List.of(memberId), Set.of())) {
            boolean self = recipient.userId().equals(memberId);
            letters.add(
                new Letter(
                    recipient,
                    self ? TemplateId.MEMBER_REMOVED_SELF : TemplateId.MEMBER_REMOVED,
                    self ? removed : group));
          }
          return letters;
        });
  }

  /** {@code MEMBER_LEFT}: the security group. */
  public void memberLeft(UUID organizationId, UUID memberId, Role formerRole) {
    notify(
        EmailKind.MEMBER_LEFT,
        organizationId,
        memberId,
        () -> {
          Optional<String> organization = organizationName(organizationId);
          if (organization.isEmpty()) {
            return List.of();
          }
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("organization", EmailParameter.text(organization.get()));
          parameters.put("member", member(memberId));
          parameters.put("role", EmailParameter.fixed(formerRole.databaseValue()));
          parameters.put("time", now());
          parameters.put("link", EmailParameter.link(links.organization(organizationId, MEMBERS)));
          return letters(
              pick(organizationId, List.of(), Set.of(memberId)),
              TemplateId.MEMBER_LEFT,
              parameters);
        });
  }

  // ==================== ORGANIZATION ====================

  /**
   * {@code ORGANIZATION_DEACTIVATED}: the security group as it is at the deactivation (memberships
   * stay); the only kind the send-time check allows for a deactivated organization.
   *
   * @param organizationName the name read before the deactivation
   */
  public void organizationDeactivated(
      UUID organizationId,
      String organizationName,
      UUID actorId,
      int revokedApiKeys,
      int revokedInvitations) {
    notify(
        EmailKind.ORGANIZATION_DEACTIVATED,
        organizationId,
        organizationId,
        () -> {
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("organization", EmailParameter.text(organizationName));
          parameters.put("actor", user(actorId));
          parameters.put("time", now());
          parameters.put("apiKeys", EmailParameter.count(revokedApiKeys));
          parameters.put("invitations", EmailParameter.count(revokedInvitations));
          parameters.put("link", EmailParameter.link(links.route("/organizations")));
          return letters(
              pick(organizationId, List.of(), Set.of()),
              TemplateId.ORGANIZATION_DEACTIVATED,
              parameters);
        });
  }

  // ==================== API KEYS AND ENDPOINTS ====================

  /** {@code API_KEY_CREATED}: the acting user and the security group, with the key's prefix. */
  public void apiKeyCreated(UUID organizationId, UUID projectId, UUID apiKeyId, UUID actorId) {
    apiKey(EmailKind.API_KEY_CREATED, organizationId, projectId, apiKeyId, actorId, false);
  }

  /**
   * {@code API_KEY_REVOKED}: the acting user, the key's creator while still a member, and the
   * security group (not the bulk revocation of a deactivation, which its own kind covers).
   */
  public void apiKeyRevoked(UUID organizationId, UUID projectId, UUID apiKeyId, UUID actorId) {
    apiKey(EmailKind.API_KEY_REVOKED, organizationId, projectId, apiKeyId, actorId, true);
  }

  /**
   * {@code ENDPOINT_SIGNING_SECRET_ROTATED}, for console and machine rotations: the security group
   * and, for a console rotation, the acting user. A machine rotation names its API key by prefix.
   *
   * @param endpointUrl the endpoint's stored URL; only its host is rendered (a URL can carry
   *     secrets), parsed inside the notification's failure handling, so an unparsable URL is a
   *     counted notification failure and never fails the rotation (features review L1)
   */
  public void secretRotated(
      UUID organizationId, UUID projectId, UUID endpointId, String endpointUrl, Actor actor) {
    notify(
        EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED,
        organizationId,
        endpointId,
        () -> {
          Optional<String> organization = organizationName(organizationId);
          Optional<Project> project = projects.find(organizationId, projectId);
          if (organization.isEmpty() || project.isEmpty()) {
            return List.of();
          }
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("organization", EmailParameter.text(organization.get()));
          parameters.put("project", EmailParameter.text(project.get().name()));
          parameters.put("endpointId", EmailParameter.fixed(endpointId.toString()));
          parameters.put("host", EmailParameter.host(URI.create(endpointUrl).getHost()));
          parameters.put("actor", actor(organizationId, projectId, actor));
          parameters.put("time", now());
          parameters.put(
              "link",
              EmailParameter.link(
                  links.route("/projects/" + projectId + "/endpoints/" + endpointId)));
          List<UUID> named = actor instanceof UserActor user ? List.of(user.userId()) : List.of();
          return letters(
              pick(organizationId, named, Set.of()),
              TemplateId.ENDPOINT_SIGNING_SECRET_ROTATED,
              parameters);
        });
  }

  // ==================== ACCOUNT ====================

  /**
   * {@code ACCOUNT_DELETION_REQUESTED} to the deleting user's live-confirmed verified address, in
   * transaction 1 of account deletion; the send-time check allows it for a deleted recipient.
   */
  public void accountDeletionRequested(UUID userId, String confirmedAddress) {
    notify(
        EmailKind.ACCOUNT_DELETION_REQUESTED,
        null,
        userId,
        () -> {
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("time", now());
          return letters(
              List.of(new Recipient(userId, confirmedAddress)),
              TemplateId.ACCOUNT_DELETION_REQUESTED,
              parameters);
        });
  }

  // ==================== HELPERS ====================

  private void apiKey(
      EmailKind kind,
      UUID organizationId,
      UUID projectId,
      UUID apiKeyId,
      UUID actorId,
      boolean revoked) {
    notify(
        kind,
        organizationId,
        apiKeyId,
        () -> {
          Optional<String> organization = organizationName(organizationId);
          Optional<Project> project = projects.find(organizationId, projectId);
          Optional<KeyFacts> key = recipients.apiKey(organizationId, projectId, apiKeyId);
          if (organization.isEmpty() || project.isEmpty() || key.isEmpty()) {
            return List.of();
          }
          Map<String, EmailParameter> parameters = new HashMap<>();
          parameters.put("organization", EmailParameter.text(organization.get()));
          parameters.put("project", EmailParameter.text(project.get().name()));
          parameters.put("keyName", EmailParameter.text(key.get().name()));
          parameters.put("keyPrefix", EmailParameter.keyPrefix(key.get().prefix()));
          parameters.put("actor", user(actorId));
          parameters.put("time", now());
          parameters.put("link", EmailParameter.link(links.project(projectId, "api-keys")));
          List<UUID> named = new ArrayList<>();
          named.add(actorId);
          UUID creator = key.get().createdBy();
          if (revoked
              && creator != null
              && memberships.findRole(organizationId, creator).isPresent()) {
            named.add(creator);
          }
          return letters(
              pick(organizationId, named, Set.of()),
              revoked ? TemplateId.API_KEY_REVOKED : TemplateId.API_KEY_CREATED,
              parameters);
        });
  }

  /**
   * Runs {@code plan} (the lookups) and queues its letters, never failing the caller: everything
   * runs in a savepoint, and any failure is counted and logged without an address.
   */
  private void notify(
      EmailKind kind, UUID organizationId, UUID subjectId, Supplier<List<Letter>> plan) {
    try {
      savepoint.executeWithoutResult(status -> {
        List<Letter> letters = plan.get();
        if (letters.isEmpty()) {
          return;
        }
        // Rendered (and validated) before any insert (D-E29)
        UUID eventId = UUID.randomUUID();
        List<QueuedEmail> queued = new ArrayList<>(letters.size());
        for (Letter letter : letters) {
          if (!EmailAddresses.isValid(letter.recipient().address())) {
            // One recipient whose stored address cannot be mailed is skipped and counted; the
            // event's other recipients are still notified (features review L2)
            emails.notificationFailed(
                kind,
                organizationId,
                new IllegalArgumentException("A recipient's stored address cannot be mailed"));
            continue;
          }
          queued.add(
              new QueuedEmail(
                  kind,
                  organizationId,
                  letter.recipient().userId(),
                  subjectId,
                  null,
                  kind.name() + ":" + eventId + ":" + letter.recipient().userId(),
                  composer.compose(
                      letter.template(), letter.recipient().address(), letter.parameters()),
                  null,
                  null));
        }
        if (queued.isEmpty()) {
          return;
        }
        List<UUID> allowed =
            emails.securityCapAllowed(
                kind, organizationId, queued.stream().map(QueuedEmail::recipientUserId).toList());
        queued.stream()
            .filter(email -> allowed.contains(email.recipientUserId()))
            .forEach(emails::enqueueBestEffort);
      });
    } catch (RuntimeException failure) {
      emails.notificationFailed(kind, organizationId, failure);
    }
  }

  /**
   * The recipients: the eligible users of {@code named} first, in that order, then the security
   * group, each user once, none of {@code excluded}, at most {@code limits.recipients-per-event}.
   */
  private List<Recipient> pick(UUID organizationId, Collection<UUID> named, Set<UUID> excluded) {
    int limit = properties.limits().recipientsPerEvent();
    Map<UUID, Recipient> chosen = new LinkedHashMap<>();
    List<UUID> wanted = named.stream().filter(id -> !excluded.contains(id)).distinct().toList();
    for (Recipient recipient : recipients.eligibleUsers(wanted)) {
      chosen.putIfAbsent(recipient.userId(), recipient);
    }
    for (Recipient recipient : recipients.securityGroup(organizationId, limit)) {
      if (!excluded.contains(recipient.userId())) {
        chosen.putIfAbsent(recipient.userId(), recipient);
      }
    }
    return chosen.values().stream().limit(limit).toList();
  }

  private static List<Letter> letters(
      List<Recipient> recipients, TemplateId template, Map<String, EmailParameter> parameters) {
    return recipients.stream()
        .map(recipient -> new Letter(recipient, template, parameters))
        .toList();
  }

  private Optional<String> organizationName(UUID organizationId) {
    return organizations.findActive(organizationId).map(Organization::name);
  }

  private EmailParameter member(UUID userId) {
    return EmailParameter.text(recipients.displayEmail(userId).orElse(FORMER_MEMBER));
  }

  private EmailParameter user(UUID userId) {
    return EmailParameter.text(recipients.displayEmail(userId).orElse(UNKNOWN_ACTOR));
  }

  /** A user by stored email; an API key as {@code API key hr_live_<prefix>} (Section 8.5). */
  private EmailParameter actor(UUID organizationId, UUID projectId, Actor actor) {
    return switch (actor) {
      case UserActor user -> user(user.userId());
      case ApiKeyActor key ->
          recipients
              .apiKey(organizationId, projectId, key.apiKeyId())
              .map(facts -> EmailParameter.keyPrefix(facts.prefix()).text())
              .map(prefix -> EmailParameter.fixed("API key hr_live_" + prefix))
              .orElse(EmailParameter.fixed("An API key"));
    };
  }

  private EmailParameter now() {
    return EmailParameter.time(clock.instant());
  }

  /** One mail of an event. */
  private record Letter(
      Recipient recipient, TemplateId template, Map<String, EmailParameter> parameters) {}
}
