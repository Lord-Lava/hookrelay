// The released contract inputs (contract/, written by scripts/sync-contract.ts from the tag of
// contract-ref.json). Every claim, sample and test vector the site shows is read from here, never
// from the working tree of docs-site/ or docs/. Paths resolve from the working directory
// (marketing-site/) because the build bundles this module.
import { readFileSync } from 'node:fs';
import path from 'node:path';

const CONTRACT = path.resolve(process.cwd(), 'contract');

/** The content of a contract file by its repository path, for example docs-site/claims.json. */
export function contractFile(repositoryPath: string): string {
  return readFileSync(path.join(CONTRACT, repositoryPath.replaceAll('/', '__')), 'utf8');
}

export interface ManifestInfo {
  ref: string;
  commit: string;
}

export function contractRef(): ManifestInfo {
  const manifest = JSON.parse(readFileSync(path.join(CONTRACT, 'manifest.json'), 'utf8')) as ManifestInfo;
  return { ref: manifest.ref, commit: manifest.commit };
}
