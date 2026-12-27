// Astro configuration of the marketing site (MARKETING_WEBSITE_PLAN section 12.2). Static output, no
// adapter, no integrations; plain CSS; scripts are external modules only, so the CSP needs neither
// 'unsafe-inline' nor hashes (scripts/check-csp.ts checks the built pages).
import { fileURLToPath } from 'node:url';
import { defineConfig, passthroughImageService } from 'astro/config';
import { screenshots } from './src/config/screenshots.ts';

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
    resolve: {
      // A component's styles and script reach a page that merely imports it, so while the screenshots
      // are switched off the build takes an empty component instead (README, "Dashboard screenshots").
      alias: screenshots.enabled ? [] : [{
        find: /^.*\/screens\/ConsoleTour\.astro$/,
        replacement: fileURLToPath(new URL('./src/components/screens/Off.astro', import.meta.url)),
      }],
    },
    build: {
      // Never inline a script or asset as a data: URL or an inline <script>.
      assetsInlineLimit: 0,
    },
  },
});
