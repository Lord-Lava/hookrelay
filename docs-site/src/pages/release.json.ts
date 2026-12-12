// release.json (Section 8.3): what this build documents. The contract sources' SHA-256 values let a
// reader check which docs/openapi.yaml and docs/receiving-webhooks.md the pages were derived from.
import { createHash } from 'node:crypto';
import type { APIRoute } from 'astro';
import { releaseInfo } from '../release.ts';
import { CONTRACT_SOURCES, readPublishedFile } from '../../scripts/lib/sources.ts';

export const GET: APIRoute = () => {
  const release = releaseInfo();
  const contractSources = Object.fromEntries(CONTRACT_SOURCES.map((source) => [
    source, createHash('sha256').update(readPublishedFile(source), 'utf8').digest('hex'),
  ]));
  return new Response(JSON.stringify({ tag: release.tag, commit: release.commit, preview: release.preview,
    contractSources }, null, 2) + '\n', { headers: { 'Content-Type': 'application/json' } });
};
