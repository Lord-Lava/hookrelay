package com.hookrelay.endpoint.application;

import com.hookrelay.endpoint.application.SigningSecretReencryptionService.Report;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Runs the signing-secret re-encryption job once after startup when {@code
 * hookrelay.signing.reencrypt-on-startup} ({@code SIGNING_REENCRYPT_ON_STARTUP}) is {@code true}.
 * Off by default. The job runs on the startup thread, not on a scheduler thread, and a failure
 * never stops the application: every committed batch stays re-encrypted and the next run resumes.
 */
@Component
@Order(SigningSecretReencryptionRunner.ORDER)
@ConditionalOnProperty(name = "hookrelay.signing.reencrypt-on-startup", havingValue = "true")
public class SigningSecretReencryptionRunner implements ApplicationRunner {

  static final int ORDER = 0;

  private static final Logger log = LoggerFactory.getLogger(SigningSecretReencryptionRunner.class);

  private final SigningSecretReencryptionService reencryption;

  public SigningSecretReencryptionRunner(SigningSecretReencryptionService reencryption) {
    this.reencryption = reencryption;
  }

  @Override
  public void run(ApplicationArguments args) {
    Report report;
    try {
      report = reencryption.reencryptPending();
    } catch (RuntimeException exception) {
      // Process boundary: log and continue starting. Only the exception class is logged, because
      // database error details can quote row values (ciphertext).
      log.error(
          "Signing secret re-encryption stopped ({}); committed batches stay re-encrypted, run it"
              + " again to resume",
          exception.getClass().getName());
      return;
    }
    if (report.undecryptable() > 0) {
      log.warn(
          "Signing secret re-encryption finished: scanned={}, reencrypted={}, undecryptable={},"
              + " first undecryptable endpoint ids={}",
          report.scanned(),
          report.reencrypted(),
          report.undecryptable(),
          report.undecryptableEndpointIds());
    } else {
      log.info(
          "Signing secret re-encryption finished: scanned={}, reencrypted={}, undecryptable=0",
          report.scanned(),
          report.reencrypted());
    }
  }
}
