// Small, dependency-free readers for the receiver contract's Markdown (docs/receiving-webhooks.md).

/** The text of the numbered section "## <number>. ..." (heading excluded), or null. */
export function numberedSection(markdown: string, number: number): string | null {
  const lines = markdown.split('\n');
  const start = lines.findIndex((line) => new RegExp(`^## ${number}\\.\\s`).test(line));
  if (start < 0) {
    return null;
  }
  const end = lines.findIndex((line, index) => index > start && /^## /.test(line));
  return lines.slice(start + 1, end < 0 ? lines.length : end).join('\n');
}

export interface CodeBlock {
  language: string;
  code: string;
  /** The last non-empty line before the opening fence. */
  caption: string;
}

/** Every fenced code block (``` fences) in the text, in order. */
export function codeBlocks(text: string): CodeBlock[] {
  const blocks: CodeBlock[] = [];
  const lines = text.split('\n');
  for (let index = 0; index < lines.length; index += 1) {
    const open = /^```([A-Za-z0-9_-]*)\s*$/.exec(lines[index] ?? '');
    if (!open) {
      continue;
    }
    const end = lines.findIndex((line, position) => position > index && /^```\s*$/.test(line));
    if (end < 0) {
      throw new Error('unterminated code block');
    }
    const caption = lines.slice(0, index).reverse().find((line) => line.trim() !== '') ?? '';
    blocks.push({ language: open[1] ?? '', code: lines.slice(index + 1, end).join('\n'), caption: caption.trim() });
    index = end;
  }
  return blocks;
}
