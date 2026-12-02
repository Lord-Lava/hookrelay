package com.hookrelay.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Streaming request-body cap (ADR-011). It applies to every request dispatch, whatever the path or
 * method: a declared {@code Content-Length} above the limit is rejected before reading, and every
 * other body is read through a {@code limit + 1} byte window, so chunked bodies of unknown length
 * cannot exceed the limit either. Registered after the authentication filter (ADR-016), so
 * unauthenticated requests are rejected before their bodies are buffered.
 */
@Component
public class RequestBodySizeLimitFilter extends OncePerRequestFilter {
  private static final int DEFAULT_READ_TIMEOUT_MILLIS = 10_000;

  private final ProblemResponseWriter problemWriter;
  private final int maxRequestBytes;

  public RequestBodySizeLimitFilter(
      ProblemResponseWriter problemWriter,
      @Value("${hookrelay.http.max-request-bytes:270336}") int maxRequestBytes) {
    this.problemWriter = problemWriter;
    if (maxRequestBytes < 1 || maxRequestBytes > 1048576)
      throw new IllegalArgumentException("Request limit must be 1-1048576 bytes");
    this.maxRequestBytes = maxRequestBytes;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    if (request.getContentLengthLong() > maxRequestBytes) {
      writeTooLarge(response);
      return;
    }

    byte[] body = request.getInputStream().readNBytes(maxRequestBytes + 1);
    if (body.length > maxRequestBytes) {
      writeTooLarge(response);
      return;
    }

    filterChain.doFilter(new CachedBodyRequest(request, body), response);
  }

  private void writeTooLarge(HttpServletResponse response) throws IOException {
    problemWriter.write(
        response,
        HttpStatus.CONTENT_TOO_LARGE,
        "Request body exceeds the configured maximum of " + maxRequestBytes + " bytes.",
        Map.of());
  }

  private static final class CachedBodyRequest extends HttpServletRequestWrapper {
    private final byte[] body;
    private ServletInputStream inputStream;
    private BufferedReader reader;

    private CachedBodyRequest(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public ServletInputStream getInputStream() {
      if (reader != null) {
        throw new IllegalStateException("getReader() has already been called for this request");
      }
      if (inputStream == null) {
        ByteArrayInputStream input = new ByteArrayInputStream(body);
        inputStream =
            new ServletInputStream() {
              @Override
              public int read() {
                return input.read();
              }

              @Override
              public boolean isFinished() {
                return input.available() == 0;
              }

              @Override
              public boolean isReady() {
                return true;
              }

              @Override
              public void setReadListener(ReadListener readListener) {
                throw new IllegalStateException(
                    "Asynchronous request-body reads are not supported by this filter");
              }
            };
      }
      return inputStream;
    }

    @Override
    public BufferedReader getReader() {
      if (inputStream != null) {
        throw new IllegalStateException(
            "getInputStream() has already been called for this request");
      }
      if (reader == null) {
        reader =
            new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8));
      }
      return reader;
    }
  }
}
