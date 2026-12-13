package com.hookrelay.notification.template;

import com.hookrelay.notification.domain.EmailAddresses;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A typed template parameter ({@code docs/EMAIL_PLAN.md} Section 8.3): each type decides how its
 * value appears in a subject, in the plain-text part and in the HTML part. No parameter can add a
 * line break or a control character to any part, and every HTML form is escaped.
 */
public sealed interface EmailParameter {

  /** Longest user-controlled value in a subject, in code points. */
  int SUBJECT_VALUE_LENGTH = 60;

  /** Longest user-controlled value in a body, in code points. */
  int BODY_VALUE_LENGTH = 200;

  /** The form in a subject (single line, short). */
  String subject();

  /** The form in the plain-text part. */
  String text();

  /** The form in the HTML part, escaped. */
  String html();

  /** Whether this parameter carries a secret (the accept link); never logged by anyone. */
  default boolean secret() {
    return false;
  }

  /**
   * User-controlled text (an organization, project, key or member name): sanitized to one line and
   * isolated with {@code <bdi>} in HTML, so a right-to-left name cannot reorder the sentence.
   */
  static EmailParameter text(String value) {
    return new UserText(Objects.requireNonNull(value, "value"));
  }

  /** A fixed phrase of the application (a role's label, a count). */
  static EmailParameter fixed(String value) {
    return new Fixed(Objects.requireNonNull(value, "value"));
  }

  /** A validated address. */
  static EmailParameter email(String address) {
    EmailAddresses.requireValid(address, "address");
    return new UserText(address);
  }

  /** An instant, as {@code yyyy-MM-dd HH:mm UTC}. */
  static EmailParameter time(Instant instant) {
    return new Fixed(Time.FORMAT.format(Objects.requireNonNull(instant, "instant")));
  }

  /** A count. */
  static EmailParameter count(long count) {
    return new Fixed(Long.toString(count));
  }

  /**
   * An API key's public prefix: 4 to 16 letters and digits ({@code ApiKeyFormat.PREFIX}; generated
   * keys have twelve).
   */
  static EmailParameter keyPrefix(String prefix) {
    if (prefix == null || !Formats.KEY_PREFIX.matcher(prefix).matches()) {
      throw new IllegalArgumentException("A key prefix is 4 to 16 letters and digits");
    }
    return new Fixed(prefix);
  }

  /** A host name only (no path, query or user information: a URL can carry secrets). */
  static EmailParameter host(String host) {
    if (host == null || !Formats.HOST.matcher(host).matches()) {
      throw new IllegalArgumentException("A host is a DNS name or an address literal");
    }
    return new Fixed(host.toLowerCase(Locale.ROOT));
  }

  /** A link built by {@link DashboardLinks}. */
  static EmailParameter link(DashboardLinks.Link link) {
    return new Link(Objects.requireNonNull(link, "link").url(), link.secret());
  }

  /** User text. */
  record UserText(String value) implements EmailParameter {

    @Override
    public String subject() {
      return SingleLine.sanitize(value, SUBJECT_VALUE_LENGTH);
    }

    @Override
    public String text() {
      return SingleLine.sanitize(value, BODY_VALUE_LENGTH);
    }

    @Override
    public String html() {
      return "<bdi>" + Html.escape(text()) + "</bdi>";
    }

    @Override
    public String toString() {
      return "UserText[redacted]";
    }
  }

  /** A fixed phrase. */
  record Fixed(String value) implements EmailParameter {

    @Override
    public String subject() {
      return SingleLine.sanitize(value, SUBJECT_VALUE_LENGTH);
    }

    @Override
    public String text() {
      return SingleLine.sanitize(value, BODY_VALUE_LENGTH);
    }

    @Override
    public String html() {
      return Html.escape(text());
    }
  }

  /** An absolute link on the dashboard's origin; in HTML it is attribute-escaped. */
  record Link(String url, boolean secret) implements EmailParameter {

    @Override
    public String subject() {
      throw new IllegalStateException("A link never appears in a subject");
    }

    @Override
    public String text() {
      return url;
    }

    @Override
    public String html() {
      return Html.escape(url);
    }

    @Override
    public String toString() {
      return "Link[redacted]";
    }
  }

  /** The time format. */
  final class Time {

    static final DateTimeFormatter FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private Time() {}
  }

  /** The shapes of the checked parameters. */
  final class Formats {

    static final Pattern KEY_PREFIX = Pattern.compile("[A-Za-z0-9]{4,16}");
    static final Pattern HOST =
        Pattern.compile(
            "(?i)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*"
                + "|\\[[0-9a-f:.]{2,45}\\]|[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");

    private Formats() {}
  }
}
