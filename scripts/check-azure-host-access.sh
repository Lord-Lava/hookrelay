#!/usr/bin/env bash
# Runs configure_access of the Azure host script (deploy/azure/cloud-init.yaml, remediation step
# R8.3a) against the real OpenSSH server of Ubuntu 24.04, under the script's own set -euo pipefail.
# Static checks cannot catch a check that fails at run time, such as `sshd -T | grep -q` dying of
# SIGPIPE; this runs the function itself.
#
# CI runs it as root in the digest-pinned ubuntu:24.04 container with openssh-server and
# python3-yaml installed. It changes that container: it writes the cloud-init write_files, adds the
# deploy user and the docker group, and stubs systemctl (a container has no systemd). Never run it
# on a workstation or a real host.
#
# Usage: check-azure-host-access.sh <cloud-init.yaml> <host script>
set -euo pipefail

[ "$#" -eq 2 ] || { echo "usage: $0 <cloud-init.yaml> <host script>" >&2; exit 2; }
cloud_init=$1
host_script=$2
runs=10

# The files cloud-init writes before runcmd, except the host script itself.
python3 - "$cloud_init" <<'EOF'
import os, sys, yaml
for item in yaml.safe_load(open(sys.argv[1], encoding='utf-8'))['write_files']:
    if item['path'] == '/usr/local/sbin/hookrelay-prepare-host':
        continue
    os.makedirs(os.path.dirname(item['path']), exist_ok=True)
    with open(item['path'], 'w', encoding='utf-8') as target:
        target.write(item['content'])
    os.chmod(item['path'], int(item['permissions'], 8))
EOF
getent group docker >/dev/null || groupadd --system docker
id deploy >/dev/null 2>&1 || useradd --create-home deploy
stubs=$(mktemp -d)
printf '#!/bin/sh\nexit 0\n' >"$stubs/systemctl"
chmod 0755 "$stubs/systemctl"

configure_access() {
    PATH="$stubs:$PATH" bash -c 'source "$1" && configure_access' configure_access "$host_script"
}

for ((run = 1; run <= runs; run++)); do
    configure_access || { echo "FAIL: configure_access failed on run $run of $runs" >&2; exit 1; }
done
groups=" $(id -nG deploy) "
[[ $groups == *" docker "* ]] || { echo 'FAIL: deploy is not in the docker group' >&2; exit 1; }

# A drop-in read before 10-hookrelay.conf wins (sshd keeps the first value): the check must refuse it.
for weak in 'PasswordAuthentication yes' 'KbdInteractiveAuthentication yes' 'PermitRootLogin yes'; do
    printf '%s\n' "$weak" >/etc/ssh/sshd_config.d/01-weak.conf
    if configure_access 2>/dev/null; then
        echo "FAIL: configure_access accepted '$weak'" >&2
        exit 1
    fi
done
rm /etc/ssh/sshd_config.d/01-weak.conf
echo "OK: configure_access passed $runs runs and refused password, keyboard-interactive and root login"
