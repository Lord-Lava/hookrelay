# Azure host for the staging and beta deployments

Remediation step R8.3a (maintainer decisions of 2026-12-03, ADR-024 amendment in
[docs/architecture.md](../../docs/architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)).
This is the provider-specific half of the beta deployment: a manual, copy-paste setup of one
Ubuntu 24.04 LTS virtual machine in an Azure for Students subscription, plus one cloud-init file.
The provider-neutral half, the hardened Compose topology that runs on the VM, is
[deploy/README.md](../README.md).

**No infrastructure-as-code tool** (no Terraform, OpenTofu, Bicep or ARM templates; maintainer
decision 2026-12-03). Each step below gives the Azure portal path, the equivalent Azure CLI command
and a check. Nothing in this directory creates resources by itself, and nothing here holds a secret,
an address or an account identifier.

**Status (2026-12-12):** written and checked statically (see [What is verified](#what-is-verified)).
The beta environment was created from it on 2026-12-05 and the staging environment (both VMs, DNS,
backup storage) on 2026-12-11 ([deployment log](../../docs/operations/deployment-log.md)); the staging
deployment procedure and its readiness record are
[docs/operations/staging-deployment.md](../../docs/operations/staging-deployment.md).

## Contents

| Path | Purpose |
|---|---|
| `README.md` | this checklist |
| `cloud-init.yaml` | custom data of the VM: package updates, unattended security upgrades, key-only SSH, the data disk, Docker Engine and the Compose plugin at pinned versions |
| [`scripts/check-azure-host.py`](../../scripts/check-azure-host.py) | the static checker of both files, run in CI |
| [`scripts/check-azure-host-access.sh`](../../scripts/check-azure-host-access.sh) | runs the host script's sshd and access check against the real OpenSSH of Ubuntu 24.04, in the CI container |

## What gets created

One set per environment, in its own resource group:

| Resource | Name used below | Notes |
|---|---|---|
| Resource group | `<resource-group>` | deleting it removes everything below |
| Network security group | `<vm-name>-nsg` | inbound 22/tcp from `<admin-ip>/32`, 80/tcp, 443/tcp and 443/udp from the Internet, everything else denied |
| Virtual network and subnet | `<vm-name>-vnet`, `<vm-name>-subnet` | `10.42.0.0/24` and `10.42.0.0/27`; must not overlap Docker's `172.27.0.0/24` to `172.31.0.0/24` or the other fixed subnets of deploy/README.md (Topology, Host firewall) |
| Public IPv4 address | `<vm-name>-ip` | Standard SKU, static, DNS name `<dns-label>.<region>.cloudapp.azure.com` |
| Managed data disk | `<vm-name>-data` | 64 GiB Standard SSD at LUN 0: Docker's data root, so every named volume (PostgreSQL, RabbitMQ, Caddy) |
| Virtual machine | `<vm-name>` | Ubuntu 24.04 LTS, Trusted Launch, SSH keys only, user `deploy`, custom data `cloud-init.yaml` |
| Auto-shutdown schedule | (on the VM) | daily at 19:00 UTC, with mail to `<alert-email>`; on the beta VM too (step 7, APPROVED 2026-12-08: every start then needs an unlock, which runs the day's overdue backups) |
| Storage account and container | `<storage-account>`, `hookrelay-backups` | beta only: off-host backups of step R8.5 |

Per subscription: one monthly budget with alerts.

**Environments.** Run the checklist once per environment, each in its own resource group: `staging`
for the R9.2 game day and `beta` for the private beta (ruling X-20: the game day runs on a separate
staging VM), and the reduced variant for the
[staging webhook receiver](#variant-the-staging-webhook-receiver-host) on a third, small VM.
Deallocate what is not in use.

## Placeholders

Replace every placeholder in the commands before you run them. None of them belongs in the repository.

| Placeholder | Meaning |
|---|---|
| `<resource-group>` | resource group of one environment, for example `hookrelay-staging` |
| `<region>` | Azure region allowed by your subscription's policy (step 1), for example `westeurope` |
| `<vm-name>` | name of the VM; also the prefix of its network, address and disk names |
| `<dns-label>` | DNS label of the public address, unique in the region; the host name is `<dns-label>.<region>.cloudapp.azure.com` |
| `<domain>` | the registered domain whose `api.`, `auth.` and `app.` names point at the public address (decision D-A14: `hook-relay.dev` for the beta) |
| `<admin-ip>` | the public IPv4 address of your workstation as the Internet sees it (written `<admin-ip>/32` in rules) |
| `<ssh-public-key-file>` | path of your SSH public key, for example `~/.ssh/id_ed25519.pub` (never the private key) |
| `<image-version>` | exact version of the Ubuntu 24.04 image, found in step 6 |
| `<alert-email>` | operator mailbox for budget alerts, shutdown notices and the ACME account |
| `<storage-account>` | globally unique storage account name: 3 to 24 lower-case letters and digits |
| `<sas-policy>` | name of the container's stored access policy, for example `pgbackrest-202612` |
| `<sas-expiry>` | UTC expiry of that policy, at most 90 days ahead, as `2027-03-01T00:00:00Z` |
| `<drill-policy>` | name of the short-lived read-and-list stored access policy of a restore drill, for example `drill-20261204` |
| `<drill-expiry>` | UTC expiry of that policy, at most 24 hours ahead, as `2026-12-05T00:00:00Z` |

## Before you start

- **Azure CLI.** Run the commands in a Bash shell with the Azure CLI on your workstation, from the
  repository root (step 6 reads `deploy/azure/cloud-init.yaml`). Record `az version` in the
  deployment log. Every command and option was checked on 2026-12-04 against the Azure CLI
  reference ([References](#references)). Do not use Azure Cloud Shell: the storage firewall of
  step 10 admits `<admin-ip>`, and Cloud Shell connects from other addresses.
- **Azure for Students: check your subscription.** Its terms change. At the time of writing the
  offer gives a credit of about USD 100 for 12 months, a spending limit, a policy that allows only
  some regions, and small vCPU quotas per region and VM family. Never assume these values; step 1
  reads them from your subscription.
- **Size.** `Standard_B2s_v2` (2 vCPU, 8 GiB) for staging and the beta, `Standard_B4s_v2` (4 vCPU,
  16 GiB) only for measurement windows (see [Operating](#operating)). The plan named
  `Standard_B2ms` and `Standard_B4ms`, the same vCPU and memory; Microsoft now lists that B-series
  v1 family as End of Life with an announced retirement and asks for current sizes in new
  deployments, so use the v1 sizes only when your subscription has no quota for the v2 family. The
  cloud-init file works with both. B-series sizes are burstable: a long load test exhausts their CPU
  credits, which is one more reason to measure on the larger size.
- **Costs.** A running VM is billed by the hour. A deallocated VM is not, but its disks and its
  static public IP address still are, so a deallocated environment keeps a small ongoing cost
  until its resource group is deleted.

## Checklist

### 1. Subscription, region and quota

Portal: **Subscriptions** (select the Azure for Students subscription); **Policy > Assignments**
(the allowed-regions assignment and its parameters); **Subscriptions > Usage + quotas** (filter by
region).

```bash
az login
az account list --output table
# The offer's default subscription name; use the name that az account list shows for yours.
az account set --subscription "Azure for Students"
az policy assignment list --query "[].{name:displayName, parameters:parameters}" --output jsonc
az vm list-skus --location <region> --size Standard_B2s_v2 --output table
az vm list-usage --location <region> --output table
```

Check: `az account show --query "{name:name, state:state}" --output table` names the intended
subscription in state `Enabled`; `<region>` is in the allowed list; `list-skus` shows the size with
no restriction (otherwise try `Standard_B2ms`); `list-usage` leaves at least 2 free vCPUs both in
"Total Regional vCPUs" and in the size's family.

### 2. Resource group

Portal: **Resource groups > Create**.

```bash
az group create --name <resource-group> --location <region>
```

Check: `az group show --name <resource-group> --query properties.provisioningState --output tsv`
prints `Succeeded`.

### 3. Network security group

Portal: **Network security groups > Create**, then **Inbound security rules > Add**, once per rule
in the table. Leave the outbound rules at their defaults.

| Priority | Name | Source | Protocol | Port | Action |
|---|---|---|---|---|---|
| 100 | `allow-ssh-admin` | `<admin-ip>/32` | TCP | 22 | Allow |
| 110 | `allow-http` | service tag `Internet` | TCP | 80 | Allow |
| 120 | `allow-https` | service tag `Internet` | TCP | 443 | Allow |
| 130 | `allow-https-quic` | service tag `Internet` | UDP | 443 | Allow |
| 4096 | `deny-all-inbound` | any | any | any | Deny |

```bash
az network nsg create --resource-group <resource-group> --name <vm-name>-nsg --location <region>
az network nsg rule create --resource-group <resource-group> --nsg-name <vm-name>-nsg \
  --name allow-ssh-admin --priority 100 --direction Inbound --access Allow --protocol Tcp \
  --source-address-prefixes <admin-ip>/32 --source-port-ranges '*' \
  --destination-address-prefixes '*' --destination-port-ranges 22
az network nsg rule create --resource-group <resource-group> --nsg-name <vm-name>-nsg \
  --name allow-http --priority 110 --direction Inbound --access Allow --protocol Tcp \
  --source-address-prefixes Internet --source-port-ranges '*' \
  --destination-address-prefixes '*' --destination-port-ranges 80
az network nsg rule create --resource-group <resource-group> --nsg-name <vm-name>-nsg \
  --name allow-https --priority 120 --direction Inbound --access Allow --protocol Tcp \
  --source-address-prefixes Internet --source-port-ranges '*' \
  --destination-address-prefixes '*' --destination-port-ranges 443
az network nsg rule create --resource-group <resource-group> --nsg-name <vm-name>-nsg \
  --name allow-https-quic --priority 130 --direction Inbound --access Allow --protocol Udp \
  --source-address-prefixes Internet --source-port-ranges '*' \
  --destination-address-prefixes '*' --destination-port-ranges 443
az network nsg rule create --resource-group <resource-group> --nsg-name <vm-name>-nsg \
  --name deny-all-inbound --priority 4096 --direction Inbound --access Deny --protocol '*' \
  --source-address-prefixes '*' --source-port-ranges '*' \
  --destination-address-prefixes '*' --destination-port-ranges '*'
```

Check: `az network nsg rule list --resource-group <resource-group> --nsg-name <vm-name>-nsg --include-default --output table`
lists the five rules above before Azure's defaults. Every option is explicit on purpose: the
command's defaults are destination port 80 and any source.

Why these ports, and only these:

- 80/tcp is needed for Let's Encrypt's HTTP-01 challenge and Caddy's redirect to HTTPS; 443/tcp
  is the API; 443/udp is HTTP/3, which Caddy publishes too (deploy/README.md, "Host
  prerequisites"). The certificate authority's validation servers have no published addresses, so
  80 and 443 stay open to the Internet; the edge admission of
  [deploy/README.md](../README.md#edge-rate-limiting-decision-d-07-ruling-x-19) narrows them later.
- 22/tcp only from `<admin-ip>/32`. The host firewall admits SSH only from the same address
  (hand-off step 2): keep both in step ([Operating](#operating)).
- The management port 9090, the API's 8080, PostgreSQL 5432 and RabbitMQ 5672 and 15672 are never
  opened here and never published by `deploy/compose.prod.yml` (ADR-022, ADR-024). Rule
  `deny-all-inbound` also overrides Azure's default `AllowVnetInBound` and
  `AllowAzureLoadBalancerInBound`.
- **Outbound stays at Azure's defaults on purpose.** Egress is enforced on the host, per container
  network, by `deploy/egress/hookrelay-egress.nft`: from the backend only TCP 443 to public
  addresses, never the metadata service 169.254.169.254 or the platform address 168.63.129.16.
  An NSG sees only the VM's address, so it cannot tell the backend's webhooks from the host's own
  package, image and certificate traffic, and Azure does not apply NSG rules to those two platform
  addresses at all. A second, coarser outbound list would only drift from the host policy.

### 4. Virtual network and subnet

Portal: **Virtual networks > Create** (address space `10.42.0.0/24`), then **Subnets > Add**
(`10.42.0.0/27`, network security group `<vm-name>-nsg`, service endpoint `Microsoft.Storage`,
private subnet: default outbound access disabled).

```bash
az network vnet create --resource-group <resource-group> --name <vm-name>-vnet --location <region> \
  --address-prefixes 10.42.0.0/24
az network vnet subnet create --resource-group <resource-group> --vnet-name <vm-name>-vnet \
  --name <vm-name>-subnet --address-prefixes 10.42.0.0/27 --network-security-group <vm-name>-nsg \
  --service-endpoints Microsoft.Storage --default-outbound false
```

Check: `az network vnet subnet show --resource-group <resource-group> --vnet-name <vm-name>-vnet --name <vm-name>-subnet --query "{nsg:networkSecurityGroup.id, endpoints:serviceEndpoints[].service, defaultOutbound:defaultOutboundAccess}" --output jsonc`
shows the NSG, `Microsoft.Storage` and `false`. The VM still reaches the Internet: outbound
connections leave through its own public address (step 5). The storage endpoint lets the storage
firewall of step 10 admit this subnet.

### 5. Static public address with a DNS name

Portal: **Public IP addresses > Create**: IPv4, SKU Standard, assignment Static, DNS name label
`<dns-label>`.

```bash
az network public-ip create --resource-group <resource-group> --name <vm-name>-ip --location <region> \
  --sku Standard --allocation-method Static --version IPv4 --dns-name <dns-label>
```

Check: `az network public-ip show --resource-group <resource-group> --name <vm-name>-ip --query "{address:ipAddress, fqdn:dnsSettings.fqdn}" --output table`
prints the address and `<dns-label>.<region>.cloudapp.azure.com`. That name is the VM's SSH name
(the hand-off below). The public names are `api.`, `auth.` and `app.` of a registered domain
(decision D-A14 of [docs/AUTH_PLAN.md](../../docs/AUTH_PLAN.md); the beta uses `hook-relay.dev`),
each with an A record to this address and no AAAA record (Caddy publishes on IPv4 only). They are
Caddy's site addresses (`HOOKRELAY_PUBLIC_HOST`, `HOOKRELAY_AUTH_HOST`, `HOOKRELAY_DASHBOARD_HOST`,
hand-off step 4), and Caddy obtains a Let's Encrypt certificate for each through the HTTP-01
challenge on port 80. Keep the `caddy_data` volume, which lives on the data disk. Two limits to know:

- Using the Azure label itself as a site address is only the fallback of question Q-A02 (not
  recommended): `cloudapp.azure.com` is not on the Public Suffix List (checked 2026-12-04), so Let's
  Encrypt counts every certificate under it against one registered domain shared with all Azure
  customers, and a new certificate can be refused for a while (renewals are exempt).
- A deallocated VM keeps this address and name. Deleting the address frees the label for anyone,
  and the domain's A records would then point at an address another customer may receive: delete
  those records first.

### 6. Data disk and virtual machine

Portal: **Disks > Create** (Standard SSD, 64 GiB, no source); then **Virtual machines > Create**:
image "Ubuntu Server 24.04 LTS - x64 Gen2" by Canonical, size from [Before you start](#before-you-start),
security type Trusted launch with secure boot and vTPM, authentication type SSH public key, user
name `deploy`, key source "Use existing public key"; **Disks**: OS disk Standard SSD 30 GiB,
"Attach an existing disk" `<vm-name>-data` (LUN 0); **Networking**: `<vm-name>-vnet`,
`<vm-name>-subnet`, public IP `<vm-name>-ip`, NIC network security group "Advanced" with
`<vm-name>-nsg`; **Advanced**: custom data, paste `deploy/azure/cloud-init.yaml`.

First find the exact image version: the newest `version` of the `server` SKU, which becomes
`<image-version>`. The URN in the repository never says `latest`; record the version you used in
the deployment log.

```bash
az vm image list --publisher Canonical --offer ubuntu-24_04-lts --sku server --architecture x64 --all \
  --query "[?sku=='server'].version" --output tsv | sort | tail -n 1
az disk create --resource-group <resource-group> --name <vm-name>-data --location <region> \
  --size-gb 64 --sku StandardSSD_LRS
az vm create --resource-group <resource-group> --name <vm-name> --location <region> \
  --image Canonical:ubuntu-24_04-lts:server:<image-version> --size Standard_B2s_v2 \
  --security-type TrustedLaunch --enable-secure-boot true --enable-vtpm true \
  --admin-username deploy --authentication-type ssh --ssh-key-values <ssh-public-key-file> \
  --custom-data deploy/azure/cloud-init.yaml \
  --vnet-name <vm-name>-vnet --subnet <vm-name>-subnet --nsg <vm-name>-nsg \
  --public-ip-address <vm-name>-ip \
  --os-disk-size-gb 30 --storage-sku os=StandardSSD_LRS --attach-data-disks <vm-name>-data \
  --os-disk-delete-option Delete --nic-delete-option Delete
```

Check:

```bash
az vm show --resource-group <resource-group> --name <vm-name> --query "{image:storageProfile.imageReference.exactVersion, passwordLoginDisabled:osProfile.linuxConfiguration.disablePasswordAuthentication, securityType:securityProfile.securityType, dataDisks:storageProfile.dataDisks[].{lun:lun, name:name}}" --output jsonc
```

expects `<image-version>`, `true`, `TrustedLaunch` and one data disk at LUN 0 named
`<vm-name>-data`. `--nsg` and `--public-ip-address` name the existing resources, so `az vm create`
creates no network security group of its own (its default would open SSH to everyone). The two
delete options remove the OS disk and network interface with the VM; the data disk and the address
are only detached, so a VM can be rebuilt on the same data ([Operating](#operating)).

### 7. Auto-shutdown and budget

Portal: **Virtual machine > Operations > Auto-shutdown** (time in UTC, notification to
`<alert-email>`; for the beta VM see the auto-shutdown policy below);
**Cost Management > Budgets > Add** (scope: the subscription, monthly, amount
50, alert conditions "Actual" at 20, 50 and 100 percent, recipient `<alert-email>`).

```bash
az vm auto-shutdown --resource-group <resource-group> --name <vm-name> --time 1900 --email <alert-email>

subscription_id=$(az account show --query id --output tsv)
budget_file=$(mktemp)
cat >"$budget_file" <<EOF
{
  "properties": {
    "category": "Cost",
    "amount": 50,
    "timeGrain": "Monthly",
    "timePeriod": { "startDate": "$(date -u +%Y-%m-01)T00:00:00Z" },
    "notifications": {
      "actual-20-percent": { "enabled": true, "operator": "GreaterThan", "threshold": 20, "thresholdType": "Actual", "contactEmails": ["<alert-email>"] },
      "actual-50-percent": { "enabled": true, "operator": "GreaterThan", "threshold": 50, "thresholdType": "Actual", "contactEmails": ["<alert-email>"] },
      "actual-100-percent": { "enabled": true, "operator": "GreaterThan", "threshold": 100, "thresholdType": "Actual", "contactEmails": ["<alert-email>"] }
    }
  }
}
EOF
az rest --method put \
  --url "https://management.azure.com/subscriptions/${subscription_id}/providers/Microsoft.Consumption/budgets/hookrelay-monthly?api-version=2026-06-01" \
  --body "@$budget_file"
rm -f "$budget_file"
```

Check: `az consumption budget list --output table` lists `hookrelay-monthly`; on VMs using daily shutdown, after the first
shutdown time `az vm get-instance-view --resource-group <resource-group> --name <vm-name> --query "instanceView.statuses[?starts_with(code, 'PowerState/')].displayStatus" --output tsv`
prints `VM deallocated` (if it prints `VM stopped`, the VM is still billed: run `az vm deallocate`).

- **Auto-shutdown of the beta VM** (remediation step R8.4b; **APPROVED 2026-12-08**): keep the
  daily 19:00 UTC auto-shutdown on the beta VM as well, for the
  credit of the subscription. The secrets live in memory only (ADR-025), so every start (`az vm
  start`) needs an unlock ([host-unlock.md](../../docs/runbooks/host-unlock.md)); the unlock runs
  every backup job that is overdue, so each day's first unlock produces that day's backups instead of
  the 01:30–03:30 UTC schedule of
  [docs/operations/backup-restore.md](../../docs/operations/backup-restore.md#schedules-private-beta-host),
  which states the resulting RPO and cadence. Every evening is an outage until the next unlock. The
  alternative, not chosen, is `az vm auto-shutdown --resource-group <resource-group> --name <vm-name> --off` on
  the beta VM: the timers then run at their times, and only unplanned reboots need an unlock. Use
  `--time 1900` for `staging`, the staging receiver VM and idle setups in any case. Never deallocate
  with `--hibernate true`: hibernation writes the memory, and with it the rendered secrets, to the OS
  disk.
- The budget is created once per subscription (the auto-shutdown once per VM). The thresholds are
  percentages of the amount, so 20, 50 and 100 percent of 50 are 10, 25 and 50 in the billing
  currency. The subscription identifier stays in a shell variable and is never printed or saved.
- Budgets only send mail; they never stop a resource. What happens when the credit is used up
  depends on the offer's spending limit: check your subscription. Deallocate idle staging VMs between uses.
- The budget REST API is used because the `az consumption` commands that take notifications are
  in preview; `az rest` sends the documented request body unchanged.

### 8. Wait for cloud-init and check the host

cloud-init runs `hookrelay-prepare-host` once at first boot: it formats the data disk only when the
disk carries no signature at all (a disk with any filesystem, partition table or other label is
never reformatted; an existing ext4 filesystem is kept), mounts it by UUID with `nofail` at
`/srv/hookrelay-data`, puts Docker's data root on it (`/etc/docker/daemon.json`; a systemd drop-in
makes Docker refuse to start while the disk is not mounted), installs Docker Engine and the Compose
plugin at the pinned versions of `docs/stack-versions.md` from Docker's repository after checking
the signing key's fingerprint, holds them, adds `deploy` to the `docker` group, checks sshd, and
masks Ubuntu's `nftables.service` (its `flush ruleset` would remove the HookRelay table). When
`apt-daily` or unattended upgrades hold apt's locks at that moment, each apt command is retried
for about ten minutes before the script fails.

From your workstation:

```bash
ssh deploy@<dns-label>.<region>.cloudapp.azure.com 'cloud-init status --wait --long'
ssh -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive deploy@<dns-label>.<region>.cloudapp.azure.com true
```

The first prints `status: done` without errors (on an error, read
`/var/log/cloud-init-output.log`); the second fails with `Permission denied (publickey)`. Then on the
host (log in again, so that the `docker` group applies):

```bash
dpkg-query --show docker-ce docker-ce-cli containerd.io docker-compose-plugin
apt-mark showhold
docker info --format '{{.DockerRootDir}}'
findmnt --target /srv/hookrelay-data --output SOURCE,FSTYPE,OPTIONS
grep hookrelay-data /etc/fstab
sudo sshd -T | grep -E '^(passwordauthentication|kbdinteractiveauthentication|permitrootlogin) '
apt-config dump APT::Periodic::Unattended-Upgrade
systemctl is-enabled nftables.service
id deploy
test -f /var/run/reboot-required && sudo reboot
```

Expected: the four pinned versions, all four held; `/srv/hookrelay-data/docker`; an ext4
filesystem on the data disk with a `UUID=... nofail` line in `/etc/fstab`; `no` for all three sshd
settings; `"1"`; `masked`; `docker` among the groups of `deploy`. Reboot when the package upgrade
asks for it (unattended upgrades never reboot by themselves; a VM deallocated every evening also
starts on its newest kernel). Membership of the `docker` group is equivalent to root, and Azure
gives the admin user passwordless `sudo`: `deploy` is the operator account, never an application
account. The unlock after every boot depends on that: `ssh ... 'sudo .../unlock.sh' < identity` has
no terminal for a password prompt, and `unlock.sh` refuses a terminal on standard input. A sudoers
hardening must keep a `NOPASSWD` rule for `/opt/hookrelay/deploy/bin/unlock.sh` at least
([host-unlock.md](../../docs/runbooks/host-unlock.md#actions), Action 1).

A port check from your workstation confirms the NSG (every line must say `closed`):

```bash
for port in 8080 9090 5432 5672 15672; do
  nc -z -w 5 <dns-label>.<region>.cloudapp.azure.com "$port" && echo "OPEN $port" || echo "closed $port"
done
```

### 9. Hand-off to the deployment unit

Continue with [deploy/README.md, "Provisioning order"](../README.md#provisioning-order), as root
(`sudo -i`) on the VM, with these Azure values:

1. **Release checkout.** `git clone https://github.com/Lord-Lava/hookrelay.git /opt/hookrelay`, then
   check out the release tag as step 1 says.
2. **Host firewall.** Step 2 unchanged: it installs and enables `hookrelay-egress.service` and the
   Docker drop-in from the checkout, so the policy has one source and this directory holds no copy.
   In `/etc/hookrelay/egress.conf` set `HOOKRELAY_SSH_ALLOW_V4=<admin-ip>/32`, the same address as
   NSG rule `allow-ssh-admin`. Leave `HOOKRELAY_DNS_RESOLVERS_V4` empty: the host resolves through
   Azure's resolver and `daemon.json` sets no `dns`.
3. **Secrets.** Step 3 as written there (ADR-025, remediation step R8.4b): the host's age identity
   is created on your workstation as a classic X25519 key (`age-keygen -pq=false -o hr-beta-host.agekey`;
   age-keygen 1.4.0 and later default to post-quantum keys, which the host's age 1.1.1, `unlock.sh`
   and `deploy.sh` do not accept, and before 1.3.0 there is no `-pq` flag, so leave it out there:
   [docs/secrets.md, Key type](../../docs/secrets.md#the-secret-store-sops-with-age-private-beta))
   and never copied to the VM;
   install SOPS and `age` on the VM and copy the encrypted store to
   `/etc/hookrelay/hookrelay.prod.enc.yaml`. Nothing is rendered yet: the first unlock (hand-off
   step 5) renders the files of `deploy/compose.prod.yml` into the tmpfs `HOOKRELAY_SECRETS_DIR`
   (`/run/hookrelay/secrets`), including the backup credential of step 10. A VM set up with the
   earlier R8.4 procedure (secrets and identity under `/etc/hookrelay` on the OS disk) is migrated
   with [docs/secrets.md, Migrating a host](../../docs/secrets.md#migrating-a-host-deployed-with-the-r84-procedure)
   before it takes customer data; until then its snapshots and images are secret material, and the
   migration deletes them (step 3 there, APPROVED 2026-12-08).
4. **Environment.** In `deploy/.env.prod`: `HOOKRELAY_PUBLIC_HOST=api.<domain>`,
   `HOOKRELAY_AUTH_HOST=auth.<domain>` and `HOOKRELAY_DASHBOARD_HOST=app.<domain>` (the beta:
   `api.hook-relay.dev`, `auth.hook-relay.dev`, `app.hook-relay.dev`, D-A14), each with its A record
   to the address of step 5 before the first unlock, so that Caddy can obtain the certificates; the
   Azure DNS label stays the SSH name only. Then `ACME_EMAIL=<alert-email>`, `HOOKRELAY_ENVIRONMENT`
   `staging` or `beta`, the rest as step 4 says.
5. **Unlock and deploy** from your workstation, the first time with `--defer-overdue` (no backup
   stanza and no job unit exist yet; step 7 runs the jobs),
   `ssh deploy@<dns-label>.<region>.cloudapp.azure.com 'sudo /opt/hookrelay/deploy/bin/unlock.sh --defer-overdue' < hr-beta-host.agekey`
   (it renders the secrets and runs `deploy/bin/deploy.sh`; it refuses while the PostgreSQL volume
   that `HOOKRELAY_PG_VOLUME` names does not exist, so create it as step 4 of deploy/README.md says),
   then check that the volumes are on the data disk: the command below prints a path under
   `/srv/hookrelay-data/docker/volumes/`.

   ```bash
   docker volume inspect "$(sed -n 's/^HOOKRELAY_PG_VOLUME=//p' /opt/hookrelay/deploy/.env.prod)" --format '{{.Mountpoint}}'
   ```

6. **Verify the firewall** with `deploy/egress/verify-egress.sh` (step 7), and again after every
   firewall or NSG change. The R9.2 game day runs on the staging environment.
7. **Backups** (step R8.5) before customer data, with the storage of step 10, and the timers of
   `deploy/systemd` (deploy/README.md, step 9), ending with `host-state.py run-overdue` for the jobs
   the first unlock deferred.
8. **Paging** (beta only; decision 5 of step R8.4b, APPROVED 2026-12-08). Once the A record of the
   API host exists and the first unlock answered 401, set the repository variable that the
   scheduled workflow `.github/workflows/beta-host-check.yml` reads, from your workstation:
   `gh variable set BETA_API_HOST --repo Lord-Lava/hookrelay --body api.hook-relay.dev` (or the
   repository's Settings, Secrets and variables, Actions, Variables). It is a variable, not a secret:
   it holds the public host name only, and the check sends no credential. Then start the workflow
   once, `gh workflow run beta-host-check.yml --repo Lord-Lava/hookrelay`, and check that the run
   passes with `answered HTTP 401`. Failed runs notify the user who last modified the workflow's
   cron line, or, once the workflow has been disabled and re-enabled, the user who re-enabled it.
   That user must be the maintainer: only the maintainer re-enables the workflow, and then checks
   that e-mail notifications for failed workflow runs are on ([docs/observability.md, Host lock state](../../docs/observability.md#host-lock-state), which
   also states what the check cannot see). While the variable is unset the workflow probes nothing.

### 10. Storage for off-host backups (beta)

Step R8.5 sends pgBackRest's repository (`repo1-type=azure`) and the encrypted nightly logical
dump to one private container. This step creates it and the credential; R8.5 configures the tools.

Portal: **Storage accounts > Create**: StorageV2, Standard LRS; **Advanced**: require secure
transfer, minimum TLS 1.2, blob anonymous access disabled, storage account key access enabled;
**Networking**: public network access "Enabled from selected virtual networks and IP addresses",
`<vm-name>-vnet` / `<vm-name>-subnet` and `<admin-ip>`, no exceptions; **Data protection**: soft
delete for blobs and containers, 7 days. Then **Containers > + Container** `hookrelay-backups`
(private), **Access policy > Add policy** (`<sas-policy>`, permissions read, write, delete, list,
expiry `<sas-expiry>`), and **Shared access tokens** (signing method "Account key", stored access
policy `<sas-policy>`, HTTPS only).

```bash
az storage account create --resource-group <resource-group> --name <storage-account> --location <region> \
  --kind StorageV2 --sku Standard_LRS --access-tier Hot --https-only true --min-tls-version TLS1_2 \
  --allow-blob-public-access false --allow-shared-key-access true --allow-cross-tenant-replication false \
  --default-action Deny --bypass None
az storage account network-rule add --resource-group <resource-group> --account-name <storage-account> \
  --vnet-name <vm-name>-vnet --subnet <vm-name>-subnet
az storage account network-rule add --resource-group <resource-group> --account-name <storage-account> \
  --ip-address <admin-ip>
az storage account blob-service-properties update --resource-group <resource-group> --account-name <storage-account> \
  --enable-delete-retention true --delete-retention-days 7 \
  --enable-container-delete-retention true --container-delete-retention-days 7
az storage container-rm create --resource-group <resource-group> --storage-account <storage-account> \
  --name hookrelay-backups --public-access off
az storage container policy create --account-name <storage-account> --container-name hookrelay-backups \
  --name <sas-policy> --permissions rwdl --expiry <sas-expiry> --auth-mode key
(umask 077 && az storage container generate-sas --account-name <storage-account> --name hookrelay-backups \
  --policy-name <sas-policy> --https-only --auth-mode key --output tsv >hookrelay-backups.sas)
```

Check:

```bash
az storage account show --resource-group <resource-group> --name <storage-account> --query "{tls:minimumTlsVersion, httpsOnly:enableHttpsTrafficOnly, anonymousBlobs:allowBlobPublicAccess, sharedKey:allowSharedKeyAccess, defaultAction:networkRuleSet.defaultAction, bypass:networkRuleSet.bypass}" --output jsonc
az storage account network-rule list --resource-group <resource-group> --account-name <storage-account> --output jsonc
az storage container policy list --account-name <storage-account> --container-name hookrelay-backups --auth-mode key --output table
```

expects `TLS1_2`, `true`, `false`, `true`, `Deny`, `None`; the subnet and `<admin-ip>`; one policy
with permissions `rwdl` and the intended expiry (plus a `rl` policy only while a drill runs). Network rules can take a minute to apply.

**The credential.** What R8.4 renders for R8.5 is a service SAS for the `hookrelay-backups`
container only (pgBackRest `repo1-azure-account=<storage-account>`,
`repo1-azure-container=hookrelay-backups`, `repo1-azure-key-type=sas`, the token as
`repo1-azure-key`), bound to the stored access policy `<sas-policy>`:

- **Scope:** one container, permissions read, write, delete and list (pgBackRest expires its own
  backups). No account-level or other-container access, no permanent delete: a deleted or
  overwritten blob stays recoverable for 7 days through soft delete. Usable only over HTTPS, and
  only from the VM's subnet and `<admin-ip>` (storage firewall). The token covers every path in the
  container, so the new repository path of a cipher passphrase rotation
  (`HOOKRELAY_PGBACKREST_REPO_PATH`, [docs/secrets.md](../../docs/secrets.md#rotating-the-backup-cipher-passphrase-a-new-repository))
  needs no Azure change; that procedure also deletes the old repository's blobs.
- **Expiry:** the policy's `<sas-expiry>`, at most 90 days after it is created.
- **Handling:** `generate-sas` writes the token to `hookrelay-backups.sas` with mode 0600 and
  prints nothing; the account key is fetched by the CLI from the management plane and never shown.
  Put the token into the secret store that `deploy/bin/render-secrets.sh` renders from (step R8.4,
  ADR-025) under the name `pgbackrest-repo1-azure-key` (`sops edit`, then delete the local file);
  the script refuses a token that is not scoped to one container (`sr=c`) or lacks an expiry or
  stored access policy (`se=` or `si=`), and renders it as `HOOKRELAY_SECRETS_DIR/pgbackrest-repo1-azure-key`.
  R8.5 mounts that file and decides how pgBackRest reads it. Never paste it into a shell command, a
  commit, an issue or a log.
- **Rotation** (before `<sas-expiry>`, and at once on suspicion): create a new policy with a new
  name, generate its token as above, replace `pgbackrest-repo1-azure-key` in the secret store (then
  delete the local `.sas` file), render and recreate `postgres` on the running host with
  `ssh deploy@<dns-label>.<region>.cloudapp.azure.com 'sudo /opt/hookrelay/deploy/bin/unlock.sh --recreate-postgres' < hr-beta-host.agekey`
  (a locked host gets the plain unlock instead; never `--recreate-backend` alone:
  PostgreSQL renders `/run/pgbackrest/pgbackrest.conf` once at container start, so recreating only
  the backend leaves pgBackRest on the old SAS). Run `scripts/backup/pgbackrest.sh check`, then
  delete the old policy, which revokes its token within 30 seconds:
  `az storage container policy delete --account-name <storage-account> --container-name hookrelay-backups --name <sas-policy> --auth-mode key`
  with the old policy's name as `<sas-policy>`. Wait 35 seconds for revocation to take effect and
  run `scripts/backup/pgbackrest.sh check` again to confirm PostgreSQL succeeds on the new credential.
  A container holds at most five policies.
  Renewing the account key that signed a token (`az storage account keys renew`) revokes every
  token it signed: do it yearly and after a compromise, then rotate as above.
- **Restore drills use their own, read-only credential.** A drill (`restore-drill.sh --pitr` or `--latest`) only
  reads the repository, so it must not mount the read, write and delete token above into its
  throwaway container. Create a second stored access policy that allows read and list only and
  expires within a day, a token for it, and a drill-only secrets directory that holds that token and
  a copy of the cipher passphrase; give that directory to `--secrets-dir`, and delete the policy
  afterwards (a container holds at most five, and deleting one revokes its token within 30 seconds).
  The production policy and token are not changed:

  ```bash
  az storage container policy create --account-name <storage-account> --container-name hookrelay-backups \
    --name <drill-policy> --permissions rl --expiry <drill-expiry> --auth-mode key
  (umask 077 && az storage container generate-sas --account-name <storage-account> --name hookrelay-backups \
    --policy-name <drill-policy> --https-only --auth-mode key --output tsv >hookrelay-drill.sas)
  # On the host, in tmpfs like every rendered secret (ADR-025): install -d -m 0700 /run/hookrelay/drill-secrets,
  # install the token as pgbackrest-repo1-azure-key and a copy of the passphrase (from
  # /run/hookrelay/secrets, so the host must be unlocked) as pgbackrest-repo1-cipher-pass in it (mode
  # 0400); nothing else, also for --app-check (the drill gives the restored application role a
  # throwaway password). Run the drill (--latest on an idle host, docs/operations/backup-restore.md
  # "Which repository drill"), rm -rf /run/hookrelay/drill-secrets, then:
  az storage container policy delete --account-name <storage-account> --container-name hookrelay-backups \
    --name <drill-policy> --auth-mode key
  ```

- **Why the account key stays enabled** (`--allow-shared-key-access true`): a service SAS is signed
  with an account key. The alternatives without it are a user delegation SAS, which lives at most 7
  days and needs an Entra ID sign-in to renew, and a managed identity of the VM
  (`repo1-azure-key-type=auto`), which needs no secret but needs the instance metadata service,
  which the host policy denies to containers on purpose. R8.5 may revisit the managed identity if
  pgBackRest runs on the host itself. Retention: soft-deleted blobs stay 7 days beyond the backup
  retention; R8.5 counts them against the published 30-day window.
- **Lifecycle rule for logical dumps (required):** the nightly `pg_dump` files under `logical/` are
  deleted 21 days after upload (plus 7 days of soft delete = 28 days, within the 35-day maximum
  backup lifetime of [backup-restore.md](../../docs/operations/backup-restore.md#retention-and-encryption-rules)):

  ```bash
  policy='{"rules":[{"enabled":true,"name":"hookrelay-logical-expiry","type":"Lifecycle","definition":{"filters":{"blobTypes":["blockBlob"],"prefixMatch":["hookrelay-backups/logical/"]},"actions":{"baseBlob":{"delete":{"daysAfterCreationGreaterThan":21}}}}}]}'
  az storage account management-policy create --account-name <storage-account> \
    --resource-group <resource-group> --policy "$policy"
  az storage account management-policy show --account-name <storage-account> \
    --resource-group <resource-group> --query 'policy.rules[].{name:name,prefix:definition.filters.prefixMatch}'
  ```

  The rule is scoped to `logical/` on purpose. Never add a lifecycle rule for the whole container:
  it would delete pgBackRest files outside pgBackRest's own expiry and corrupt the repository. For
  the same reason the repository's path (`/hookrelay`, or `HOOKRELAY_PGBACKREST_REPO_PATH`) never
  lies under `logical/`; `deploy/bin/deploy.sh` refuses such a path.

### 11. Teardown

Back up first (step R8.5): deleting a resource group is irreversible and deletes the data disk and
the storage account with it.

```bash
az group delete --name <resource-group>
az group exists --name <resource-group>
az resource list --query "[].{name:name, type:type, group:resourceGroup}" --output table
```

`az group delete` asks for confirmation; `az group exists` then prints `false`, and the resource
list shows nothing billable that you still pay for (Azure's own `NetworkWatcherRG` may remain; it
costs nothing by itself). Remove the budget only with the last environment, with
`subscription_id` set as in step 7:
`az rest --method delete --url "https://management.azure.com/subscriptions/${subscription_id}/providers/Microsoft.Consumption/budgets/hookrelay-monthly?api-version=2026-06-01"`.
Check the costs of the past days in **Cost Management > Cost analysis**.

## Operating

- **Start and stop.** `az vm start --resource-group <resource-group> --name <vm-name>` and
  `az vm deallocate --resource-group <resource-group> --name <vm-name>`. After a start the host is
  locked: Caddy answers 503 until you unlock it from your workstation
  ([host-unlock.md](../../docs/runbooks/host-unlock.md)); the unlock runs `deploy.sh` (with its
  checks) and the overdue backups. Run `verify-egress.sh` after the unlock. Unlock right after the
  start: a run of the beta host check (hand-off step 8) that sees the 503 fails and notifies. While
  the VM is deallocated the check passes with a notice; that is by design.
- **Measurement windows** (R5.4, R9.2). On the current Azure for Students subscription the regional
  vCPU quota is fully used by the beta, staging and receiver VMs, so the resize below is not
  possible for R9.2. The maintainer decided on 2026-12-12 (decision P3) that R9.2 stays on
  `Standard_B2s_v2`, with the caveats and the review in
  [staging-game-day.md, section 12](../../docs/operations/staging-game-day.md#12-measurement-window-review-standard_b4s_v2).
  Where quota allows: `az vm deallocate`, then
  `az vm resize --resource-group <resource-group> --name <vm-name> --size Standard_B4s_v2`, then
  `az vm start`; afterwards back to the default size the same way. For a run past the shutdown time,
  `az vm auto-shutdown --resource-group <resource-group> --name <vm-name> --off`, and set it again
  with the command of step 7 when the run ends.
- **Your address changed.** SSH from the new address is refused twice, by the NSG and by the host
  firewall. Update both, and the storage firewall:

  ```bash
  az network nsg rule update --resource-group <resource-group> --nsg-name <vm-name>-nsg \
    --name allow-ssh-admin --source-address-prefixes <admin-ip>/32
  az vm run-command invoke --resource-group <resource-group> --name <vm-name> --command-id RunShellScript \
    --scripts "sed -i 's#^HOOKRELAY_SSH_ALLOW_V4=.*#HOOKRELAY_SSH_ALLOW_V4=<admin-ip>/32#' /etc/hookrelay/egress.conf && systemctl reload hookrelay-egress.service"
  az storage account network-rule add --resource-group <resource-group> --account-name <storage-account> \
    --ip-address <admin-ip>
  ```

  then remove the old address with `az storage account network-rule remove` and the same options.
  `run-command` runs as root through the Azure VM agent: anyone who may run it on the VM is root
  on it, so keep the subscription's role assignments to the operators.
- **Docker updates.** Docker's packages are held and never upgraded automatically. To move them:
  read the release notes, change the four versions in `cloud-init.yaml` and `docs/stack-versions.md`
  in one reviewed change, then on each host
  `sudo apt-mark unhold docker-ce docker-ce-cli containerd.io docker-compose-plugin`,
  `sudo apt-get install --no-install-recommends` with the four `name=version` pairs,
  `sudo apt-mark hold` with the four names, and redeploy. Ubuntu's own packages, the kernel
  included, come from unattended security upgrades.
- **Rebuild the VM on the same data.** `az vm delete --resource-group <resource-group> --name <vm-name>`
  removes the VM, its OS disk and its network interface; the data disk and the address stay. Run
  step 6's `az vm create` again: cloud-init finds the ext4 filesystem on LUN 0 and keeps it. Then
  follow the hand-off again (the store is copied again; the identity stays on your workstation);
  the volumes, and with them the database, are the old ones.

## Variant: the staging webhook receiver host

[deploy/staging-receiver/](../staging-receiver/README.md) needs ports 80 and 443 of its own, so it
runs on a third, small VM in the staging resource group. Run steps 3 to 8 with its own
`<vm-name>` and `<dns-label>`, size `Standard_B2ts_v2` (2 vCPU, 1 GiB; `Standard_B1ms` on the
v1 family), and a 16 GiB data disk. In step 7 set only the auto-shutdown (the budget exists once
per subscription); skip step 10. Then follow that README's host preparation. Its host name is the
receiver's `RECEIVER_PUBLIC_HOST`, `<dns-label>.<region>.cloudapp.azure.com`. It runs no HookRelay
service, so the host firewall of deploy/egress is not installed there; the NSG is its boundary.

## Why no infrastructure-as-code tool

One VM per environment and about a dozen resources, created rarely and by one operator: a
checklist with a check after every step is shorter to review than a tool, its state file and its
provider versions, and adds no dependency to admit (AGENTS.md section 4.1). The cost is drift: two
environments are only as alike as the care taken in following the same steps. Revisit when a
second operator or more than two environments must stay identical, when hosts are recreated often,
or at paid production; then choose a tool after a licence review (OpenTofu is MPL-2.0, Terraform
BSL 1.1, Bicep is Azure-only), as ADR-024 records.

## What is verified

| Check | Where | Result (2026-12-04) |
|---|---|---|
| `python3 scripts/check-azure-host.py` (cloud-config, secrets, pins, host baseline, NSG ports, private ports, VM, costs, storage, placeholders) | CI step and locally | passed |
| `cloud-init schema --config-file deploy/azure/cloud-init.yaml`, YAML parsed by PyYAML equals the checker's parse, `bash -n` and `shellcheck` of the host script, `scripts/check-azure-host-access.sh` | CI step in `ubuntu:24.04` (cloud-init of noble-updates); locally with cloud-init 26.2 and ShellCheck 0.9.0 | valid, equal, clean, passed |
| Data-disk logic against loop devices: an empty disk formatted; an ext4 disk kept byte for byte on a second run; a GPT or DOS partition table and a swap signature refused and untouched; fstab line added once, a conflicting one refused; LUN 0 found under both symlink schemes | locally, privileged `ubuntu:24.04` container (mounting is stubbed: Docker Desktop allows no block-device mount) | as described |
| Docker key and packages: the real key accepted, a wrong key and a two-key file refused; the four pinned versions installed from a hash-checked copy of Docker's signed noble repository without recommended extras, held, unchanged by a second run, a different version refused, a tampered `InRelease` rejected | locally, `ubuntu:24.04` for linux/amd64 | as described |
| The whole host script as cloud-init runs it (its own `set -euo pipefail`): first run with apt's list and frontend locks held by other processes (apt-get update and apt-get install retried until they are free), an empty data disk formatted, the pins installed and held, `deploy` in the `docker` group, sshd checked; a second run changes nothing (disk image byte for byte, one fstab line, nothing newly installed) | locally, privileged `ubuntu:24.04` container for linux/amd64 with openssh-server (systemctl, mounting, the key download and `docker info` stubbed; packages from the hash-checked repository copy) | exit 0 both times |
| sshd check of the host script against the real `sshd -T` (4404 bytes of output, more than one pipe buffer) | locally, the same container, 100 runs | 100 passed; a drop-in enabling password or root login is refused |
| Named volumes under the data root with Docker Engine 29.10.1 | locally, Docker-in-Docker with `--data-root /srv/hookrelay-data/docker` | `/srv/hookrelay-data/docker/volumes/hookrelay-prod_postgres_data/_data` |
| Creating the resources and the checks of steps 1 to 11 | Azure | beta: run by the maintainer, 2026-12-05; staging and the receiver variant: steps 1 to 10 run and verified by the maintainer, 2026-12-11 (not re-run here; [deployment log](../../docs/operations/deployment-log.md)) |

## References

Consulted on 2026-12-04:

- Azure CLI reference (latest): [az group](https://learn.microsoft.com/en-us/cli/azure/group),
  [az network nsg rule](https://learn.microsoft.com/en-us/cli/azure/network/nsg/rule),
  [az network vnet subnet](https://learn.microsoft.com/en-us/cli/azure/network/vnet/subnet),
  [az network public-ip](https://learn.microsoft.com/en-us/cli/azure/network/public-ip),
  [az disk](https://learn.microsoft.com/en-us/cli/azure/disk),
  [az vm](https://learn.microsoft.com/en-us/cli/azure/vm) (create, auto-shutdown, list-skus,
  list-usage, resize, deallocate),
  [az vm image](https://learn.microsoft.com/en-us/cli/azure/vm/image),
  [az vm run-command](https://learn.microsoft.com/en-us/cli/azure/vm/run-command),
  [az storage account](https://learn.microsoft.com/en-us/cli/azure/storage/account),
  [az storage container](https://learn.microsoft.com/en-us/cli/azure/storage/container),
  [az storage container policy](https://learn.microsoft.com/en-us/cli/azure/storage/container/policy),
  [az storage container-rm](https://learn.microsoft.com/en-us/cli/azure/storage/container-rm),
  [az policy assignment](https://learn.microsoft.com/en-us/cli/azure/policy/assignment),
  [az consumption budget](https://learn.microsoft.com/en-us/cli/azure/consumption/budget),
  [az rest](https://learn.microsoft.com/en-us/cli/azure/reference-index#az-rest).
- [Budgets - Create Or Update (REST)](https://learn.microsoft.com/en-us/rest/api/consumption/budgets/create-or-update),
  [Network security groups](https://learn.microsoft.com/en-us/azure/virtual-network/network-security-groups-overview),
  [Public IP addresses](https://learn.microsoft.com/en-us/azure/virtual-network/ip-services/public-ip-addresses),
  [Storage network security](https://learn.microsoft.com/en-us/azure/storage/common/storage-network-security),
  [Stored access policies](https://learn.microsoft.com/en-us/rest/api/storageservices/define-stored-access-policy),
  [Trusted Launch](https://learn.microsoft.com/en-us/azure/virtual-machines/trusted-launch),
  [B-series v1](https://learn.microsoft.com/en-us/azure/virtual-machines/sizes/general-purpose/bv1-series),
  [Bsv2-series](https://learn.microsoft.com/en-us/azure/virtual-machines/sizes/general-purpose/bsv2-series),
  [Attach a data disk](https://learn.microsoft.com/en-us/azure/virtual-machines/linux/add-disk),
  [VM states and billing](https://learn.microsoft.com/en-us/azure/virtual-machines/states-billing).
- [Find Ubuntu images on Azure (Canonical)](https://documentation.ubuntu.com/azure/azure-how-to/instances/find-ubuntu-images/),
  [azure-vm-utils disk identification](https://github.com/Azure/azure-vm-utils/blob/main/doc/disk-identification.md).
- [Install Docker Engine on Ubuntu](https://docs.docker.com/engine/install/ubuntu/),
  [Docker Engine 29 release notes](https://docs.docker.com/engine/release-notes/29/).
- [cloud-init module reference](https://docs.cloud-init.io/en/latest/reference/modules.html),
  [pgBackRest configuration (Azure repository options)](https://pgbackrest.org/configuration.html),
  [Let's Encrypt rate limits](https://letsencrypt.org/docs/rate-limits/),
  [Caddy automatic HTTPS](https://caddyserver.com/docs/automatic-https),
  [Public Suffix List](https://publicsuffix.org/list/public_suffix_list.dat).
