# HookRelay HTTP collections

The comprehensive collection has 92 requests; the smoke collection has 44. Each ends with a
`Deliveries` folder (remediation step R7.3) that covers the delivery history and event read API:
it waits for fan-out, lists, filters and pages deliveries, reads a delivery with its attempts and
cycles, reads the event with its data (`Cache-Control: no-store`), uses the `status=DEAD_LETTERED`
view, checks 400s and cross-project 404s, and cleans up. Only the comprehensive collection replays
a dead letter (202, then an idempotent repeat with 200, then a conflicting reason with 409). The
comprehensive collection has at least one request for every operation of `docs/openapi.yaml`, and
every status either collection asserts with `pm.response.to.have.status` is documented for its
operation (`OpenApiContractTest`).

Both collections mutate data: they create endpoints and subscriptions, update state, rotate a
signing secret, ingest events, replay a delivery and delete their endpoints. Run them only against
an isolated test environment. Events, deliveries and audit rows remain until that test database
is destroyed. An interrupted run may also leave endpoints behind.

## Reproducible verification (CI)

CI runs both collections with Newman against the packaged image on every build, after the
end-to-end Compose smoke:

```sh
node postman/check-collections.mjs
docker build --progress=plain -t hookrelay-newman:ci postman/newman
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout --e2e --newman-image hookrelay-newman:ci
```

`scripts/verify-compose.py` starts a uniquely named disposable Compose project with PostgreSQL,
RabbitMQ, the backend (fan-out and dispatcher enabled) and a receiver container
(`scripts/smoke-receiver.py`), seeds two projects with randomly generated credentials and runs the
smoke collection once and the comprehensive collection once from the Newman container on the
Compose network (`base_url=http://backend:8080`, `management_url=http://backend:9090`,
`destination_base_url=https://receiver.smoke.test`, `delivery_receiver=true`), with `--bail`,
`--timeout-request 15000` and `--delay-request 250`. Newman writes JUnit XML to
`backend/build/reports/newman/newman-smoke.xml` and `newman-api.xml`; CI uploads them in the
`build-and-image-reports` artifact. A failing request fails the build. The runner always removes
its own containers, network and volumes; credentials live only in mode-0600 temporary files and
the disposable containers' environment, and are removed on exit. It does not access the normal
development Compose project.

The disposable stack raises the project request quota (`PROJECT_REQUESTS_PER_WINDOW`) because the
capacity test of each collection creates and deletes 1,000 endpoints in a few seconds; the quota
itself is proven by the backend's HTTP tests. Either Newman option implies `--fanout`, because both
collections wait for delivery rows; only `--e2e` enables the dispatcher.

### Receiver and network of the end-to-end smoke

The receiver answers by path: `/hook/ok` 200, `/hook/gone` 410, `/hook/flaky` 503 for the first
request of a `webhook-id` and 200 afterwards, plus the game-day modes `/hook/http503` (503 with
`Retry-After: 5`), `/hook/slowdrip` and `/hook/hold`, and `--plain-http PORT` for use behind a
TLS-terminating proxy (remediation step R8.3). It records every request and never verifies
signatures; `verify-compose.py` verifies them itself.

No application property is relaxed. The Compose network uses a globally routable unicast IPv4
block, so the backend's SSRF policy accepts the receiver's address (the block's `.10`) at
registration and at connection time. Each run takes a random `/24` of `11.111.0.0/16` that no
Docker network on the host overlaps, so a concurrent run or a network left by a killed run does not
stop the next one; `--smoke-subnet` sets the block explicitly and is refused, naming the network,
when it overlaps one. The block is shadowed only inside the disposable bridge; traffic to it never
leaves the host. An ephemeral CA signs a one-day certificate for
`receiver.smoke.test` only, and the backend trusts it through the JVM's standard
`javax.net.ssl.trustStore` properties. `wrong.smoke.test` resolves to the same receiver but is not
in the certificate, so its delivery must dead-letter with `TLS_FAILURE`.

### Newman image admission

Newman runs only in CI and only in a disposable container: `postman/newman/Dockerfile` installs
Newman 6.2.3 with `npm ci --ignore-scripts` from the committed lock file in a build stage of the
digest-pinned `node:26.13.0-alpine3.24` image, and runs it as the `node` user from a runtime
stage on the same base without the npm CLI and with Alpine's security fixes applied. The official `postman/newman`
image is not used: its newest tag (6.1.3, published 2024-06-10) runs Node.js 16.20.2 on Alpine
3.18, both past end of life. On 2026-12-03 `npm audit` reported 19 vulnerable packages (1
Critical, 12 High, 6 Moderate) in Newman 6.2.3's own dependency tree; seven same-major `overrides`
in `postman/newman/package.json` leave three advisories (one High, two Moderate), none reachable
in this use. The admission
record, with the advisory review and the remaining exceptions, is in
`docs/dependency-review.md` ("CI test-harness images"). CI also scans the built image with
Trivy at the same HIGH/CRITICAL gate as the application image
(`scripts/scan-containers.sh hookrelay-newman:ci=postman/newman/trivyignore.yaml`). The
maintainer approved the High faker advisory as an exception that expires on 2027-03-03, and the
reviewed ignore file `postman/newman/trivyignore.yaml` lists only that advisory; any other High or
Critical finding fails the build until the maintainer approves a recorded exception. It is not a production or build dependency; review it
again before every Newman or override change.

## Local runs

With a locally installed Newman, the same runner can use the binary instead of the image (the
collections then reach the published loopback ports):

```sh
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout --e2e --newman newman
```

Review the advisories of your installed Newman version before use. Do not run arbitrary
third-party collections or give this runner production secrets.

## Manual Postman use

The filenames contain literal `%20` characters. Import these exact files:

- `HookRelay%20API.postman_collection.json`
- `HookRelay%20Smoke%20Tests.postman_collection.json`
- `environments/HookRelay%20Development.postman_environment.json`

Set `base_url`, `management_url`, `api_key`, `project_id` (project A), `other_api_key` (project B),
`destination_base_url` and `delivery_receiver`. `management_url` is the backend's private
management listener (port 9090), where the Health request reads `/actuator/health/readiness`; the
API listener serves no Actuator path. That port is never published, so set it only where the
runner can reach it, for example on the test host's private network. The API keys must belong to
different projects. Both environment files contain only placeholders. The file named Production
is a template, not permission to run these mutating tests against production.

`destination_base_url` is the base of every endpoint URL the collections register. The
environment files default to `https://8.8.8.8` with `delivery_receiver=false`: use that only
against a deployment whose dispatcher is disabled (the default), where deliveries stay `PENDING`
and nothing is sent. The `Deliveries` folder then requires only fan-out, and its outcome-dependent
assertions take their dispatcher-off form (no dead letters; replay answers 409 because the
delivery is not `DEAD_LETTERED`). Never run the collections against a deployment with the
dispatcher enabled unless `destination_base_url` points at a receiver you control that serves
`/hook/ok` and `/hook/gone` as `scripts/smoke-receiver.py` does; then set
`delivery_receiver=true`.

**Request quota.** The capacity test in each collection sends about 2,000 requests with project
A's key within a few seconds, so a run needs a project request quota well above the default
1,000 requests per 60 s: start the test deployment with
`PROJECT_REQUESTS_PER_WINDOW` raised (the disposable CI stack uses 100,000), and never lower the
quota of a shared deployment for it. With the default quota the endpoint creation meets `429`
before the 1,000-endpoint `409`, and the test fails with "Project request quota admits the
capacity test". Its cleanup retries a `DELETE` answered `429`, `5xx` or a network error after
`Retry-After` (at most 60 s, five tries per endpoint, 180 s of waiting in total), and the test
"Every capacity-test endpoint deleted" fails with the IDs of any endpoint it could not delete;
delete those by hand.

Each run creates unique URLs and idempotency keys. Runtime IDs use local collection variables;
credentials and returned signing secrets are never saved by test scripts. Cross-project tests
first create a real endpoint, subscription, event and delivery using project B, prove ownership
with a successful read, then attempt access using project A. Length tests send valid JSON and
require the relevant field's validation error. Successful create operations require 201;
conflicts cannot silently count as setup. Polling requests ("Wait for deliveries") repeat
themselves at most 120 times with `pm.execution.setNextRequest`.

To run one collection manually:

```sh
newman run 'postman/HookRelay%20API.postman_collection.json' \
  -e /path/to/private-test-environment.json --bail --timeout-request 15000 --delay-request 250
```

## Lint and contract

`node postman/check-collections.mjs` parses raw JSON bodies and JavaScript scripts, requires an
assertion on every request, keeps the API on `base_url` and Actuator on `management_url`, requires
cross-project requests to use an existing foreign resource (`foreignEndpointId`,
`foreignDeliveryId` or `foreignEventId`) with project A's key, and refuses a literal
`https://8.8.8.8` in bodies and scripts (destinations come from `destination_base_url`). Pass a
directory to lint other collection files.

The API contract is maintained in `docs/openapi.yaml`. Backend contract tests compare
its operations, DTO fields and length constraints with the implementation, prove every
documented status, header and problem example with a named HTTP test against the running
application, and fail when an HTTP test sees an undocumented status (`docs/testing.md`, API
contract).
