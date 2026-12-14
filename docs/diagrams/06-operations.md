# 6. Operations

How the private beta runs: one hardened host with Docker Compose
([ADR-024](../architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)),
releases built and signed by GitHub Actions, secrets rendered to files in memory at an unlock
after every boot, PostgreSQL backed up to
Azure Blob Storage, and an observability stack that is ready as a Compose profile but not yet part
of the beta host. The procedures themselves are in [`deploy/README.md`](../../deploy/README.md),
[`docs/release-process.md`](../release-process.md), [`docs/secrets.md`](../secrets.md),
[`docs/operations/backup-restore.md`](../operations/backup-restore.md) and the
[runbooks](../runbooks/README.md).

## 6.1 Deployment of the beta host

Only Caddy publishes ports, IPv4 only. Every Compose network has a fixed subnet, fixed addresses and
a fixed bridge name, because the host's nftables policy (`table inet hookrelay_egress`, loaded by
`hookrelay-egress.service` before Docker starts) keys on them. `edge`, `data` are internal networks;
`egress` is the backend's only route out (TCP 443 and DNS), `backup` is PostgreSQL's only route out.
The management port 9090 is never published: only Caddy's readiness probe reaches it, over `edge`.
PostgreSQL 5432 and RabbitMQ 5672 accept only the backend's address on `data`, and PostgreSQL also
Keycloak's (step A.1). Keycloak (`172.30.0.30` on `edge`, `172.29.0.12` on `data`, 1,024 MiB) is
reached on port 8080 by Caddy's sign-in site and by the backend (JWKS, Admin REST API); its
management port 9000 is closed to every other container. Its only route out, `kc-egress`, exists
only with the SMTP overlay (`deploy/compose.smtp.yml`; staging in bounded verification windows, the beta once enabled, never production). The dashboard
(`frontend`, step F.3, `172.30.0.40` on `edge` only, 512 MiB) is reached on port 3000 by Caddy's
dashboard site alone, and reaches only the backend's 8080 and Keycloak's 8080; it has no route out.
Every container runs read-only, as a non-root user, with all capabilities dropped and
`no-new-privileges`.

```mermaid
flowchart LR
    internet["Internet clients"]:::external
    receivers["Webhook receivers, port 443"]:::external
    blob["Azure Blob Storage<br/>hookrelay-backups"]:::external
    acme["Let's Encrypt"]:::external
    admin["Operator, SSH 22<br/>from ssh_allowed only"]:::person

    subgraph host["Azure VM: nftables input policy drop, hookrelay_egress forward rules"]
        caddy["caddy<br/>ingress 172.27.0.10, edge 172.30.0.10<br/>published 80/tcp, 443/tcp, 443/udp"]:::container
        backend["backend<br/>edge 172.30.0.20 :8080 and :9090<br/>data 172.29.0.20, egress 172.28.0.20"]:::container
        postgres[("postgres<br/>hookrelay-postgres with pgBackRest<br/>data 172.29.0.10 :5432, backup 172.31.0.10")]:::store
        rabbitmq[("rabbitmq<br/>data 172.29.0.11 :5672<br/>management 15672 not published")]:::store
        keycloak["keycloak<br/>edge 172.30.0.30 :8080, data 172.29.0.12<br/>management 9000 closed"]:::container
        frontend["frontend (dashboard)<br/>edge 172.30.0.40 :3000 only"]:::container
        volumes[("volumes caddy_data,<br/>postgres_data, rabbitmq_data")]:::store
    end
    smtp["Resend SMTP relay smtp.resend.com:465<br/>(Q-A03; beta and staging, never production)"]:::planned

    internet -->|"80, 443 to hr-ingress 172.27.0.0/24"| caddy
    caddy -->|"edge 172.30.0.0/24, internal:<br/>:8080 API, :9090 readiness probe"| backend
    backend -->|"data 172.29.0.0/24, internal: 5432"| postgres
    backend -->|"data: 5672"| rabbitmq
    backend -->|"egress 172.28.0.0/24: TCP 443 only,<br/>bogons, Azure platform IP and IPv6 dropped"| receivers
    postgres -->|"backup 172.31.0.0/24: TCP 443 to the<br/>backup endpoints, inbound dropped"| blob
    caddy -->|"ingress: ACME"| acme
    caddy -->|"edge: :8080, sign-in site only"| keycloak
    backend -->|"edge: :8080 JWKS and Admin REST API"| keycloak
    caddy -->|"edge: :3000, dashboard site only"| frontend
    frontend -->|"edge: :8080 console API"| backend
    frontend -->|"edge: :8080 token endpoint and JWKS"| keycloak
    keycloak -->|"data: 5432, database keycloak"| postgres
    keycloak -.->|"kc-egress 172.32.0.0/24: TCP 465 only,<br/>only with the SMTP overlay"| smtp
    admin --> host
    caddy -.- volumes
    postgres -.- volumes
    rabbitmq -.- volumes

    classDef person fill:#08427b,stroke:#052e56,color:#ffffff
    classDef container fill:#438dd5,stroke:#2e6295,color:#ffffff
    classDef store fill:#f5d76e,stroke:#b8a046,color:#000000
    classDef external fill:#8a8a8a,stroke:#5f5f5f,color:#ffffff
    classDef planned fill:#ffffff,stroke:#999999,color:#666666,stroke-dasharray:5 5
```

Caddy deletes `X-Api-Key`, `Authorization`, `Proxy-Authorization`, `Cookie` and `Set-Cookie` from
its logs, drops the client's `X-Forwarded-Prefix`, `X-Forwarded-Port`, `X-Forwarded-Ssl`,
`X-Real-IP` and `Forwarded` headers before proxying, adds HSTS, and answers `/actuator` with `404`;
it requests certificates from Let's Encrypt (falling back to ZeroSSL, Caddy's default). The sign-in
site serves only `/realms/hookrelay/*` and `/resources/*` and answers 404 for `/admin/`,
`/realms/master/` and `/metrics`; the API site answers 404 for `/v1/console/*`. The dashboard site
sends `Referrer-Policy: same-origin` instead of `no-referrer`, routes only to a dashboard whose
`/healthz` answers, and its access log also drops `Location`, `Referer` and the callback's `code`,
`state`, `session_state` and `iss`. Sources:
[`compose.prod.yml`](../../deploy/compose.prod.yml), [`compose.smtp.yml`](../../deploy/compose.smtp.yml),
[`Caddyfile`](../../deploy/caddy/Caddyfile), [`keycloak-site.caddy`](../../deploy/caddy/keycloak-site.caddy),
[`dashboard-site.caddy`](../../deploy/caddy/dashboard-site.caddy),
[`hookrelay-site.caddy`](../../deploy/caddy/hookrelay-site.caddy),
[`hookrelay-egress.nft`](../../deploy/egress/hookrelay-egress.nft),
[`hookrelay-egress.service`](../../deploy/egress/hookrelay-egress.service),
[`deploy/azure/README.md`](../../deploy/azure/README.md).

## 6.2 Release pipeline

A SemVer tag `vX.Y.Z` on `main` runs [`release.yml`](../../.github/workflows/release.yml). Nothing
is pushed until every gate has passed on the exact image; a manual run defaults to a dry run that
stops before publication. The backend image is scanned, pushed, signed and recorded by digest, and
so, with their own gates, are `hookrelay-postgres`, `hookrelay-keycloak` and, since step F.3, the
dashboard image `hookrelay-frontend`, whose attested SBOM is its checked image SBOM
([`docs/release-process.md`](../release-process.md)).

```mermaid
flowchart TD
    tag["git tag vX.Y.Z on main"] --> verify["job verify: every gate of verify.yml"]
    verify --> wrapper["verify the Gradle Wrapper JAR checksum"]
    wrapper --> build["build the release image from source,<br/>strict dependency verification"]
    build --> trivy["Trivy gate on the backend image:<br/>HIGH or CRITICAL fails"]
    trivy --> pgimage["build hookrelay-postgres with pgBackRest<br/>and hookrelay-keycloak, their Trivy gates"]
    pgimage --> feimage["build hookrelay-frontend, Trivy gate without exceptions,<br/>check-frontend-sbom.py on its image SBOM"]
    feimage --> smoke["smoke test of the exact backend image in isolated<br/>Compose services; dashboard image: read-only, uid 1000, /healthz"]
    smoke --> sbom["CycloneDX SBOM of the application, image SBOMs,<br/>scan reports, the dashboard's lock-file inventory"]
    sbom --> dry{"dry run?"}
    dry -->|"yes"| stop["stop: nothing pushed, signed or released"]
    dry -->|"no"| push["push the images to GHCR, compare each digest<br/>with the scanned image, write the digest files"]
    push --> cosign["cosign keyless: sign the digests, attest the application SBOM<br/>and the dashboard's image SBOM, verify signatures and attestations"]
    cosign --> release["gh release create with digest files, SBOMs,<br/>scan reports and the unattested inventory"]
```

## 6.3 Deploying and rolling back with deploy.sh

`deploy/bin/deploy.sh` runs as root on the host, under a lock, and checks everything before the
first container changes. A successful deployment records its image in `deploy/.last-good` and moves
the one before to `deploy/.last-good.previous`; `--rollback` redeploys that previous release with
the same checks and never touches the database. Because migrations are forward-only, a rollback is
only safe to a release that runs on the current schema; releases that contract the schema are
labelled `no-rollback`
([runbook](../runbooks/deploy-rollback-rollforward.md),
[ADR-027](../architecture.md#adr-027-schema-migration-policy--forward-only-flyway-with-stated-lock-behaviour)).

```mermaid
flowchart TD
    run["sudo deploy/bin/deploy.sh, run by unlock.sh after a boot<br/>optionally --check, --rollback,<br/>--recreate-backend, --recreate-postgres"] --> guard["root, no DOCKER_HOST or DOCKER_CONTEXT,<br/>flock /run/lock/hookrelay-deploy.lock"]
    guard --> rb{"--rollback?"}
    rb -->|"yes"| prev["HOOKRELAY_IMAGE = deploy/.last-good.previous,<br/>refused when none is recorded"]
    rb -->|"no"| envcheck
    prev --> envcheck["check deploy/.env.prod: plain KEY=VALUE, known keys, images pinned by digest,<br/>postgres, keycloak and frontend digests match their release assets"]
    envcheck --> secrets["check the secret files: on tmpfs, no unencrypted swap, no age identity on disk,<br/>root-owned 0444 in a 0700 directory, no default passwords, valid retired-key directory"]
    secrets --> fw["host firewall loaded"]
    fw --> cfg["docker compose config, Compose environment equals the checked values"]
    cfg --> checkonly{"--check?"}
    checkonly -->|"yes"| done0["exit 0"]
    checkonly -->|"no"| sig["HOOKRELAY_REQUIRE_SIGNATURE=true: cosign verify signature and SBOM attestation<br/>of the backend and the dashboard image"]
    sig --> pull["docker compose pull"]
    pull --> up["docker compose up --detach --wait<br/>or recreate only backend or postgres"]
    up --> defs["rabbitmqctl import_definitions,<br/>policies hookrelay-events and hookrelay-dlq present"]
    defs --> smoke["smoke: https://host/v1/endpoints answers 401 with HSTS,<br/>/actuator/health answers 404, the dashboard host's /healthz 200"]
    smoke --> record["write deploy/.last-good, move the old value to .last-good.previous"]
    record --> unlocked["host-state.py mark-unlocked:<br/>the scheduled jobs may run"]
    up -->|"failure"| hint["print the command that redeploys the last good release"]
    defs -->|"failure"| hint
    smoke -->|"failure"| hint
```

Source: [`deploy/bin/deploy.sh`](../../deploy/bin/deploy.sh). `--recreate-postgres` records nothing,
because the backend release does not change.

## 6.4 Secrets flow

Secrets never pass through environment variables or images, and since remediation step R8.4b never
reach a disk of the host. An operator-maintained SOPS file, encrypted for the host's age identity
and the maintainer's, lies on the host as ciphertext; after every boot the operator pipes the host
identity over SSH into `unlock.sh`, which keeps it in a private tmpfs file only while
`render-secrets.sh` renders into the tmpfs `HOOKRELAY_SECRETS_DIR` (`/run/hookrelay/secrets`), then
deletes it and deploys; Compose bind-mounts each file read-only, and the backend reads them as
Spring properties through the `prod` profile's `configtree` import. A running container keeps the
values it read at start; a change needs `deploy.sh --recreate-backend` or `--recreate-postgres`.
RabbitMQ reads `rabbitmq-application-password.conf` only when it initialises a new volume, so a new
`spring.rabbitmq.password` also needs `rabbitmqctl change_password hookrelay` (password on standard
input) with the backend recreation, as in
[secret-compromise.md](../runbooks/secret-compromise.md); keep the derived file equal to
`default_pass = <spring.rabbitmq.password>`, which `deploy.sh` checks
([ADR-025](../architecture.md#adr-025-secrets-handling--file-secrets-rotation-procedure-kms-deferred),
[runbooks/host-unlock.md](../runbooks/host-unlock.md)).

```mermaid
flowchart LR
    workstation["operator workstation or password manager:<br/>the host age identity, never on the VM's disks"]:::person -->|"ssh host 'sudo unlock.sh' < identity"| unlock
    unlock["deploy/bin/unlock.sh: check-secret-storage.py (tmpfs, no unencrypted swap,<br/>no identity on disk), identity into /run/hookrelay/.unlock.*/age.key (0600)"] --> render
    sops["SOPS file, age-encrypted (ciphertext on the OS disk)<br/>/etc/hookrelay/hookrelay.prod.enc.yaml"] --> render
    render["deploy/bin/render-secrets.sh --provider sops --age-key that file<br/>clean environment, decrypt and check in a private directory,<br/>then rename each file into place; the identity file is deleted"] --> dir["HOOKRELAY_SECRETS_DIR /run/hookrelay/secrets, tmpfs<br/>root 0700, files 0444, retired-key directory 0555"]
    dir --> deploy["transient unit hookrelay-unlock-deploy.service<br/>(detached from the SSH session):<br/>deploy.sh, then host-state.py run-overdue"]
    dir -->|"Compose file secrets, read-only bind mounts"| runsecrets["/run/secrets in the containers"]
    runsecrets --> backend["backend: spring.config.import<br/>optional:configtree:/run/secrets/<br/>hookrelay.signing.encryption-key,<br/>hookrelay.signing.decryption-keys.version,<br/>spring.datasource.password, spring.rabbitmq.password"]
    runsecrets --> pg["postgres: superuser and application passwords,<br/>pgBackRest SAS and cipher pass rendered into tmpfs /run/pgbackrest"]
    runsecrets --> mq["rabbitmq: conf.d default_pass"]

    classDef person fill:#08427b,stroke:#052e56,color:#ffffff
```

The host's lock state (`deploy/bin/host-state.py`, published as `hookrelay_host_unlocked`, alert
`HookRelayHostLocked`):

```mermaid
stateDiagram-v2
    [*] --> Locked: boot, hookrelay-host-state.service
    Locked --> Locked: a scheduled job is refused, logged and counted
    Locked --> Unlocking: ssh host 'sudo unlock.sh' < identity
    Unlocking --> Locked: storage check, identity, render or deploy.sh fails; the identity file is deleted
    Unlocking --> Unlocked: deploy.sh succeeds, host-state.py mark-unlocked
    Unlocked --> Unlocked: overdue jobs run once, timers run, unlock.sh again re-renders and redeploys
    Unlocked --> Locked: reboot, VM stop and start, or host-state.py lock
```

While locked, Docker starts Caddy (no secret), which answers 503 for the API and 502 for the
sign-in host, and refuses every container whose secret file is missing
([docs/secrets.md](../secrets.md#after-every-boot-the-host-is-locked)).

Sources: [`unlock.sh`](../../deploy/bin/unlock.sh), [`check-secret-storage.py`](../../deploy/bin/check-secret-storage.py),
[`host-state.py`](../../deploy/bin/host-state.py), [`render-secrets.sh`](../../deploy/bin/render-secrets.sh),
[`application-prod.yml`](../../backend/src/main/resources/application-prod.yml),
[`render-pgbackrest.sh`](../../deploy/postgres/render-pgbackrest.sh),
[`docs/secrets.md`](../secrets.md). Runbooks: [secret compromise](../runbooks/secret-compromise.md),
[signing master key rotation](../runbooks/signing-master-key-rotation.md), [unlock](../runbooks/host-unlock.md).

## 6.5 Backups and the restore drill

PostgreSQL is the only state that must be restored; RabbitMQ holds only transient notifications and
its definitions are exported for reference. pgBackRest runs inside the database container and writes
an encrypted repository to Azure Blob Storage; a nightly `pg_dump` is an independent, age-encrypted
second copy. The restore drill restores into a fresh container and proves the result with a
manifest comparison, optionally by starting the backend against it. The signing master key is not
in the database: a restore is useless without the keys of its era (escrow in
[`docs/secrets.md`](../secrets.md)).

```mermaid
flowchart LR
    pg[("postgres")] -->|"archive_command, continuous,<br/>archive_timeout 60s"| repo
    timers["deploy/systemd timers, hookrelay-job@:<br/>refused while the host is locked;<br/>unlock.sh runs the overdue ones once"] --> full
    timers --> dump
    timers --> mqdefs
    full["pgbackrest.sh backup full, Sunday 01:30 UTC<br/>backup diff, other days 01:30<br/>verify, Sunday 03:30"] --> repo
    repo[("pgBackRest repo1, Azure Blob<br/>hookrelay-backups, aes-256-cbc")]
    dump["pg-dump.sh nightly 02:15: pg_dump -Fc,<br/>age-encrypted, upload under logical/"] --> blobdump[("hookrelay-backups/logical")]
    mqdefs["rabbitmq-export-definitions.sh nightly 02:45"] --> localdir[("/var/backups/hookrelay")]
    repo --> drill
    blobdump --> drill
    drill["restore-drill.sh --dump FILE, --pitr TIME or --latest:<br/>fresh container and volume, archiving off,<br/>manifest.sql and verify-restore.sql, compare-manifest.py,<br/>optional backend readiness 200, drill-report.json"]
    ci["nightly.yml job restore-drill: drill-ci.sh<br/>with a posix repository"] --> drill
```

Sources: [`docs/operations/backup-restore.md`](../operations/backup-restore.md),
[`scripts/backup`](../../scripts/backup), [`deploy/postgres/Dockerfile`](../../deploy/postgres/Dockerfile).
The host timers are systemd units the operator installs. Runbook:
[restore from backup](../runbooks/restore-from-backup.md).

## 6.6 Health, metrics and alert routing

Actuator runs only on the management listener (port 9090, bound to `0.0.0.0` inside the container,
never published). Readiness depends on the readiness state and PostgreSQL, never on RabbitMQ, so a
broker outage does not take the API out of rotation while the outbox keeps accepting events; broker
health is the `hookrelay.broker.connected` gauge. Metric tags are bounded; logs are ECS JSON on
stdout with `requestId`, `projectId` and the delivery identifiers in the MDC. Prometheus,
Alertmanager and Grafana exist only in the `observability` profile of the root `docker-compose.yml`.

```mermaid
flowchart LR
    subgraph backend["backend management port 9090"]
        live["/actuator/health/liveness<br/>livenessState, ping"]
        ready["/actuator/health/readiness<br/>readinessState, db"]
        prom["/actuator/prometheus<br/>hookrelay.* meters, JVM, Tomcat, HTTP client pool"]
        info["/actuator/info, build version"]
    end
    dockerhc["Docker HEALTHCHECK"] -->|"127.0.0.1:9090"| live
    caddyhc["Caddy health_uri, every 5 s"] --> ready
    subgraph obs["monitoring: every host (ADR-040) and the local observability profile"]
        prometheus["Prometheus, scrape every 15 s<br/>rules deploy/alerts/hookrelay.rules.yml"]
        alertmanager["Alertmanager"]
        grafana["Grafana dashboards: pipeline,<br/>delivery engine, runtime"]
    end
    prometheus --> prom
    grafana --> prometheus
    prometheus --> alertmanager
    alertmanager -->|"severity critical, repeat 4 h"| page["receiver page: e-mail on the hosts<br/>(nothing on staging), webhook URL file locally"]
    alertmanager -->|"severity warning or info, repeat 24 h"| ticket["receiver ticket: e-mail on the hosts<br/>(nothing on staging), webhook URL file locally"]
```

The three console alerts of step A.9 (`HookRelayConsoleJwksFetchFailing`,
`HookRelayConsoleOffboardingStuck`, `HookRelayConsoleAuthFailureSpike`, all `warning`, so routed to
`ticket`) read meters that exist only on an instance with the console enabled; Keycloak's own
metrics are not scraped.

Inhibition: `HookRelayTargetDown` silences every other HookRelay alert,
`HookRelayBrokerDisconnected` silences the outbox backlog, publish-failure and fan-out-paused
alerts, `HookRelayDbPoolTimeouts` silences the dispatch-lag, loop-stalled, lease-storm and
sampler alerts. Sources: [`application.yml`](../../backend/src/main/resources/application.yml)
(`management.*`, `logging.structured.*`),
[`HookRelayMeters`](../../backend/src/main/java/com/hookrelay/common/metrics/HookRelayMeters.java),
[`hookrelay.rules.yml`](../../deploy/alerts/hookrelay.rules.yml),
[`alertmanager.yml`](../../deploy/observability/alertmanager.yml),
[`prometheus.yml`](../../deploy/observability/prometheus/prometheus.yml),
[`docs/observability.md`](../observability.md). Decision:
[ADR-022](../architecture.md#adr-022-observability-stack--metrics-catalogue-bounded-tags-and-a-private-management-port).

## 6.7 Retention job

`RetentionJob` is a bean only when `RETENTION_ENABLED=true` (default `false`; keep it off until the
first backup and restore drill have succeeded, because deletion is irreversible). Every `interval`
(10 min, first run after 2 min) it applies eight rules in order. The row batch size is
`batch-size` (500), with at most `max-batches-per-run` (100) batches per rule and run. R2 takes at
most 50 events per batch (`RetentionStore.MAX_EVENTS_PER_BATCH`) and uses `batch-size` as an
approximate delivery budget. If any events are eligible, R2 selects at least one, so one
transaction can handle more deliveries than the budget when the first event alone exceeds it.
Each batch is its own transaction with `lock_timeout` 2 s and `statement_timeout` 10 s and
`FOR UPDATE SKIP LOCKED`, so several instances may run it at once. A row past its age that is
still needed is kept. After the rules, the job classifies the oldest `batch-size` events past
their age by blocking reason. For the outbox sample, it first selects the oldest `batch-size`
published rows past the outbox age threshold, then counts those without a fan-out. A zero count
only describes that window; newer rows outside it may still lack a fan-out. The samples are
added to `hookrelay.retention.blocked` each run, so the counter can count the same row more than once.

```mermaid
flowchart TD
    run["RetentionJob.scheduledRun, loop retention"] --> r1["R1 published_outbox: PUBLISHED outbox rows<br/>older than 24 h whose event has a fan-out"]
    r1 --> r2["R2 events: events older than 30 d with their deliveries,<br/>cycles, attempts, fan-out body, outbox row and replay audit"]
    r2 --> blocked{"kept when blocked"}
    blocked -->|"active_deliveries, unpublished_outbox,<br/>missing_fanout, young_replay_audit"| counted["sampled after the rules into<br/>hookrelay.retention.blocked{reason}"]
    r2 --> r3["R3 deleted_subscriptions: soft-deleted over 30 d"]
    r3 --> r4["R4 deleted_endpoints: soft-deleted over 30 d,<br/>referenced by no delivery or audit row"]
    r4 --> r5["R5 endpoint_audit: older than 90 d"]
    r5 --> r6["R6 replay_audit: older than 90 d"]
    r6 --> r7["R7 fanout_rejections: older than 30 d"]
    r7 --> r8["R8 organization_audit: older than 400 d, each batch<br/>with SET LOCAL hookrelay.audit_purge = 'on' (step A.3)"]
    r8 --> r9["R9 closed_invitations: invitations accepted, revoked or expired<br/>more than 30 d ago, through idx_invitations_closed (step A.4)"]
    r9 --> r10["R10 expired_console_limits: console_request_limits and console_action_limits<br/>rows whose window ended more than 1 d ago (step A.8)"]
    r10 --> r11["R11 email_messages: terminal rows (sent, failed, cancelled) more than<br/>email-message-age (30 d) after their terminal transition, through idx_email_messages_terminal (EMAIL_PLAN 14.1)"]
    r11 --> summary["hookrelay.retention.deleted{table}, hookrelay.retention.run,<br/>one INFO summary line"]
```

Deleting an event frees its `Idempotency-Key`, so the key is honoured for at least 30 days after
first acceptance, and longer while retention is disabled or keeps the event. Sources: [`RetentionJob`](../../backend/src/main/java/com/hookrelay/retention/RetentionJob.java),
[`RetentionStore`](../../backend/src/main/java/com/hookrelay/retention/RetentionStore.java),
[`RetentionProperties`](../../backend/src/main/java/com/hookrelay/retention/RetentionProperties.java),
[`BlockedReason`](../../backend/src/main/java/com/hookrelay/retention/BlockedReason.java),
migration [`V19`](../../backend/src/main/resources/db/migration/V19__retention_indexes.sql).
Decision: [ADR-021](../architecture.md#adr-021-outbox-batching-and-envelope-versioning) (retention
addendum).
