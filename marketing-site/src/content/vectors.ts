// The known-answer vectors of the receiver contract (docs/receiving-webhooks.md section 8 at
// MARKETING_CONTRACT_REF), read from the contract itself, never retyped.
import { contractFile } from './contract.ts';

export interface VectorA {
  keyHex: string;
  secret: string;
  id: string;
  timestamp: string;
  body: string;
  signature: string;
}

function section(markdown: string, number: number): string {
  const start = markdown.indexOf(`\n## ${number}. `);
  const end = markdown.indexOf(`\n## ${number + 1}. `, start + 1);
  if (start < 0 || end < 0) throw new Error(`receiving-webhooks.md: section ${number} not found`);
  return markdown.slice(start, end);
}

function required(match: RegExpExecArray | null, what: string): string {
  const value = match?.[1];
  if (value === undefined || value === '') throw new Error(`receiving-webhooks.md section 8: ${what} not found`);
  return value;
}

export function vectorA(markdown = contractFile('docs/receiving-webhooks.md')): VectorA {
  const text = section(markdown, 8);
  return {
    keyHex: required(/- hex `([0-9a-f]{64})`/.exec(text), 'K1 hex'),
    secret: required(/- secret `(whsec_[A-Za-z0-9+/=]+)`/.exec(text), 'K1 secret'),
    id: required(/`webhook-id` `([0-9a-f-]{36})`/.exec(text), 'webhook-id'),
    timestamp: required(/`webhook-timestamp`\s+`(\d+)`/.exec(text), 'webhook-timestamp'),
    body: required(/\*\*Vector A\.\*\*[\s\S]*?```text\n(.*)\n```/.exec(text), 'vector A body'),
    signature: required(/\*\*Vector A\.\*\*[\s\S]*?Expected `webhook-signature`: `(v1,[A-Za-z0-9+/=]+)`/.exec(text), 'vector A signature'),
  };
}

export interface VectorB {
  body: string;
  signature: string;
}

export function vectorB(markdown = contractFile('docs/receiving-webhooks.md')): VectorB {
  const text = section(markdown, 8);
  return {
    body: required(/\*\*Vector B\.\*\*[\s\S]*?```text\n(.*)\n```/.exec(text), 'vector B body'),
    signature: required(/\*\*Vector B\.\*\*[\s\S]*?Expected `webhook-signature`: `(v1,[A-Za-z0-9+/=]+)`/.exec(text), 'vector B signature'),
  };
}

/** The OpenSSL reproduction of vector A, the shell block of section 8, verbatim. */
export function opensslExample(markdown = contractFile('docs/receiving-webhooks.md')): string[] {
  const text = section(markdown, 8);
  return required(/Reproduce vector A with OpenSSL[\s\S]*?```sh\n([\s\S]*?)\n```/.exec(text), 'OpenSSL example').split('\n');
}
