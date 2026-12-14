package com.hookrelay.testsupport.email;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Email settings of Spring integration tests that exercise the invitation flow ({@code
 * docs/EMAIL_PLAN.md} E3): since invitations are delivered by email only, a context that creates
 * and then accepts an invitation enables email, so the encrypted envelope (and the token in it) is
 * stored and {@link InvitationMailbox} can read it. The capture provider writes to a temporary
 * directory and the dispatch loop is not scheduled: such a test never sends a request anywhere.
 */
public final class EmailContexts {

  private EmailContexts() {}

  /** Enables email with the capture provider in a fresh temporary directory, loop unscheduled. */
  public static void enableCapture(DynamicPropertyRegistry registry) {
    Path directory;
    try {
      directory = Files.createTempDirectory("hookrelay-email-capture-test");
    } catch (IOException failed) {
      throw new UncheckedIOException(failed);
    }
    String prefix = "hookrelay.notification.email.";
    registry.add(prefix + "enabled", () -> "true");
    registry.add(prefix + "provider", () -> "capture");
    registry.add(prefix + "capture.directory", directory::toString);
    registry.add(prefix + "from-address", () -> EmailFixtures.FROM);
    registry.add(prefix + "worker.scheduling-enabled", () -> "false");
  }
}
