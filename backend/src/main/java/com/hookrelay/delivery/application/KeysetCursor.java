package com.hookrelay.delivery.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The opaque keyset cursors of the delivery read API (ADR-023): the position of the last row of a
 * page, bound to the scope the page was read in.
 *
 * <p>A cursor is the base64url encoding, without padding, of an ASCII text. A delivery position is
 * {@code <epochSecond>.<nanoOfSecond, 9 digits>|<uuid>|<binding>}, the {@code created_at} and
 * {@code id} of the last delivery of a page; an attempt or cycle position is {@code
 * <number>|<binding>}, the last {@code attempt_number} or {@code cycle_number}. The binding is the
 * first 16 hexadecimal digits of the SHA-256 of the {@link #scope scope}: the kind of list, the
 * authenticated project and every filter value. Decoding is strict: anything but the exact text
 * this class writes for the expected scope, including a cursor of another project, another filter
 * set or another delivery, is an {@link InvalidCursorException}.
 *
 * <p>The binding is a consistency check, not a signature: the cursor is not secret and carries no
 * authority. Tenancy is always the {@code project_id} predicate of the SQL, bound separately, so a
 * forged position can only select rows of the caller's own project.
 */
public final class KeysetCursor {

  /** Longest cursor accepted, in characters; every cursor this class writes is shorter. */
  static final int MAX_LENGTH = 128;

  /** The latest {@code created_at} a delivery position may carry: 9999-12-31T23:59:59Z. */
  static final long MAX_EPOCH_SECOND = 253_402_300_799L;

  /** Hexadecimal digits of the scope digest a cursor carries (64 bits). */
  private static final int BINDING_DIGITS = 16;

  private static final Pattern ALPHABET = Pattern.compile("[A-Za-z0-9_-]{1," + MAX_LENGTH + "}");
  private static final Pattern DELIVERY_POSITION =
      Pattern.compile(
          "(\\d{1,19})\\.(\\d{9})"
              + "\\|([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
              + "\\|([0-9a-f]{16})");
  private static final Pattern SEQUENCE_POSITION = Pattern.compile("(\\d{1,9})\\|([0-9a-f]{16})");
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

  private KeysetCursor() {}

  /** The {@code (created_at, id)} of the last delivery of a page. */
  public record DeliveryPosition(Instant createdAt, UUID id) {
    public DeliveryPosition {
      Objects.requireNonNull(createdAt, "createdAt");
      Objects.requireNonNull(id, "id");
    }
  }

  /** The last {@code attempt_number} or {@code cycle_number} of a page. */
  public record SequencePosition(int number) {
    public SequencePosition {
      if (number < 0) {
        throw new IllegalArgumentException("A sequence position is never negative");
      }
    }
  }

  /**
   * The scope a cursor is bound to: {@code kind} and {@code parts} (the project and every filter
   * value; {@code null} for an absent filter) joined by line feeds. No part contains a line feed:
   * they are UUIDs, enum names and ISO-8601 instants.
   */
  public static String scope(String kind, Object... parts) {
    StringJoiner joined = new StringJoiner("\n").add(kind);
    for (Object part : parts) {
      joined.add(part == null ? "" : part.toString());
    }
    return joined.toString();
  }

  public static String encode(DeliveryPosition position, String scope) {
    long epochSecond = position.createdAt().getEpochSecond();
    if (epochSecond < 0 || epochSecond > MAX_EPOCH_SECOND) {
      throw new IllegalArgumentException("A delivery position lies between 1970 and 9999");
    }
    return encodeText(
        epochSecond
            + "."
            + String.format(Locale.ROOT, "%09d", position.createdAt().getNano())
            + "|"
            + position.id()
            + "|"
            + binding(scope));
  }

  public static String encode(SequencePosition position, String scope) {
    return encodeText(position.number() + "|" + binding(scope));
  }

  /**
   * @throws InvalidCursorException unless {@code cursor} is exactly what {@link
   *     #encode(DeliveryPosition, String)} writes for a position and {@code scope}
   */
  public static DeliveryPosition decodeDelivery(String cursor, String scope) {
    Matcher text = DELIVERY_POSITION.matcher(decodeText(cursor));
    if (!text.matches()) {
      throw new InvalidCursorException();
    }
    requireBinding(text.group(4), scope);
    DeliveryPosition position;
    try {
      long epochSecond = Long.parseLong(text.group(1));
      if (epochSecond > MAX_EPOCH_SECOND) {
        throw new InvalidCursorException();
      }
      position =
          new DeliveryPosition(
              Instant.ofEpochSecond(epochSecond, Integer.parseInt(text.group(2))),
              UUID.fromString(text.group(3)));
    } catch (IllegalArgumentException exception) {
      throw new InvalidCursorException();
    }
    return requireCanonical(cursor, position, encode(position, scope));
  }

  /**
   * @throws InvalidCursorException unless {@code cursor} is exactly what {@link
   *     #encode(SequencePosition, String)} writes for a position and {@code scope}
   */
  public static SequencePosition decodeSequence(String cursor, String scope) {
    Matcher text = SEQUENCE_POSITION.matcher(decodeText(cursor));
    if (!text.matches()) {
      throw new InvalidCursorException();
    }
    requireBinding(text.group(2), scope);
    SequencePosition position = new SequencePosition(Integer.parseInt(text.group(1)));
    return requireCanonical(cursor, position, encode(position, scope));
  }

  private static String encodeText(String text) {
    return ENCODER.encodeToString(text.getBytes(StandardCharsets.US_ASCII));
  }

  /** The text of {@code cursor}; any character outside base64url or any bad length is invalid. */
  private static String decodeText(String cursor) {
    if (cursor == null || !ALPHABET.matcher(cursor).matches()) {
      throw new InvalidCursorException();
    }
    try {
      return new String(DECODER.decode(cursor), StandardCharsets.US_ASCII);
    } catch (IllegalArgumentException exception) {
      throw new InvalidCursorException();
    }
  }

  private static void requireBinding(String binding, String scope) {
    if (!MessageDigest.isEqual(
        binding.getBytes(StandardCharsets.US_ASCII),
        binding(scope).getBytes(StandardCharsets.US_ASCII))) {
      throw new InvalidCursorException();
    }
  }

  /**
   * Rejects a cursor that decodes to a valid position but is not the canonical text for it (leading
   * zeros, or base64 padding bits that another cursor leaves clear), so each position has exactly
   * one cursor.
   */
  private static <T> T requireCanonical(String cursor, T position, String canonical) {
    if (!canonical.equals(cursor)) {
      throw new InvalidCursorException();
    }
    return position;
  }

  private static String binding(String scope) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest).substring(0, BINDING_DIGITS);
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }
}
