package com.hookrelay.auth.user;

import java.io.Serial;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The user is the only owner of active organizations, so the account cannot be deleted yet ({@code
 * docs/AUTH_PLAN.md} step A.7, F and H.1): 409 {@code urn:hookrelay:problem:last-owner} with the
 * fixed detail {@value #DETAIL} and the extension {@code organizationIds}, the organizations whose
 * ownership the user must transfer first ({@code ApiExceptionHandler}). Nothing was changed.
 */
public class AccountDeletionBlockedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL =
      "Transfer the ownership of these organizations before deleting the account.";

  @Serial private static final long serialVersionUID = 1L;

  /** Not serialized: the exception never leaves the request that raised it. */
  private final transient List<UUID> organizationIds;

  /**
   * @param organizationIds the active organizations the user is the only owner of; not empty
   */
  public AccountDeletionBlockedException(List<UUID> organizationIds) {
    super(DETAIL);
    Objects.requireNonNull(organizationIds, "organizationIds");
    if (organizationIds.isEmpty()) {
      throw new IllegalArgumentException("At least one organization blocks the deletion");
    }
    this.organizationIds = List.copyOf(organizationIds);
  }

  /** The organizations whose ownership the user must transfer, sorted. */
  public List<UUID> organizationIds() {
    return organizationIds;
  }
}
