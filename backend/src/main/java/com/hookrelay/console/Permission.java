package com.hookrelay.console;

/**
 * A named capability that a console route requires ({@code docs/AUTH_PLAN.md} Section 6.1, step
 * A.3; ADR-030). Roles map to sets of permissions in code ({@link Role#permissions()}); a route
 * declares the one it needs with {@link ConsolePermission}. The billing permissions are used from
 * Phase B ({@code docs/BILLING_PLAN.md}).
 */
public enum Permission {
  ORG_READ,
  ORG_UPDATE,
  ORG_DEACTIVATE,
  MEMBER_READ,
  MEMBER_MANAGE,
  INVITATION_MANAGE,
  AUDIT_READ,
  PROJECT_READ,
  PROJECT_MANAGE,
  API_KEY_READ,
  API_KEY_MANAGE,
  ENDPOINT_READ,
  ENDPOINT_WRITE,
  EVENT_READ,
  DELIVERY_READ,
  DELIVERY_REPLAY,
  USAGE_READ,
  BILLING_READ,
  BILLING_MANAGE
}
