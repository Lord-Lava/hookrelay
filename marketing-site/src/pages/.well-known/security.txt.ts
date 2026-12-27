// /.well-known/security.txt (RFC 9116, plan 6.2). Every field comes from src/config/site.ts; the
// contact is the security page's reporting section (MW-Q29, decision 490; a preview build names the
// preview's origin: src/config/deployment.ts), and scripts/check-metadata.ts checks the fields and
// the expiry window.
import { metadataOrigin, securityContact } from '../../config/deployment.ts';
import { securityTxt } from '../../config/site.ts';

export function GET(): Response {
  const lines = [
    `Contact: ${securityContact}`,
    `Expires: ${securityTxt.expires}`,
    `Preferred-Languages: ${securityTxt.preferredLanguages}`,
    `Canonical: ${metadataOrigin}/.well-known/security.txt`,
  ];
  return new Response(`${lines.join('\n')}\n`, { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
}
