package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.endpoint.application.SigningSecretReencryptionService.VerifyReport;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Pure unit tests for {@link SigningSecretVerificationRunner}: it runs the read-only check once
 * with the default batch size, reports the outcome, and never fails startup.
 */
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class SigningSecretVerificationRunnerTest {

  private static final DefaultApplicationArguments NO_ARGUMENTS = new DefaultApplicationArguments();

  @Mock private SigningSecretReencryptionService reencryption;

  @InjectMocks private SigningSecretVerificationRunner runner;

  // ==================== RUN TESTS ====================

  @Test
  void givenHealthySecrets_whenRun_thenRunsOnceAndLogsInfo(CapturedOutput output) {
    // Given
    when(reencryption.verifyAll()).thenReturn(new VerifyReport(5, 0, List.of()));

    // When
    runner.run(NO_ARGUMENTS);

    // Then
    verify(reencryption).verifyAll();
    verifyNoMoreInteractions(reencryption);
    assertThat(output.getOut())
        .contains("INFO")
        .contains("Signing secret verification finished: scanned=5, undecryptable=0");
  }

  @Test
  void givenUndecryptableRows_whenRun_thenWarnsWithIdsAndRotateHint(CapturedOutput output) {
    // Given
    UUID undecryptable = UUID.fromString("0d0d0d0d-0000-4000-8000-000000000002");
    when(reencryption.verifyAll()).thenReturn(new VerifyReport(3, 1, List.of(undecryptable)));

    // When
    runner.run(NO_ARGUMENTS);

    // Then
    assertThat(output.getOut())
        .contains("WARN")
        .contains("scanned=3")
        .contains("undecryptable=1")
        .contains(undecryptable.toString())
        .contains("rotate these endpoints' secrets");
  }

  // ==================== ERROR HANDLING TESTS ====================

  /**
   * A database error detail can quote the failing row, ciphertext included; the runner logs the
   * exception class only and lets startup continue.
   */
  @Test
  void givenCheckFailure_whenRun_thenDoesNotThrowAndLogsExceptionClassOnly(CapturedOutput output) {
    // Given
    when(reencryption.verifyAll())
        .thenThrow(
            new DataIntegrityViolationException("Failing row contains (synthetic-ciphertext)"));

    // When / Then
    assertThatCode(() -> runner.run(NO_ARGUMENTS)).doesNotThrowAnyException();
    assertThat(output.getOut())
        .contains("ERROR")
        .contains("Signing secret verification stopped")
        .contains(DataIntegrityViolationException.class.getName())
        .doesNotContain("synthetic-ciphertext")
        .doesNotContain("Failing row contains (synthetic-ciphertext)");
  }
}
