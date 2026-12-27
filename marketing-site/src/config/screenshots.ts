// The one switch of the dashboard screenshots (README, "Dashboard screenshots"). False until the final
// product name is cleared, because a capture shows the name. While it is false the build holds no
// trace of them: no section, style, script or image (astro.config.mjs leaves the component out). Set it
// to true only in the reviewed change that commits the images and their manifest.
//
// Erasable TypeScript only: astro.config.mjs imports this file directly.
export const screenshots: { readonly enabled: boolean } = { enabled: false };
