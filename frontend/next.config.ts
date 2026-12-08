import type { NextConfig } from 'next';

// Step F.1 of docs/FRONTEND_PLAN.md. No `experimental` key may be added (D-F12): experimental flags
// can switch the app directory to React's experimental channel, which a production build must not use.
const nextConfig: NextConfig = {
  output: 'standalone',
  poweredByHeader: false,
  reactStrictMode: true,
  // No image optimizer: sharp, @next/safe-image-optimization and their native binaries are never needed.
  images: { unoptimized: true },
  // Next.js traces the optional image libraries into .next/standalone even with images.unoptimized
  // (reproduced for 16.4.6 on 2026-12-04); the exclusions keep them, and their LGPL-3.0-or-later
  // libvips binaries, out of the shipped server (F.3 H.1 asserts their absence).
  outputFileTracingExcludes: {
    '*': [
      'node_modules/sharp/**',
      'node_modules/@img/**',
      'node_modules/@next/safe-image-optimization/**',
      'node_modules/@next/safe-image-optimization-*/**',
    ],
  },
};

export default nextConfig;
