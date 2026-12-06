package com.hookrelay.organization.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Who performed an audited mutation ({@code organization_audit_events.actor_type} and {@code
 * actor_user_id}, ADR-031): a dashboard user, the operator (SQL runbook) or the system (a scheduled
 * job). Only a user actor carries a user ID, as the table's CHECK requires.
 *
 * @param type the kind of actor
 * @param userId the acting user for {@link Type#USER}, null otherwise
 */
public record AuditActor(Type type, UUID userId) {

  public AuditActor {
    Objects.requireNonNull(type, "type");
    if ((type == Type.USER) != (userId != null)) {
      throw new IllegalArgumentException("Exactly a user actor carries a user ID");
    }
  }

  /** A dashboard user. */
  public static AuditActor user(UUID userId) {
    return new AuditActor(Type.USER, Objects.requireNonNull(userId, "userId"));
  }

  /** The operator, acting through a documented SQL procedure. */
  public static AuditActor operator() {
    return new AuditActor(Type.OPERATOR, null);
  }

  /** The system, for example a scheduled job. */
  public static AuditActor system() {
    return new AuditActor(Type.SYSTEM, null);
  }

  /** The kind of actor, as stored. */
  public enum Type {
    USER,
    OPERATOR,
    SYSTEM
  }
}
