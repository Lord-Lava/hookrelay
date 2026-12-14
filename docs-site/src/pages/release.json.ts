// release.json (Section 8.3): what this build documents: the release tag (null for an unreleased
// preview), the docs commit, the build date, whether it is the archived copy of the release and the
// path prefix it is served under ('' at the root, /vX.Y for an archived copy), whether search engines
// may index it (src/launch.ts; false for every build before the launch, DD.6), and the contract
// sources' SHA-256 values, which let a reader check which docs/openapi.yaml and
// docs/receiving-webhooks.md the pages were derived from. scripts/assemble-versions.ts and the
// post-deploy check read it; a combined tree has one per version.
import { createHash } from 'node:crypto';
import type { APIRoute } from 'astro';
import { releaseInfo } from '../release.ts';
import { CONTRACT_SOURCES, readPublishedFile } from '../../scripts/lib/sources.ts';

export const GET: APIRoute = () => {
  const release = releaseInfo();
  const contractSources = Object.fromEntries(CONTRACT_SOURCES.map((source) => [
    source, createHash('sha256').update(readPublishedFile(source), 'utf8').digest('hex'),
  ]));
  return new Response(JSON.stringify({ tag: release.tag, commit: release.commit, buildDate: release.buildDate,
    preview: release.preview, archive: release.archive, prefix: release.prefix, indexable: release.indexable, contractSources }, null, 2) + '\n',
  { headers: { 'Content-Type': 'application/json' } });
};
