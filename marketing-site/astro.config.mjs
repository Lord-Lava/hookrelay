// Astro configuration of the marketing site (MARKETING_WEBSITE_PLAN section 12.2). Static output, no
// adapter, no integrations; plain CSS; scripts are external modules only, so the CSP needs neither
// 'unsafe-inline' nor hashes (scripts/check-csp.ts checks the built pages).
import { defineConfig, passthroughImageService } from 'astro/config';

export default defineConfig({
  output: 'static',
  trailingSlash: 'always',
  image: { service: passthroughImageService() },
  build: {
    inlineStylesheets: 'never',
    format: 'directory',
  },
  devToolbar: { enabled: false },
  vite: {
    build: {
      // Never inline a script or asset as a data: URL or an inline <script>.
      assetsInlineLimit: 0,
    },
  },
});
