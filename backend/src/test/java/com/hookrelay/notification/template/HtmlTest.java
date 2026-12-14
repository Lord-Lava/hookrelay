package com.hookrelay.notification.template;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Pure unit tests of {@link Html} ({@code docs/EMAIL_PLAN.md} Section 8.3). */
class HtmlTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "plain text            | plain text",
        "<script>alert(1)</script> | &lt;script&gt;alert(1)&lt;/script&gt;",
        "\"><img src=x>         | &quot;&gt;&lt;img src=x&gt;",
        "Tom & Jerry's          | Tom &amp; Jerry&#39;s",
        "&amp;                  | &amp;amp;"
      })
  void givenHtmlSignificantCharacters_whenEscaped_thenEveryOneReplaced(String raw, String escaped) {
    // When
    String result = Html.escape(raw);

    // Then
    assertThat(result).isEqualTo(escaped);
  }
}
