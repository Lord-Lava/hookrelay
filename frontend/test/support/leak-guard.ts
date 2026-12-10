/**
 * The lines of an e2e source whose matcher would print a secret when it fails (F.7 tests review T9):
 * a value matcher on a variable that holds a token, a secret, a log or a network answer, a locator
 * or text matcher built from a secret, and a recorder that collects page text for an assertion.
 * Comment lines are skipped. Line numbers start at 1.
 */
const SECRET_VALUES = '(?:log|secret|token|idToken|storage|answer|tail|firstLink|sessionCookie)';
const PATTERNS: readonly RegExp[] = [
  new RegExp(`\\bexpect\\(${SECRET_VALUES}\\)\\.(?:not\\.)?(?:toMatch|toContain|toBe|toEqual|toHaveLength)\\(`),
  new RegExp(`\\.(?:not\\.)?(?:toBe|toEqual|toContain)\\(${SECRET_VALUES}\\)`),
  new RegExp(`\\bhasText: ${SECRET_VALUES}\\b`),
  new RegExp(`\\bgetByText\\(${SECRET_VALUES}\\b`),
  /\.(?:not\.)?toHaveText\((?:shown|secret|token|firstLink)\b/,
  /\.not\.toMatch\(JWT_PATTERN\)/,
  // a zero count of leaf elements misses a secret beside an icon: expectNoElementHolds on the body (CodeRabbit on #71)
  /\bexpectShownExactly\([^\n]*,\s*0\s*,/,
  // a recorder of page text, which an assertion on the recording prints: record fixed labels (F.9, L5)
  /\.push\([^\n]*\.(?:innerText|textContent)\b/,
];

export function secretPrintingMatchers(source: string): number[] {
  return source
    .split('\n')
    .map((line, index) => (!/^\s*(?:\/\/|\*|\/\*)/.test(line) && PATTERNS.some((pattern) => pattern.test(line)) ? index + 1 : 0))
    .filter((line) => line > 0);
}
