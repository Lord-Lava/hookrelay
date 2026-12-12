// The Starlight docs collection with the site's own frontmatter field: `since`, the first release a
// page documents (Section 8.3; DD.4 filters builds by it).
import { defineCollection } from 'astro:content';
import { z } from 'astro/zod';
import { docsLoader } from '@astrojs/starlight/loaders';
import { docsSchema } from '@astrojs/starlight/schema';

export const collections = {
  docs: defineCollection({
    loader: docsLoader(),
    schema: docsSchema({
      extend: z.object({
        since: z.string().regex(/^\d+\.\d+\.\d+$/).optional(),
      }),
    }),
  }),
};
