// A reader for the YAML subset of worker/openapi.yaml (no dependency): block mappings and sequences,
// plain, single- and double-quoted scalars, flow sequences of plain scalars, folded block scalars
// (>-) and comments. Anything outside the subset throws, so the contract file stays readable here.

export type Yaml = string | number | boolean | null | Yaml[] | { [key: string]: Yaml };

interface Line {
  indent: number;
  text: string;
}

function stripComment(text: string): string {
  let quote: string | null = null;
  for (let index = 0; index < text.length; index += 1) {
    const character = text[index]!;
    if (quote !== null) {
      if (character === quote) quote = null;
    } else if (character === "'" || character === '"') {
      quote = character;
    } else if (character === '#' && (index === 0 || text[index - 1] === ' ')) {
      return text.slice(0, index).trimEnd();
    }
  }
  return text.trimEnd();
}

function scalar(raw: string): Yaml {
  const text = raw.trim();
  if (text.startsWith("'")) {
    if (!text.endsWith("'")) throw new Error(`yaml: unterminated ${text}`);
    return text.slice(1, -1).replace(/''/g, "'");
  }
  if (text.startsWith('"')) return JSON.parse(text) as string;
  if (text.startsWith('[')) {
    if (!text.endsWith(']')) throw new Error(`yaml: unterminated ${text}`);
    const inner = text.slice(1, -1).trim();
    return inner === '' ? [] : inner.split(',').map((item) => scalar(item));
  }
  if (text === 'true') return true;
  if (text === 'false') return false;
  if (text === 'null' || text === '~' || text === '') return null;
  if (/^-?\d+$/.test(text)) return Number(text);
  if (/^[{&*!|]/.test(text)) throw new Error(`yaml: unsupported ${text}`);
  return text;
}

export function parseYaml(source: string): Yaml {
  const lines: Line[] = [];
  for (const raw of source.split('\n')) {
    if (raw.includes('\t')) throw new Error('yaml: tab');
    const text = stripComment(raw);
    if (text.trim() === '') continue;
    lines.push({ indent: text.length - text.trimStart().length, text: text.trimStart() });
  }
  let index = 0;

  function folded(indent: number): string {
    const parts: string[] = [];
    while (index < lines.length && lines[index]!.indent > indent) parts.push(lines[index++]!.text);
    return parts.join(' ');
  }

  function value(rest: string, indent: number): Yaml {
    if (rest === '>-' || rest === '>') return folded(indent);
    if (rest !== '') return scalar(rest);
    if (index < lines.length && lines[index]!.indent > indent) return block(lines[index]!.indent);
    if (index < lines.length && lines[index]!.indent === indent && lines[index]!.text.startsWith('- ')) return block(indent);
    return null;
  }

  function mappingEntry(text: string, indent: number, into: Record<string, Yaml>): void {
    const match = /^('(?:[^']|'')*'|"[^"]*"|[^:'"]+):(?:\s+(.*))?$/.exec(text);
    if (match === null) throw new Error(`yaml: not a mapping entry: ${text}`);
    const key = String(scalar(match[1]!));
    if (key in into) throw new Error(`yaml: duplicate key ${key}`);
    into[key] = value((match[2] ?? '').trim(), indent);
  }

  function block(indent: number): Yaml {
    const first = lines[index]!;
    if (first.text.startsWith('- ')) {
      const items: Yaml[] = [];
      while (index < lines.length && lines[index]!.indent === indent && lines[index]!.text.startsWith('- ')) {
        const text = lines[index]!.text.slice(2);
        index += 1;
        if (/^('(?:[^']|'')*'|"[^"]*"|[^:'"\s][^:'"]*):(\s|$)/.test(text)) {
          const item: Record<string, Yaml> = {};
          mappingEntry(text, indent + 2, item);
          while (index < lines.length && lines[index]!.indent === indent + 2 && !lines[index]!.text.startsWith('- ')) {
            const next = lines[index]!;
            index += 1;
            mappingEntry(next.text, indent + 2, item);
          }
          items.push(item);
        } else {
          items.push(scalar(text));
        }
      }
      return items;
    }
    const mapping: Record<string, Yaml> = {};
    while (index < lines.length && lines[index]!.indent === indent) {
      const line = lines[index]!;
      if (line.text.startsWith('- ')) break;
      index += 1;
      mappingEntry(line.text, indent, mapping);
    }
    if (index < lines.length && lines[index]!.indent > indent) throw new Error(`yaml: unexpected indentation at ${lines[index]!.text}`);
    return mapping;
  }

  const result = block(0);
  if (index !== lines.length) throw new Error(`yaml: trailing content at ${lines[index]!.text}`);
  return result;
}
