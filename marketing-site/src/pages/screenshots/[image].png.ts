// The captured images of the placed screens, byte for byte. No route exists while they are switched off.
import { screenshots } from '../../config/screenshots.ts';
import { consoleTour } from '../../content/console-tour.ts';
import { imageBytes, loadManifest, publishedImages } from '../../content/screenshots.ts';

export function getStaticPaths(): { params: { image: string }; props: { file: string } }[] {
  if (!screenshots.enabled) return [];
  return publishedImages(loadManifest(), consoleTour.screens)
    .map(({ file, path }) => ({ params: { image: path.replace(/^\/screenshots\/|\.png$/g, '') }, props: { file } }));
}

export function GET({ props }: { props: { file: string } }): Response {
  return new Response(new Uint8Array(imageBytes(props.file)), { headers: { 'Content-Type': 'image/png' } });
}
