package com.hookrelay.endpoint.application;

import com.hookrelay.endpoint.application.SigningSecretReencryptionService.VerifyReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Runs the read-only signing-secret verification check once after startup when {@code
 * hookrelay.signing.verify-on-startup} ({@code SIGNING_VERIFY_ON_STARTUP}) is {@code true}. Off by
 * default. Runs after {@link SigningSecretReencryptionRunner} when both are enabled, logs the
 * outcome without writing to the database, and never fails startup.
 */
@Component
@Order(SigningSecretReencryptionRunner.ORDER + 1)
@ConditionalOnProperty(name = "hookrelay.signing.verify-on-startup", havingValue = "true")
public class SigningSecretVerificationRunner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(SigningSecretVerificationRunner.class);

  private final SigningSecretReencryptionService reencryption;

  public SigningSecretVerificationRunner(SigningSecretReencryptionService reencryption) {
    this.reencryption = reencryption;
  }

  @Override
  public void run(ApplicationArguments args) {
    VerifyReport report;
    try {
      report = reencryption.verifyAll();
    } catch (RuntimeException exception) {
      // Process boundary: log and continue starting. Only the exception class is logged, because
      // database error details can quote row values (ciphertext).
      log.error("Signing secret verification stopped ({})", exception.getClass().getName());
      return;
    }
    if (report.undecryptable() > 0) {
      log.warn(
          "Signing secret verification finished: scanned={}, undecryptable={},"
              + " first undecryptable endpoint ids={}; rotate these endpoints' secrets",
          report.scanned(),
          report.undecryptable(),
          report.undecryptableEndpointIds());
    } else {
      log.info(
          "Signing secret verification finished: scanned={}, undecryptable=0", report.scanned());
    }
  }
}
