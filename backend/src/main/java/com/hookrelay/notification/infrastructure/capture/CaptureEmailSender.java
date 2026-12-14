package com.hookrelay.notification.infrastructure.capture;

import com.hookrelay.notification.application.EmailSender;
import com.hookrelay.notification.application.OutgoingEmail;
import com.hookrelay.notification.application.SendOutcome;
import com.hookrelay.notification.domain.EmailEnvelope;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The local-development and test sender ({@code docs/EMAIL_PLAN.md} Section 11, decision D-E18):
 * writes each message as {@code <message-id>.txt} (headers and the text part) and {@code
 * <message-id>.html} into one directory instead of sending it, so a developer can follow an
 * invitation link without a provider. Files are owner-only where the file system supports it, at
 * most 64 KiB each, and at most {@code maxFiles} messages are kept (the oldest are deleted).
 *
 * <p>It never logs an address, a subject, a link or a body, only the message ID. It refuses to
 * exist under the {@code prod} profile; {@code ProductionConfigurationGuard} refuses the provider
 * there as well ({@code CFG-EMAIL-PROVIDER}).
 */
public final class CaptureEmailSender implements EmailSender {

  /** The {@code email_messages.provider} value of this sender. */
  public static final String PROVIDER = "capture";

  private static final Logger LOG = LoggerFactory.getLogger(CaptureEmailSender.class);
  private static final Set<PosixFilePermission> OWNER_ONLY =
      PosixFilePermissions.fromString("rw-------");
  private static final String TEXT_SUFFIX = ".txt";
  private static final String HTML_SUFFIX = ".html";

  private final Path directory;
  private final int maxFiles;

  /**
   * @param directory where messages are written; created when missing
   * @param maxFiles the most messages kept
   * @param productionProfileActive whether the {@code prod} profile is active
   * @throws IllegalStateException under the {@code prod} profile
   */
  public CaptureEmailSender(Path directory, int maxFiles, boolean productionProfileActive) {
    if (productionProfileActive) {
      throw new IllegalStateException(
          "The capture email sender must not run under the prod profile");
    }
    if (maxFiles < 1) {
      throw new IllegalArgumentException("maxFiles must be positive");
    }
    this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath();
    this.maxFiles = maxFiles;
  }

  @Override
  public String provider() {
    return PROVIDER;
  }

  @Override
  public SendOutcome send(OutgoingEmail email) {
    String name = email.messageId().toString();
    try {
      Files.createDirectories(directory);
      write(name + TEXT_SUFFIX, textFile(email.envelope()));
      write(name + HTML_SUFFIX, email.envelope().html());
      prune();
    } catch (IOException failed) {
      throw new UncheckedIOException("The capture directory is not writable", failed);
    }
    LOG.info("Captured email message {}", email.messageId());
    return new SendOutcome.Accepted(PROVIDER + "-" + name);
  }

  private static String textFile(EmailEnvelope envelope) {
    StringBuilder text = new StringBuilder();
    text.append("From: ")
        .append(envelope.fromName())
        .append(" <")
        .append(envelope.fromAddress())
        .append(">\n");
    if (envelope.replyTo() != null) {
      text.append("Reply-To: ").append(envelope.replyTo()).append('\n');
    }
    text.append("To: ").append(envelope.to()).append('\n');
    text.append("Subject: ").append(envelope.subject()).append("\n\n");
    text.append(envelope.text());
    return text.toString();
  }

  private void write(String fileName, String content) throws IOException {
    Path target = directory.resolve(fileName);
    Path staged = directory.resolve(fileName + ".tmp");
    Files.writeString(staged, content, StandardCharsets.UTF_8);
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(staged, OWNER_ONLY);
    }
    try {
      Files.move(
          staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException notAtomic) {
      Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** Deletes the oldest messages beyond {@code maxFiles} (both files of a message go together). */
  private void prune() throws IOException {
    List<Path> texts = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, "*" + TEXT_SUFFIX)) {
      entries.forEach(texts::add);
    }
    if (texts.size() <= maxFiles) {
      return;
    }
    texts.sort(Comparator.comparing(CaptureEmailSender::modified));
    for (Path text : texts.subList(0, texts.size() - maxFiles)) {
      String base = text.getFileName().toString();
      base = base.substring(0, base.length() - TEXT_SUFFIX.length());
      Files.deleteIfExists(text);
      Files.deleteIfExists(directory.resolve(base + HTML_SUFFIX));
    }
  }

  private static long modified(Path path) {
    try {
      return Files.getLastModifiedTime(path).toMillis();
    } catch (IOException gone) {
      return Long.MIN_VALUE;
    }
  }
}
