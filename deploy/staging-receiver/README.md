# Staging webhook receiver

Remediation step R8.3, ruling X-20 ([ADR-024](../../docs/architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)).
A standing HTTPS destination on a public DNS name with a publicly trusted certificate, for the
staging application and the R9.2 game day. Because it is a public address on 443 with a Let's
Encrypt certificate, HookRelay's address policy, connection pinning and hostname verification accept
it exactly as they accept a customer endpoint, with the JDK's default trust store: nothing in the
application is relaxed and no private CA is injected anywhere.

**Status (2026-12-12):** the project was exercised locally with Caddy's internal CA in place of
ACME (routes, plain-HTTP mode, request log). Its host `hr-staging-receiver` (`Standard_B2ts_v2`)
and the name `receiver.staging.hook-relay.dev` were provisioned on 2026-12-11; the project has not
been deployed there yet. R8.3 made the acceptance check below mandatory before the first beta
deployment; the beta host was deployed (2026-12-06) before any receiver host existed, so the check
has not run and is owed by R9.2, which runs it on staging; the staging procedure is
[staging-deployment.md, sections 12 and 20](../../docs/operations/staging-deployment.md#12-the-staging-receiver-on-hr-staging-receiver).
Memory: the two services' limits (128 MiB each) fit the receiver VM's about 502 MiB free after
provisioning without a change; keep `RECEIVER_LOG_DIR` on the data disk
(`/srv/hookrelay-data/receiver-log`) so a long game day's log does not fill the OS disk.

## What runs

- `receiver`: `scripts/smoke-receiver.py` (remediation step R7.3), unchanged, in plain-HTTP mode on
  port 8080 inside the project network, in the digest-pinned `python:3.13.18-alpine` image, as uid
  10003 with a read-only root filesystem and no capability. Routes: `/hook/ok` 200, `/hook/gone` 410,
  `/hook/flaky` 503 then 200, and the game-day modes `/hook/http503` (503 with `Retry-After: 5`),
  `/hook/slowdrip` (one body byte every 4.9 s) and `/hook/hold` (never answers). Every request is
  appended to `requests.jsonl` in `RECEIVER_LOG_DIR` (path, headers, base64 body, time). The
  receiver never verifies signatures: the checker does.
- `caddy`: the digest-pinned Caddy of `deploy/compose.prod.yml`, non-root without capabilities,
  publishing 80 and 443 for `RECEIVER_PUBLIC_HOST`, with a Let's Encrypt certificate and
  `reverse_proxy receiver:8080` (streamed, so slow-drip reaches the client byte by byte).

It is a separate Compose project with its own network; it never joins `compose.prod.yml`'s networks.
It needs ports 80 and 443, which Caddy of the application already holds, so it runs on **a host other
than the application's**: a second small VM is the simplest
([the Azure variant](../azure/README.md#variant-the-staging-webhook-receiver-host), R8.3a).

## Host preparation

1. A public DNS name `receiver.staging.<domain>` with an A record to the receiver host's public IPv4
   address and no AAAA record (Caddy's ports are published on IPv4 only, as in `compose.prod.yml`),
   and 80/tcp, 443/tcp and 443/udp open to the Internet (HTTP-01 and TLS-ALPN-01 challenges come
   from Let's Encrypt's servers, whose addresses are not published).
2. Docker Engine and the Compose plugin as in [deploy/README.md](../README.md#host-prerequisites).
3. The repository checked out (the receiver mounts `scripts/smoke-receiver.py` read-only).
4. The request log directory: `install -d -o 10003 -g 10003 -m 0750 /var/lib/hookrelay-receiver`.
5. `cp deploy/staging-receiver/.env.example deploy/staging-receiver/.env` and set
   `RECEIVER_PUBLIC_HOST`, `ACME_EMAIL` and `RECEIVER_LOG_DIR`.

```bash
docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml up -d --wait
curl -sS -o /dev/null -w '%{http_code}\n' -X POST https://receiver.staging.<domain>/hook/ok   # 200
```

Game-day controls: `down` is `docker compose ... stop receiver` (Caddy then answers 502), `up` is
`docker compose ... start receiver`.

**Let's Encrypt limits.** Keep the `caddy_data` volume: it holds the account key and certificates.
Let's Encrypt allows 50 certificates per registered domain and 5 duplicate certificates per week, and
5 failed validations per host name per hour; a test loop that recreates the volume exhausts the
duplicate limit within a day. Use Let's Encrypt's staging CA for experiments
(`acme_ca https://acme-staging-v02.api.letsencrypt.org/directory` in the global options; the
application would then reject the certificate, which is the expected `TLS_FAILURE`).

## Acceptance check (criterion 13 of remediation step R8.3)

Run from the staging application host (deployed with `deploy/compose.prod.yml`, dispatcher and
fan-out enabled) against the receiver:

1. Register `https://receiver.staging.<domain>/hook/ok` with `POST /v1/endpoints`, subscribe it to an
   event type, and send one event with `POST /v1/events`.
2. `GET /v1/events/{eventId}/deliveries`, then `GET /v1/deliveries/{id}`: status `DELIVERED`.
   `GET /v1/deliveries/{id}/attempts`: exactly one attempt, `SUCCEEDED`, `httpStatus` 200.
3. The receiver log holds the request: `grep '"path":"/hook/ok"' /var/lib/hookrelay-receiver/requests.jsonl`
   shows one line whose `webhook-id` header is the delivery id.
4. The application uses the JDK default trust store:
   `docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec backend sh -c 'echo "$JAVA_TOOL_OPTIONS"'`
   prints an empty line (no `trustStore`), and `hookrelay.delivery.transport.ssl-bundle` is unset.

A `TLS_FAILURE` attempt, or any trust-store override, fails the check. Record the delivery and
attempt JSON and the log line in the R9.2 evidence (`docs/verification/`).
