// The guarantee-vocabulary rule of the content lint (docs/DEVELOPER_DOCS_PLAN.md Section 6.4, DD.3):
// a reliability or limit statement reaches a page only through <Claim id="…" />, which renders the
// register's text (claims.json) with its evidence. The rule reads a page's published prose (below)
// and fails on any guarantee term outside a claim: delivery semantics (at least once, exactly once,
// guarantees, durability, ordering), retries and Retry-After handling, timeouts and deadlines,
// quotas, and any number with a unit of time, size or count, a percentage or a port. It is a lint,
// not a proof: a guarantee worded without these terms is left to review, which the register's
// independent review covers.
//
// Published prose is the page minus what states no guarantee: the frontmatter (title and
// description are topic labels), import and export lines, headings, fenced code blocks (also when
// indented inside a list item), inline code, comments, link text (a reference to another page),
// HTML and component tags with their attributes (a card's title or description is a label), and
// the <Claim /> elements themselves. The text between tags, such as an Aside's children, is prose.

export interface GuaranteeTerm {
  name: string;
  pattern: RegExp;
}

const UNITS = [
  'ms', 'milliseconds?', 's', 'secs?', 'seconds?', 'mins?', 'minutes?', 'h', 'hours?', 'days?', 'weeks?', 'months?', 'years?',
  'KiB', 'MiB', 'GiB', 'KB', 'MB', 'GB', 'bytes?', 'attempts?', 'requests?', 'replays?', 'characters?', 'endpoints?',
  'subscriptions?', 'keys?', 'items?', 'deliveries', 'delivery', 'events?', 'cycles?', 'projects?', 'members?',
].join('|');

/** The guarantee terms, each with the name a violation reports. */
export const GUARANTEE_TERMS: readonly GuaranteeTerm[] = [
  { name: 'at least once', pattern: /\bat[- ]least[- ]once\b/i },
  { name: 'exactly once', pattern: /\bexactly[- ]once\b/i },
  { name: 'guarantee', pattern: /\bguarantee\w*/i },
  { name: 'durable', pattern: /\bdurabl[ey]\b|\bdurability\b/i },
  { name: 'ordering', pattern: /\bordering\b|\b(?:in|out of) order\b(?! to\b)|\bordered\b/i },
  { name: 'retry', pattern: /\bretr(?:y|ies|ied|ying)\b/i },
  { name: 'honour', pattern: /\bhonou?r(?:s|ed|ing)?\b/i },
  { name: 'timeout', pattern: /\btime[- ]?outs?\b|\btimes out\b|\btimed out\b|\bdeadlines?\b/i },
  { name: 'quota', pattern: /\bquotas?\b|\brate[- ]limit\w*/i },
  { name: 'number with a unit', pattern: new RegExp(`(?<![\\w.])\\d[\\d,]*(?:\\.\\d+)?(?:[ -]|\\u00a0)?(?:${UNITS})\\b`, 'i') },
  { name: 'percentage', pattern: /(?<![\w.])\d+(?:\.\d+)?[ \u00a0]?%/ },
  { name: 'port', pattern: /\bport \d+\b/i },
];

export interface Paragraph {
  /** The 1-based line of the source where the paragraph starts. */
  line: number;
  text: string;
  /** The paragraph's lines of prose, each with its 1-based source line. */
  lines: { line: number; text: string }[];
}

/** Replaces every match with spaces, keeping line breaks, so line numbers stay correct. */
function blank(text: string, pattern: RegExp): string {
  return text.replace(pattern, (match) => match.replace(/[^\n]/g, ' '));
}

function normalise(text: string): string {
  return text.replace(/\s+/g, ' ').replace(/ +([.,;:!?])/g, '$1').trim();
}

/** The published prose of an MDX page, by paragraph (see the header comment). */
export function prose(source: string): Paragraph[] {
  let text = source.replace(/\r\n/g, '\n');
  text = blank(text, /^---\n[\s\S]*?\n---(?:\n|$)/);
  // Fenced code, also indented under a list item; the closing fence has the opening's indentation.
  text = blank(text, /^([ \t]*)(`{3,}|~{3,})[^\n]*\n[\s\S]*?^\1\2[ \t]*$/gm);
  text = blank(text, /^(?:import|export)\b[^\n]*(?:\n(?![ \t]*$)[^\n]*)*?;[ \t]*$/gm);
  text = blank(text, /\{\/\*[\s\S]*?\*\/\}|<!--[\s\S]*?-->/g);
  text = blank(text, /^[ \t]*#{1,6}[ \t][^\n]*$/gm);
  text = blank(text, /<Claim\b[^>]*\/>/g);
  text = blank(text, /`[^`\n]*`/g);
  text = blank(text, /!?\[[^\]\n]*\]\([^)\n]*\)/g);
  text = blank(text, /<\/?[A-Za-z][^<>]*>/g);
  // A JSX expression such as {brand.productName} reads as one word.
  text = text.replace(/\{[^{}\n]*\}/g, (match) => 'Name'.padEnd(match.length, ' '));
  const paragraphs: Paragraph[] = [];
  const lines = text.split('\n');
  let current: { line: number; text: string }[] = [];
  const flush = (): void => {
    const joined = normalise(current.map((entry) => entry.text).join(' '));
    if (current.length > 0 && /[A-Za-z0-9]/.test(joined)) {
      paragraphs.push({ line: current[0]!.line, text: joined, lines: current.map((entry) => ({ ...entry, text: normalise(entry.text) })) });
    }
    current = [];
  };
  lines.forEach((line, index) => {
    if (line.trim() === '') {
      flush();
      return;
    }
    current.push({ line: index + 1, text: line });
  });
  flush();
  return paragraphs;
}

/** One violation per guarantee term per paragraph outside a claim (file -> MDX source). */
export function guaranteeViolations(files: Record<string, string>): string[] {
  const violations: string[] = [];
  for (const [file, source] of Object.entries(files)) {
    for (const paragraph of prose(source)) {
      for (const term of GUARANTEE_TERMS) {
        const match = term.pattern.exec(paragraph.text);
        if (match) {
          // The line that holds the term, or the paragraph's first line when it spans a line break.
          const line = paragraph.lines.find((entry) => term.pattern.test(entry.text))?.line ?? paragraph.line;
          violations.push(`lint: ${file}:${line}: guarantee-vocabulary (${term.name}): "${match[0]}" outside <Claim>`
            + ` in: ${paragraph.text.slice(0, 120)}`);
        }
      }
    }
  }
  return violations;
}

/**
 * The same rule over the written remedies of remedies.json (code -> text): a remedy says what to do
 * and states no guarantee; whether a code is retried comes from the contract's table.
 */
export function remedyViolations(remedies: Record<string, string>): string[] {
  const violations: string[] = [];
  for (const [code, text] of Object.entries(remedies)) {
    const plain = text.replace(/`[^`]*`/g, ' ').replace(/\{[^{}]*\}/g, 'Name').replace(/\s+/g, ' ');
    for (const term of GUARANTEE_TERMS) {
      const match = term.pattern.exec(plain);
      if (match) violations.push(`lint: remedies.json#${code}: guarantee-vocabulary (${term.name}): "${match[0]}" in a remedy`);
    }
  }
  return violations;
}
