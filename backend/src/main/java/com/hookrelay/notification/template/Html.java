package com.hookrelay.notification.template;

/**
 * HTML escaping of every interpolated value ({@code docs/EMAIL_PLAN.md} Section 8.3): {@code &},
 * {@code <}, {@code >}, {@code "} and {@code '}, so a value is safe both as element content and
 * inside a double- or single-quoted attribute.
 */
public final class Html {

  private Html() {}

  /** {@code value} with the five HTML-significant characters replaced by their references. */
  public static String escape(String value) {
    StringBuilder escaped = new StringBuilder(value.length() + 16);
    for (int index = 0; index < value.length(); index++) {
      char character = value.charAt(index);
      switch (character) {
        case '&' -> escaped.append("&amp;");
        case '<' -> escaped.append("&lt;");
        case '>' -> escaped.append("&gt;");
        case '"' -> escaped.append("&quot;");
        case '\'' -> escaped.append("&#39;");
        default -> escaped.append(character);
      }
    }
    return escaped.toString();
  }
}
