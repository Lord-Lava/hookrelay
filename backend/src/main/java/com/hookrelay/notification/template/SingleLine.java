package com.hookrelay.notification.template;

import com.hookrelay.common.DisplayText;
import java.text.Normalizer;

/**
 * The single-line form of a value ({@code docs/EMAIL_PLAN.md} Section 8.3): CR, LF and every code
 * point {@link DisplayText#displayable(int)} refuses (control, format including the bidirectional
 * overrides and isolates, private use, unassigned, surrogates) are removed, white space runs
 * collapse to one space, the result is NFC-normalized and cut to a number of code points with an
 * ellipsis. Names are already restricted at input; this is the second layer for older or
 * operator-written rows.
 */
public final class SingleLine {

  /** The ellipsis that ends a truncated value. */
  public static final String ELLIPSIS = "…";

  private SingleLine() {}

  /**
   * The sanitized form of {@code value}, at most {@code maxCodePoints} code points.
   *
   * @throws IllegalArgumentException when {@code maxCodePoints} is below 2
   */
  public static String sanitize(String value, int maxCodePoints) {
    if (maxCodePoints < 2) {
      throw new IllegalArgumentException("maxCodePoints must be at least 2");
    }
    StringBuilder kept = new StringBuilder(value.length());
    boolean space = false;
    for (int offset = 0; offset < value.length(); ) {
      int codePoint = value.codePointAt(offset);
      offset += Character.charCount(codePoint);
      if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
        space = !kept.isEmpty();
        continue;
      }
      if (!DisplayText.displayable(codePoint)) {
        continue;
      }
      if (space) {
        kept.append(' ');
        space = false;
      }
      kept.appendCodePoint(codePoint);
    }
    String normalized = Normalizer.normalize(kept, Normalizer.Form.NFC);
    if (normalized.codePointCount(0, normalized.length()) <= maxCodePoints) {
      return normalized;
    }
    int end = normalized.offsetByCodePoints(0, maxCodePoints - 1);
    return normalized.substring(0, end).stripTrailing() + ELLIPSIS;
  }
}
