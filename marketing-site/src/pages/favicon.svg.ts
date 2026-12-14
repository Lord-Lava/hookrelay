// The favicon, built from the one mark asset (src/assets/brand/mark.svg) on its tile, so a new mark
// changes the favicon too.
import mark from '../assets/brand/mark.svg?raw';

export function GET(): Response {
  const inner = mark.replace(/^[\s\S]*?<svg[^>]*>/, '').replace(/<\/svg>\s*$/, '');
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32"><rect width="32" height="32" rx="4" fill="#f4f2ec"/><g fill="#151412">${inner}</g></svg>\n`;
  return new Response(svg, { headers: { 'Content-Type': 'image/svg+xml' } });
}
