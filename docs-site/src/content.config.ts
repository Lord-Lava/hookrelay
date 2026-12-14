// The Starlight docs collection with the site's own frontmatter fields: `since`, the first release a
// page documents, and `until`, the first release that no longer has what it documents (Section 8.3).
// A build keeps only the pages in its release's range (src/release-filter.ts): the loader below runs
// Starlight's docs loader, then removes every entry outside the range, so such a page is neither
// rendered nor indexed, and the sidebar (src/navigation.ts) leaves it out by the same rule.
import { defineCollection } from 'astro:content';
import type { Loader } from 'astro/loaders';
import { z } from 'astro/zod';
import { docsLoader } from '@astrojs/starlight/loaders';
import { docsSchema } from '@astrojs/starlight/schema';
import { dropOutOfRelease } from './release-filter.ts';
import { releaseInfo } from './release.ts';

const version = z.string().regex(/^\d+\.\d+\.\d+$/);

/** Starlight's docs loader, without the entries that are outside the build's release range. */
function releaseDocsLoader(): Loader {
  const base = docsLoader();
  const { tag } = releaseInfo();
  return {
    name: 'release-docs-loader',
    load: async (context) => {
      await base.load(context);
      dropOutOfRelease(context.store, tag);
    },
  };
}

export const collections = {
  docs: defineCollection({
    loader: releaseDocsLoader(),
    schema: docsSchema({
      extend: z.object({
        since: version.optional(),
        until: version.optional(),
        /** A changelog entry's release (vX.Y.Z) and the contract version it documents (Section 5.8). */
        release: z.string().regex(/^v\d+\.\d+\.\d+$/).optional(),
        contractVersion: version.optional(),
      }),
    }),
  }),
};
