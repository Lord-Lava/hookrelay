package com.hookrelay.organization.domain;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * The advisory-lock key of a normalized email address ({@code docs/AUTH_PLAN.md} step A.4, H.1
 * "Address serialization"; ADR-030 amendment). Invitation creation and, from step A.7, the deletion
 * of an account whose verified address is confirmed take {@code pg_advisory_xact_lock(key)} on the
 * same address, so an invitation to an address whose verified account is being deleted waits for
 * the deletion and then sees its committed state.
 *
 * <p>The key is the first eight bytes, big-endian, of the SHA-256 of the address's UTF-8 bytes, as
 * a signed 64-bit value. Two addresses that share a key only serialize each other; nothing else
 * follows from a collision. The address is not stored in the lock.
 */
public final class InvitationAddressLock {

  private InvitationAddressLock() {}

  /**
   * The key of {@code normalizedEmail}.
   *
   * @param normalizedEmail the address exactly as {@code email_normalized} stores it (lower case)
   */
  public static long key(String normalizedEmail) {
    Objects.requireNonNull(normalizedEmail, "normalizedEmail");
    byte[] digest = sha256().digest(normalizedEmail.getBytes(StandardCharsets.UTF_8));
    return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException("SHA-256 is not available", missing);
    }
  }
}
