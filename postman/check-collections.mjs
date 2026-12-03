import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { Script } from 'node:vm';

// Usage: node postman/check-collections.mjs [directory]. The directory defaults to postman/.
// A relative directory is resolved against the current working directory.
const root = process.argv[2] ? pathToFileURL(`${resolve(process.argv[2])}/`) : new URL('./', import.meta.url);
// Cross-project tests use a resource that really exists in the other project (remediation step R7.3
// adds deliveries and events to the endpoints of the first collections).
const FOREIGN_RESOURCES = ['{{foreignEndpointId}}', '{{foreignDeliveryId}}', '{{foreignEventId}}'];
// Destinations come from the environment (destination_base_url): the CI smoke points them at its
// receiver container; a literal third-party address would be called once the dispatcher runs.
const LITERAL_DESTINATION = 'https://8.8.8.8';
let requests = 0;
for (const name of readdirSync(root).filter(name => name.endsWith('.postman_collection.json'))) {
  const collection = JSON.parse(readFileSync(new URL(name.replaceAll('%', '%25'), root), 'utf8'));
  const visit = items => {
    for (const item of items) {
      if (item.item) { visit(item.item); continue; }
      requests++;
      const request = item.request;
      const url = typeof request.url === 'string' ? request.url : request.url.raw;
      // The API on base_url; Actuator only on the private management listener (ADR-022).
      const management = url.startsWith('{{management_url}}/');
      assert(url.startsWith('{{base_url}}/') || management, `${item.name}: unexpected request host`);
      if (management) assert(url.startsWith('{{management_url}}/actuator/'), `${item.name}: management requests are Actuator only`);
      else assert(!url.startsWith('{{base_url}}/actuator'), `${item.name}: Actuator is not served on the API listener`);
      if (request.body?.mode === 'raw') {
        JSON.parse(request.body.raw);
        assert(!request.body.raw.includes(LITERAL_DESTINATION), `${item.name}: use {{destination_base_url}} instead of ${LITERAL_DESTINATION}`);
      }
      for (const event of item.event ?? []) {
        const source = event.script.exec.join('\n');
        new Script(source, { filename: `${name}: ${item.name}` });
        assert(!source.includes(LITERAL_DESTINATION), `${item.name}: scripts must build destinations from destination_base_url`);
      }
      assert(item.event?.some(event => event.listen === 'test'), `${item.name}: missing assertions`);
      if (item.name.startsWith('Cross-project')) {
        assert(FOREIGN_RESOURCES.some(variable => url.includes(variable)), `${item.name}: must use an existing foreign resource`);
        assert(request.header.some(h => h.key === 'X-Api-Key' && h.value === '{{api_key}}'));
      }
    }
  };
  for (const event of collection.event ?? []) new Script(event.script.exec.join('\n'));
  visit(collection.item);
}
console.log(`Validated JSON bodies and scripts for ${requests} collection requests.`);
