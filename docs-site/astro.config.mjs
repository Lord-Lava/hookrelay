// Astro and Starlight configuration of the developer documentation site (docs/DEVELOPER_DOCS_PLAN.md
// Section 8.1, step DD.1). Static output only: no adapter, no server code, no integrations beyond
// Starlight (D-DD05, D-DD14). Every brand-bearing value comes from src/brand.ts (D-DD29).
import starlight from '@astrojs/starlight';
import { defineConfig, passthroughImageService } from 'astro/config';
import { brand, origins } from './src/brand.ts';
import { sidebar } from './src/navigation.ts';
import { moduleReport } from './src/integrations/module-report.ts';
import { releaseInfo } from './src/release.ts';

const release = releaseInfo();

export default defineConfig({
  site: origins.docs,
  output: 'static',
  trailingSlash: 'always',
  // No image processing: the passthrough service never loads sharp (Section 7.2, "Images").
  image: { service: passthroughImageService() },
  build: {
    // External stylesheets only, so the CSP needs no hash or exception for inline <style> blocks
    // (Section 9); scripts/csp.ts measures what remains inline.
    inlineStylesheets: 'never',
  },
  // The development toolbar is a development-server feature; it never reaches the static build.
  devToolbar: { enabled: false },
  vite: {
    // Records the modules of every emitted file for the third-party notices (Section 7.5).
    plugins: [moduleReport(new URL('./build/reports/', import.meta.url).pathname)],
  },
  integrations: [
    starlight({
      title: brand.siteTitle,
      description: brand.siteDescription,
      // Edit links would point into the repository's internals (Section 5.1).
      editLink: {},
      lastUpdated: false,
      credits: false,
      // No favicon request to a file the site does not ship.
      favicon: '/favicon.svg',
      sidebar,
      // An unreleased preview is never indexed (Section 8.3); a release build is indexed from DD.6 on.
      head: release.preview ? [{ tag: 'meta', attrs: { name: 'robots', content: 'noindex' } }] : [],
      components: {
        Banner: './src/components/ReleaseBanner.astro',
      },
      customCss: ['./src/styles/site.css'],
      // Expressive Code renders the samples; its copy button is a bundled script.
      expressiveCode: {
        themes: ['github-dark', 'github-light'],
        useStarlightUiThemeColors: true,
        // Keep tabs: a page shows each sample byte for byte (scripts/check-completeness.ts).
        tabWidth: 0,
      },
    }),
  ],
});
