package com.hookrelay.common;

/**
 * Which code points a name shown to other users may hold (display names, organization, project and
 * API-key names; PR #48 review, comment 19). Member lists, the audit view and invitation responses
 * show these names to other members, so a character that is invisible or changes how text around it
 * is displayed could spoof another name: control characters (Cc), format characters (Cf, among them
 * the bidirectional overrides U+202A to U+202E, the isolates U+2066 to U+2069 and the zero-width
 * space U+200B), private-use code points (Co), whose rendering no standard fixes, unassigned code
 * points (Cn), and unpaired surrogates (Cs). The zero-width non-joiner U+200C and joiner U+200D are
 * the exception among the format characters: correct spelling in Indic scripts and Persian, and
 * emoji sequences, need them, and they cannot reorder or hide the text around them.
 */
public final class DisplayText {

  private static final int ZERO_WIDTH_NON_JOINER = 0x200C;
  private static final int ZERO_WIDTH_JOINER = 0x200D;

  private DisplayText() {}

  /** Whether {@code codePoint} may appear in a displayed name. */
  public static boolean displayable(int codePoint) {
    if (codePoint == ZERO_WIDTH_NON_JOINER || codePoint == ZERO_WIDTH_JOINER) {
      return true;
    }
    return switch (Character.getType(codePoint)) {
      case Character.CONTROL,
          Character.FORMAT,
          Character.PRIVATE_USE,
          Character.UNASSIGNED,
          Character.SURROGATE ->
          false;
      default -> true;
    };
  }

  /** Whether every code point of {@code text} may appear in a displayed name. */
  public static boolean displayable(String text) {
    return text.codePoints().allMatch(DisplayText::displayable);
  }
}
