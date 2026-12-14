package com.hookrelay.notification.infrastructure.capture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.notification.application.OutgoingEmail;
import com.hookrelay.notification.application.SendOutcome;
import com.hookrelay.notification.domain.EmailEnvelope;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests of {@link CaptureEmailSender}: local files, owner-only, bounded, never in prod. */
class CaptureEmailSenderTest {

  @TempDir Path directory;

  @Test
  void givenCapturedMessage_whenWritten_thenTextAndHtmlFilesHoldTheMessage() throws IOException {
    // Given
    CaptureEmailSender sender = new CaptureEmailSender(directory.resolve("mail"), 10, false);
    UUID id = UUID.randomUUID();

    // When
    SendOutcome outcome = sender.send(email(id));

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.Accepted("capture-" + id));
    Path text = directory.resolve("mail").resolve(id + ".txt");
    assertThat(Files.readString(text))
        .contains("To: invitee@example.com")
        .contains("Subject: Join Acme")
        .contains("https://app.example.com/invitations/accept#token=hri_x");
    assertThat(Files.readString(directory.resolve("mail").resolve(id + ".html")))
        .isEqualTo("<p>Join</p>");
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(text)))
          .isEqualTo("rw-------");
    }
  }

  @Test
  void givenMaxFilesReached_whenCaptured_thenOldestMessageDeleted() throws IOException {
    // Given
    CaptureEmailSender sender = new CaptureEmailSender(directory, 2, false);
    UUID oldest = UUID.randomUUID();
    sender.send(email(oldest));
    Files.setLastModifiedTime(
        directory.resolve(oldest + ".txt"), FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
    UUID second = UUID.randomUUID();
    sender.send(email(second));

    // When
    UUID third = UUID.randomUUID();
    sender.send(email(third));

    // Then
    try (Stream<Path> files = Files.list(directory)) {
      assertThat(files.map(path -> path.getFileName().toString()).sorted().toList())
          .containsExactlyInAnyOrderElementsOf(
              List.of(second + ".txt", second + ".html", third + ".txt", third + ".html"));
    }
  }

  @Test
  void givenProdProfile_whenCaptureSenderCreated_thenRefused() {
    // When / Then
    assertThatThrownBy(() -> new CaptureEmailSender(directory, 10, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("prod");
  }

  private static OutgoingEmail email(UUID id) {
    return new OutgoingEmail(
        id,
        new EmailEnvelope(
            "notifications@notify.example.com",
            "HookRelay",
            null,
            "invitee@example.com",
            "Join Acme",
            "Open https://app.example.com/invitations/accept#token=hri_x",
            "<p>Join</p>",
            List.of()));
  }
}
