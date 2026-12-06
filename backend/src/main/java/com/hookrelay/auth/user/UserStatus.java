package com.hookrelay.auth.user;

/**
 * Lifecycle of a dashboard user ({@code users.status}); only {@link #ACTIVE} users use the console.
 */
public enum UserStatus {
  ACTIVE,
  DELETION_PENDING,
  DELETED
}
