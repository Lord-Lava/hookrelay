package com.hookrelay.notification.domain;

import java.util.regex.Pattern;

/**
 * A bounded provider tag of a message ({@code docs/EMAIL_PLAN.md} Section 8.3): name and value of 1
 * to 256 ASCII letters, digits, {@code _} or {@code -} (Resend's rule for tags, Section 17). Tags
 * carry only fixed vocabulary, such as the kind and the environment, never personal data.
 *
 * @param name the tag's name
 * @param value the tag's value
 */
public record EmailTag(String name, String value) {

  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,256}");

  public EmailTag {
    if (name == null || !TOKEN.matcher(name).matches()) {
      throw new IllegalArgumentException("An email tag name must be 1 to 256 of [A-Za-z0-9_-]");
    }
    if (value == null || !TOKEN.matcher(value).matches()) {
      throw new IllegalArgumentException("An email tag value must be 1 to 256 of [A-Za-z0-9_-]");
    }
  }
}
