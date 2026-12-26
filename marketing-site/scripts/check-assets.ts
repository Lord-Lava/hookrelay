// The built stylesheets and scripts carry no forbidden wording (review finding R2): every CSS
// `content:` string is punctuation or symbols only, and no string literal of a script bundle matches
// the forbidden list.
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { distFiles } from './lib/dist.ts';
import { isFiller } from './lib/text.ts';
import { forbiddenIn } from './lib/forbidden.ts';

export function cssProblems(file: string, css: string): string[] {
  return [...css.matchAll(/content\s*:\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')/g)]
    .map((match) => match[1] ?? match[2] ?? '')
    .filter((value) => !isFiller(value.replace(/\\[0-9a-f]{1,6}\s?/gi, '')))
    .map((value) => `${file}: CSS content "${value}" is text, not a symbol`);
}

export function scriptProblems(file: string, script: string): string[] {
  return [...script.matchAll(/"((?:\\.|[^"\\\n])*)"|'((?:\\.|[^'\\\n])*)'|`((?:\\.|[^`\\])*)`/g)]
    .map((match) => match[1] ?? match[2] ?? match[3] ?? '')
    .flatMap((literal) => forbiddenIn(literal).map((hit) => `${file}: forbidden (${hit.why}) "${hit.match}" in a script string`));
}

export function assetProblems(root: string): string[] {
  return distFiles(root).flatMap((file) => {
    if (file.endsWith('.css')) return cssProblems(file, readFileSync(path.join(root, file), 'utf8'));
    if (file.endsWith('.js')) return scriptProblems(file, readFileSync(path.join(root, file), 'utf8'));
    return [];
  });
}
