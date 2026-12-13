# HookRelay v0.3.0 staging deployment report

**2026-12-13 (UTC) · R9.2 staging preparation · PASS on the current VM boot**

The initial staging deployment completed sections 3–21 of the [staging deployment runbook](staging-deployment.md). The staging app and receiver were left running; the application host was left unlocked. Beta and production were not changed. The actual game-day exercises and section 22 cleanup were not run.

## Verified

| Area | Result |
| --- | --- |
| Release and hosts | Both staging VMs were checked against the pinned v0.3.0 release at `262fa2f6`. Release image digests, signatures, and applicable SBOM attestations passed. The v0.2.1 rollback image signature and SBOM attestation also passed. |
| HTTPS and monitoring | Trusted certificates and expected HTTP responses for the API, auth service, dashboard, and receiver. Backend readiness and liveness returned HTTP 200. Prometheus, Alertmanager and Grafana passed their deployment smoke checks. |
| Identity and tenants | Both staging test users signed in successfully. The temporary Keycloak administrator was removed. Four synthetic tenants, projects and API keys were created through the dashboard; five endpoint subscriptions returned HTTP 201. |
| Backup and restore | The first encrypted pgBackRest full backup passed. WAL archiving recovered from startup retries and no segments remained queued. The HookRelay and Keycloak logical dumps passed checksum and off-host streaming restore-list checks. The isolated restore passed in **30 seconds**, with application readiness HTTP 200 and the expected Keycloak realm. The temporary read-only credential was revoked. |
| Webhook delivery | One normal synthetic event produced exactly one successful delivery attempt (HTTP 200) and one receiver ledger entry. The webhook signature passed an independent check. |
| Final host audit | Nine application containers passed hardening and health checks. All 20 internal-port probes from outside were closed or filtered. The application host had 5,803 MiB available memory, with root and data disks at 28% and 1% used. |

## Issues found and fixed during deployment

- Updated the staging-only operator IP rules after the laptop changed networks. SSH continued to use the existing owner-unlocked key.
- Added a bounded wait for trusted HTTPS before sending receiver smoke requests.
- Updated the OIDC check to require S256 support in public discovery and verify S256 enforcement on the live dashboard client separately. The realm advertises both `plain` and `S256`; the dashboard client still requires `S256`.
- Matched Keycloak test users using their email aliases, consistent with the realm's email-as-username setting.
- Cached the pinned firewall probe image before running the verifier so first-pull output could not corrupt probe results.
- Fixed shell input handling for backup setup, the isolated restore, and the final host audit. Removed a prematurely recorded backup checkpoint after confirming the timers and backup evidence were absent, then replayed that stage.
- Kept historical WAL failure counters intact and verified current archive health. Corrected checksum parsing and verified both encrypted dump streams using the matching PostgreSQL restore tool.

The runner passed **29 offline tests** and ShellCheck after the final code change.

## Known limits and handoff

- **No unresolved failures in the readiness checks run.** SMTP is intentionally off on staging, so self-registration does not send verification mail. Use the pre-verified synthetic accounts. Source-IP admission at the public web edge was not configured for this staging run; the egress checks passed as configured.
- The existing **19:00 UTC** auto-shutdown was left in place. A reboot or deallocation clears the receiver's in-memory test keys and signing secrets. Before game day after a reboot, follow the runbook's unlock, receiver restart, re-key, and acceptance replay steps.
- Keycloak setup and webhook acceptance were performed by the assistant on the maintainer's behalf. These results are delegated preparation evidence, not an independently executed maintainer game day. No failure-injection exercise or live database restore was run.
