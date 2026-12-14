package com.hookrelay.common;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * The default name of this process as a lease owner or consumer instance: {@code <hostname>-<pid>},
 * at most {@value #MAX_LENGTH} characters of {@code [A-Za-z0-9._:-]}. Shared by the delivery
 * dispatcher, the fan-out consumer and the email dispatch loop.
 */
public final class InstanceIds {

  /** The longest instance ID a lease column holds. */
  public static final int MAX_LENGTH = 80;

  private InstanceIds() {}

  /**
   * {@code <hostname>-<pid>}: the host name from {@code HOSTNAME} (set in containers) or the local
   * host lookup, with every character outside {@code [A-Za-z0-9._:-]} replaced by {@code -} and
   * shortened so that the result fits {@value #MAX_LENGTH} characters.
   */
  public static String defaultInstanceId() {
    String pidSuffix = "-" + ProcessHandle.current().pid();
    String host = sanitize(hostName());
    int room = MAX_LENGTH - pidSuffix.length();
    return (host.length() > room ? host.substring(0, room) : host) + pidSuffix;
  }

  private static String hostName() {
    String fromEnvironment = System.getenv("HOSTNAME");
    if (fromEnvironment != null && !fromEnvironment.isBlank()) {
      return fromEnvironment;
    }
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "unknown-host";
    }
  }

  private static String sanitize(String host) {
    String sanitized = host.replaceAll("[^A-Za-z0-9._:-]", "-");
    return sanitized.isEmpty() ? "unknown-host" : sanitized;
  }
}
