# HookRelay HTTP collections

The comprehensive collection has 92 requests; the smoke collection has 44; the read-only smoke
collection has 5. The first two end with a `Deliveries` folder (remediation step R7.3) that covers
the delivery history and event read API: it waits for fan-out, lists, filters and pages deliveries,
reads a delivery with its attempts and cycles, reads the event with its data
(`Cache-Control: no-store`), uses the `status=DEAD_LETTERED` view, checks 400s and cross-project
404s, and cleans up. Only the comprehensive collection replays a dead letter (202, then an
idempotent repeat with 200, then a conflicting reason with 409). The comprehensive collection has
at least one request for every operation of `docs/openapi.yaml`, and every status any of the three
collections asserts with `pm.response.to.have.status` is documented for its operation
(`OpenApiContractTest`).

The comprehensive and the smoke collection mutate data: they create endpoints and subscriptions,
update state, rotate a signing secret, ingest events, replay a delivery and delete their endpoints.
Their run guard lets them run only with a `local` or `staging` environment. Events, deliveries and
audit rows remain until that environment's database is destroyed. An interrupted run may also leave
endpoints behind. The read-only smoke collection changes nothing and may run anywhere.

## Environments

`environments/` holds one template per deployment environment of
[`deploy/README.md`](../deploy/README.md#environments). Every file defines the same variables:
`base_url`, `management_url`, `api_key`, `other_api_key`, `project_id`, `destination_base_url`,
`delivery_receiver` and `environment_kind`. API keys and project IDs are `PLACEHOLDER_` values in
every file, and so is every host that is not the local machine; the lint enforces it. The internal
test environment of CI has no file: the runner generates its own throwaway environment
(`environment_kind=local`).

| File | `environment_kind` | Collections that may run | Prerequisites | `management_url` |
|---|---|---|---|---|
| `HookRelay%20Local.postman_environment.json` | `local` | all three | root `docker-compose.yml` or the backend on the host; fan-out enabled (`FANOUT_ENABLED`, `FANOUT_ROLLOUT_REVIEWED`, `FANOUT_ACCEPT_EVENTS_FROM`) for the `Deliveries` folders; `PROJECT_REQUESTS_PER_WINDOW` raised for the capacity tests; dispatcher off with the default `destination_base_url` (`https://8.8.8.8`, `delivery_receiver=false`) | `http://localhost:9090` when the backend runs on the host; Compose never publishes 9090, so set a `PLACEHOLDER_` current value there to skip the Health request |
| `HookRelay%20Staging.postman_environment.json` | `staging` | all three | the staging VM (the R9.2 game-day host), which is also the QA environment; a project pair of its own for these tests; `PROJECT_REQUESTS_PER_WINDOW` raised for the run (it applies to every project of the deployment, so only on staging); with the dispatcher on, `destination_base_url` is the staging receiver (`https://receiver.staging.<domain>`, `deploy/staging-receiver/`) with `delivery_receiver=true` | the SSH tunnel below |
| `HookRelay%20Beta.postman_environment.json` | `beta` | read-only smoke only | the private beta host (`deploy/compose.prod.yml`, API host `api.<domain>`); one project's `api_key` and `project_id`; the default quota suffices | the SSH tunnel below |
| `HookRelay%20Production.postman_environment.json` | `production` | read-only smoke only | paid production (future); a template, not permission to run anything else there | a placeholder until its topology exists; the Health request is skipped |

**Local values, never committed.** Import a template, then enter the real `base_url`, API keys,
project ID and, if needed, `management_url` as local values only. In the Postman app (v12) a
variable has one value, local to your installation by default: type it in the *Value* column and do
not click *Share* for these values, which would sync them to your teammates' workspace. In the
Postman VS Code extension, which still has two columns, enter them in *Current value* and leave
*Initial value* at the placeholder. Never export a filled environment into this repository. For Newman, copy the template to a private file
outside the repository (mode 0600), fill it there and delete it after the run; do not pass keys as
command-line arguments, which shells and CI logs may record.

**Reaching `management_url` on a deployed host.** Port 9090 (health, Prometheus, info; no
authentication, ADR-022) is never published. In the `deploy/compose.prod.yml` topology (staging and
beta) the backend has the fixed address `172.30.0.20` on the internal `edge` network, and the host
firewall (`deploy/egress/hookrelay-egress.nft`, chain `from_edge`) admits only Caddy on that
network. A connection that the host itself opens is not forwarded traffic, and its replies pass the
input chain as established, so an operator whose address is in the SSH allowlist can forward a
local port through the host's sshd:

```sh
ssh -N -L 127.0.0.1:19090:172.30.0.20:9090 deploy@<host>
```

and set the current value of `management_url` to `http://127.0.0.1:19090` while the tunnel is open.
Verified on 2026-12-05 with Docker Engine 29.10.1 in Docker and the policy loaded by
`load-egress-policy.sh`: a container on `edge` other than Caddy got no answer from
`172.30.0.20:9090`, the host's own connection and a connection through `ssh -L` got 200, and the
`edge_denied` counter did not grow. Ubuntu 24.04's OpenSSH 9.6p1 with the host's
`/etc/ssh/sshd_config.d/10-hookrelay.conf` reports `allowtcpforwarding yes` and `permitopen any`.
Not yet tried on a real staging or beta host (R9.2). Without the tunnel, keep the placeholder:
every Health request skips itself while `management_url` contains `PLACEHOLDER`.

## Run guard

The collection-level pre-request script of both mutating collections runs before every request. When
the selected environment's `environment_kind` is not `local` or `staging` (beta, production,
missing or unknown; only the environment scope counts, not a collection or global variable), it
records a failing test, "Run guard: environment_kind is local or staging", whose message starts with
`Refusing to run a mutating collection with environment_kind "beta"`, then calls
`pm.execution.setNextRequest(null)` and `pm.execution.skipRequest()`. The request is not sent and
the run ends, with or without `--bail`. A thrown error alone would not be enough: without `--bail`
Newman still sends the request after a failing pre-request script. With the pinned Newman 6.2.3
(postman-runtime 7.39.1, postman-sandbox 4.7.1) a `beta`, `production`, unknown or missing kind
ends the run with exit status 1 and zero requests sent; CI proves it on every build (below).

## Read-only smoke collection

`HookRelay%20Read-only%20Smoke.postman_collection.json` sends only `GET` requests without a body or
an idempotency key, has no polling loop and no capacity test, and sends nothing from scripts:

| Request | Asserts |
|---|---|
| Health (management port readiness) | 200 and `status` `UP` on `management_url`; skipped while `management_url` is a placeholder |
| List endpoints (first page of one) | `GET /v1/endpoints?page=0&size=1` with `api_key`: 200, `Cache-Control: no-store`, the page shape, only documented fields of project `project_id`, no signing secret, the echoed `X-Request-Id`, and `Strict-Transport-Security` when `base_url` is HTTPS (the edge's header, `docs/openapi.yaml`) |
| List endpoints without credentials | 401 `application/problem+json` with `WWW-Authenticate: ApiKey realm="hookrelay"` |
| List deliveries (first page of one) | `GET /v1/deliveries?limit=1`: 200, `Cache-Control: no-store`, only documented delivery fields of project `project_id` |
| Unknown event | `GET /v1/events/<random UUID>`: 404 problem |

Each request sends `X-Request-Id: postman-read-only-<run UUID>`, so the run can be found in
HookRelay's logs. A run whose `base_url`, `api_key` or `project_id` is still a placeholder stops
before its first request, like the run guard. It needs `api_key` and `project_id` of one project;
`other_api_key`, `destination_base_url` and `delivery_receiver` are not read. Five requests fit any
project quota.

## Reproducible verification (CI)

CI runs all three collections with Newman against the packaged image on every build, after the
end-to-end Compose smoke:

```sh
node postman/check-collections.mjs
docker build --progress=plain -t hookrelay-newman:ci postman/newman
python3 scripts/verify-compose.py --image hookrelay-review:local --fanout --e2e --newman-image hookrelay-newman:ci
```

`scripts/verify-compose.py` starts a uniquely named disposable Compose project with PostgreSQL,
RabbitMQ, the backend (fan-out and dispatcher enabled) and a receiver container
(`scripts/smoke-receiver.py`) and seeds two projects with randomly generated credentials. From the
Newman container on the Compose network (`base_url=http://backend:8080`,
`management_url=http://backend:9090`, `destination_base_url=https://receiver.smoke.test`,
`delivery_receiver=true`, `environment_kind=local`) it first proves the run guard (`newman-guard`):
the smoke collection with `environment_kind=beta`, without `--bail`, must exit non-zero, report the
guard's refusal, send no request (the request count of Newman's JSON export, which stays in the
private temporary directory because it contains the environment) and leave the row counts of
`endpoints`, `endpoint_subscriptions` and `events` unchanged. It then runs the smoke, the
comprehensive and the read-only collection once each, with `--bail`, `--timeout-request 15000` and
`--delay-request 250`. Newman writes JUnit XML to `backend/build/reports/newman/newman-smoke.xml`,
`newman-api.xml` and `newman-readonly.xml`; CI (job `image-smoke` of `.github/workflows/verify.yml`)
uploads them in the `image-smoke-reports` artifact. A failing request fails the build. The runner always removes its own containers, network
and volumes; credentials live only in mode-0600 temporary files and the disposable containers'
environment, and are removed on exit. It does not access the normal development Compose project.

The disposable stack raises the project request quota (`PROJECT_REQUESTS_PER_WINDOW`) because the
capacity test of each mutating collection creates and deletes 1,000 endpoints in a few seconds; the
quota itself is proven by the backend's HTTP tests. Either Newman option implies `--fanout`, because
the mutating collections wait for delivery rows; only `--e2e` enables the dispatcher.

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
- `HookRelay%20Read-only%20Smoke.postman_collection.json`
- the template of the target environment from `environments/` (see Environments)

Set the current values of `base_url`, `management_url`, `api_key`, `project_id` (project A),
`other_api_key` (project B), `destination_base_url` and `delivery_receiver`; leave
`environment_kind` as the template sets it. `management_url` is the backend's private management
listener (port 9090), where the Health request reads `/actuator/health/readiness`; the API listener
serves no Actuator path. That port is never published, so set it only where the runner can reach
it (see Environments). The API keys must belong to different projects.

`destination_base_url` is the base of every endpoint URL the mutating collections register. The
local template defaults to `https://8.8.8.8` with `delivery_receiver=false`: use that only
against a deployment whose dispatcher is disabled (the default), where deliveries stay `PENDING`
and nothing is sent. The `Deliveries` folder then requires only fan-out, and its outcome-dependent
assertions take their dispatcher-off form (no dead letters; replay answers 409 because the
delivery is not `DEAD_LETTERED`). Never run the collections against a deployment with the
dispatcher enabled unless `destination_base_url` points at a receiver you control that serves
`/hook/ok` and `/hook/gone` as `scripts/smoke-receiver.py` does; then set
`delivery_receiver=true`.

**Request quota.** The capacity test in each mutating collection sends about 2,000 requests with project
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

To run one collection manually, with a filled private copy of a template:

```sh
newman run 'postman/HookRelay%20API.postman_collection.json' \
  -e /path/to/private-test-environment.json --bail --timeout-request 15000 --delay-request 250
newman run 'postman/HookRelay%20Read-only%20Smoke.postman_collection.json' \
  -e /path/to/private-beta-environment.json --timeout-request 15000
```

## Lint and contract

`node postman/check-collections.mjs` parses raw JSON bodies and JavaScript scripts, requires an
assertion on every request, keeps the API on `base_url` and Actuator on `management_url`, requires
cross-project requests to use an existing foreign resource (`foreignEndpointId`,
`foreignDeliveryId` or `foreignEventId`) with project A's key, and refuses a literal
`https://8.8.8.8` in bodies and scripts (destinations come from `destination_base_url`). It also
enforces this file's safety rules, each with a message naming the file and the rule:

- every environment template defines exactly the variables listed under Environments, as enabled
  strings; `environment_kind` is `local`, `staging`, `beta` or `production` and matches the file
  name; the four templates exist;
- `api_key`, `other_api_key`, `project_id`, any variable whose name contains key, secret, token or
  password, and any variable of Postman type `secret` holds a `PLACEHOLDER_` value;
- the host of every URL value is `localhost`, `127.0.0.1` or `[::1]`, or a `PLACEHOLDER_` value;
  the only exception is the local template's `destination_base_url` of `https://8.8.8.8` with
  `delivery_receiver=false`;
- the read-only collection exists and sends only `GET` or `HEAD` requests, without a body or an
  `Idempotency-Key`, and its scripts neither call `pm.sendRequest` nor `setNextRequest` with
  anything but `null`;
- every other collection has the run guard: its collection-level pre-request script runs against a
  stub of the sandbox API and must record a failing test, `setNextRequest(null)` and
  `skipRequest()` for `beta`, `production`, a missing, an empty or an unknown kind, before
  anything else can throw (placeholder credentials), and must let `local` and `staging` run.

Pass a directory to lint other files; it must contain the collections and an `environments/`
directory.

The API contract is maintained in `docs/openapi.yaml`. Backend contract tests compare
its operations, DTO fields and length constraints with the implementation, prove every
documented status, header and problem example with a named HTTP test against the running
application, and fail when an HTTP test sees an undocumented status (`docs/testing.md`, API
contract).
