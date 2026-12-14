package com.hookrelay.notification.domain;

/**
 * The shape of an address HookRelay sends to or from ({@code docs/EMAIL_PLAN.md} Section 8.3,
 * threat T3): 3 to 320 printable ASCII characters without white space, exactly one {@code @} with
 * characters on both sides, and none of the structural characters {@value #STRUCTURAL} that could
 * turn one address into a list, a display name or a comment in a mail header. Messages that name
 * the rule never contain the address.
 */
public final class EmailAddresses {

  /** Shortest address, in characters. */
  public static final int MIN_LENGTH = 3;

  /** Longest address, in characters (the {@code email_messages.recipient_address} column). */
  public static final int MAX_LENGTH = 320;

  /** Characters with a meaning in address headers that an address may not contain here. */
  public static final String STRUCTURAL = ",;<>\"()[]\\:";

  private EmailAddresses() {}

  /** Whether {@code address} has the shape described above. */
  public static boolean isValid(String address) {
    if (address == null || address.length() < MIN_LENGTH || address.length() > MAX_LENGTH) {
      return false;
    }
    int at = -1;
    for (int index = 0; index < address.length(); index++) {
      char character = address.charAt(index);
      if (character < 0x21 || character > 0x7E || STRUCTURAL.indexOf(character) >= 0) {
        return false;
      }
      if (character == '@') {
        if (at >= 0) {
          return false;
        }
        at = index;
      }
    }
    return at > 0 && at < address.length() - 1;
  }

  /**
   * Returns {@code address} when it is valid.
   *
   * @param what the field's name for the message, for example {@code "to"}
   * @throws IllegalArgumentException naming {@code what}, never the address
   */
  public static String requireValid(String address, String what) {
    if (!isValid(address)) {
      throw new IllegalArgumentException(what + " must be a valid email address");
    }
    return address;
  }
}
