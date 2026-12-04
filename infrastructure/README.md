# Infrastructure

Local PostgreSQL and RabbitMQ are provisioned by the root `docker-compose.yml`. Its defaults are
local-only and are not production credentials.

The private-beta deployment unit is [`deploy/`](../deploy/README.md) (remediation step R8.3,
ADR-024): a hardened single-host Docker Compose topology with Caddy TLS, internal networks, a host
nftables egress and input policy, file-based secrets and its verifiers. The provider-specific host
setup is [`deploy/azure/`](../deploy/azure/README.md) (remediation step R8.3a: one Azure VM per
environment, set up by documented `az` commands and one cloud-init file, without an
infrastructure-as-code tool); secret sourcing and rotation R8.4 ([`docs/secrets.md`](../docs/secrets.md)); backups and restore R8.5.
