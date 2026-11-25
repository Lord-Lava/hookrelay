package com.hookrelay.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.AuthenticationRequiredException;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

/**
 * Pure unit tests for {@link ApiExceptionHandler}. The handler has no collaborators, so nothing is
 * mocked; the HTTP-level shape of the filter-path 401 is proven by {@code
 * HttpSecurityIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class ApiExceptionHandlerTest {

  private final ApiExceptionHandler handler = new ApiExceptionHandler();

  // ==================== AUTHENTICATION TESTS ====================

  @Test
  void givenAuthenticationRequiredException_whenHandled_thenReturns401WithChallengeHeaders() {
    // Given
    AuthenticationRequiredException exception =
        new AuthenticationRequiredException("Tenant context is not available for this request");

    // When
    ResponseEntity<ProblemDetail> response = handler.handleAuthenticationRequired(exception);

    // Then
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(response.getHeaders().getFirst("WWW-Authenticate"))
        .isEqualTo("ApiKey realm=\"hookrelay\"");
    assertThat(response.getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
    ProblemDetail problem = response.getBody();
    assertThat(problem).isNotNull();
    assertThat(problem.getType()).isEqualTo(URI.create("about:blank"));
    assertThat(problem.getTitle()).isEqualTo("Unauthorized");
    assertThat(problem.getStatus()).isEqualTo(401);
    assertThat(problem.getDetail()).isEqualTo("Tenant context is not available for this request");
    assertThat(problem.getProperties()).containsKey("timestamp");
    assertThat(response.getHeaders().getContentType())
        .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
  }
}
