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
// description are topic labels), ESM (import and export blocks), headings, fenced code blocks (also
// when indented inside a list item), inline code (except a code span of a number with its unit, such
// as `10s`, and a code span of a number before a unit of time or size, such as `300` seconds; a
// status code before a count, a `400` request, stays code), comments, link text (a reference to
// another page), HTML and component tags with their attributes (a card's title or description is a
// label), and the <Claim /> elements themselves. The text between tags, such as an Aside's children,
// and the text of a JSX string expression or of a template literal without a substitution are prose.
// Numbers count in digits and in words: in words, any number before a unit of time or size, and any
// number but "one" before a count. Synonyms without these terms ("sent again", "at once") and
// unit-less limits are not caught; the register's review covers them.

export interface GuaranteeTerm {
  name: string;
  pattern: RegExp;
}

// Units of time and size, and of the counts that limits are stated in.
const TIME_AND_SIZE_UNITS = ['ms', 'milliseconds?', 's', 'secs?', 'seconds?', 'mins?', 'minutes?', 'h', 'hours?', 'days?',
  'weeks?', 'months?', 'years?', 'KiB', 'MiB', 'GiB', 'KB', 'MB', 'GB', 'bytes?'];
const COUNT_UNITS = ['attempts?', 'requests?', 'replays?', 'characters?', 'endpoints?', 'subscriptions?', 'keys?', 'items?',
  'deliveries', 'delivery', 'events?', 'cycles?', 'projects?', 'members?'];
const UNITS = [...TIME_AND_SIZE_UNITS, ...COUNT_UNITS].join('|');

// "one" states no limit before a count ("one delivery for each endpoint"); every other number does.
const NUMBER_WORDS_ABOVE_ONE = ['two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine', 'ten', 'eleven', 'twelve',
  'thirteen', 'fourteen', 'fifteen', 'sixteen', 'seventeen', 'eighteen', 'nineteen', 'twenty', 'thirty', 'forty', 'fifty',
  'sixty', 'seventy', 'eighty', 'ninety', 'hundred', 'thousand'];
const NUMBER_WORDS = ['one', ...NUMBER_WORDS_ABOVE_ONE].join('|');
const SEPARATOR = '(?:[ -]|\\u00a0)';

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
  // In words: any number before a unit of time or size, and any number but "one" before a count.
  { name: 'number in words with a unit', pattern: new RegExp(`\\b(?:(?:${NUMBER_WORDS})${SEPARATOR}(?:${TIME_AND_SIZE_UNITS.join('|')})`
    + `|(?:${NUMBER_WORDS_ABOVE_ONE.join('|')})${SEPARATOR}(?:${COUNT_UNITS.join('|')}))\\b`, 'i') },
  { name: 'percentage', pattern: /(?<![\w.])\d+(?:\.\d+)?[ \u00a0]?%/ },
  { name: 'port', pattern: /\bport \d+\b/i },
];

const CODE_SPAN_NUMBER_AND_UNIT = new RegExp(`\`(\\d[\\d,]*(?:\\.\\d+)?${SEPARATOR}?(?:${UNITS}))\``, 'gi');
const CODE_SPAN_NUMBER_BEFORE_TIME_OR_SIZE = new RegExp(`\`(\\d[\\d,.]*)\`(?=${SEPARATOR}?(?:${TIME_AND_SIZE_UNITS.join('|')})\\b)`, 'gi');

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

/**
 * The source with the frontmatter, fenced code and ESM blanked out, line by line. A fence opens
 * with three or more backticks or tildes at any indentation (a list item indents its fences) and
 * closes at the first later line of only the same character, at least as many of them, at any
 * indentation (CommonMark). ESM is a block of lines whose first line starts with import or export,
 * up to the next blank line, as MDX reads it.
 */
function blankBlocks(source: string): string {
  const lines = source.split('\n');
  const out: string[] = [];
  let index = 0;
  if (lines[0] === '---') {
    const end = lines.findIndex((line, position) => position > 0 && line === '---');
    if (end > 0) {
      for (; index <= end; index += 1) out.push('');
    }
  }
  let fence: { char: string; length: number } | null = null;
  let esm = false;
  for (; index < lines.length; index += 1) {
    const line = lines[index]!;
    if (fence !== null) {
      const close = /^[ \t]*(`{3,}|~{3,})[ \t]*$/.exec(line);
      if (close && close[1]![0] === fence.char && close[1]!.length >= fence.length) fence = null;
      out.push('');
      continue;
    }
    if (esm) {
      if (line.trim() === '') esm = false;
      out.push('');
      continue;
    }
    const open = /^[ \t]*(`{3,}|~{3,})/.exec(line);
    if (open) {
      fence = { char: open[1]![0]!, length: open[1]!.length };
      out.push('');
      continue;
    }
    if (/^(?:import|export)\b/.test(line)) {
      esm = true;
      out.push('');
      continue;
    }
    out.push(line);
  }
  return out.join('\n');
}

function normalise(text: string): string {
  return text.replace(/\s+/g, ' ').replace(/ +([.,;:!?])/g, '$1').trim();
}

/** The published prose of an MDX page, by paragraph (see the header comment). */
export function prose(source: string): Paragraph[] {
  let text = blankBlocks(source.replace(/\r\n/g, '\n'));
  text = blank(text, /\{\/\*[\s\S]*?\*\/\}|<!--[\s\S]*?-->/g);
  text = blank(text, /^[ \t]*#{1,6}[ \t][^\n]*$/gm);
  text = blank(text, /<Claim\b[^>]*\/>/g);
  // A template literal without a substitution, such as {`10 seconds`}, is published text.
  text = text.replace(/\{\s*`([^`${}\n]*)`\s*\}/g, (_, value: string) => ` ${value} `);
  // A code span of a number with its unit (`10s`, `300 seconds`) is prose, and so is a code span of
  // a number before a unit of time or size (`300` seconds); a status code before a count (a `400`
  // request) is not. Any other code span is not prose.
  text = text.replace(CODE_SPAN_NUMBER_AND_UNIT, (_, value: string) => ` ${value} `);
  text = text.replace(CODE_SPAN_NUMBER_BEFORE_TIME_OR_SIZE, (_, number: string) => ` ${number} `);
  text = blank(text, /`[^`\n]*`/g);
  // A JSX string expression such as {'10 seconds'} is published text.
  text = text.replace(/\{\s*(['"])([^'"{}\n]*)\1\s*\}/g, (_, _quote: string, value: string) => ` ${value} `);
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
