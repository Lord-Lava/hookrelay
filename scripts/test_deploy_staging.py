#!/usr/bin/env python3
"""Offline regression tests for scripts/deploy-staging.sh. No Azure, network, Docker or SSH operation
is executed: fakes stand in for them. Test names follow givenX_whenY_thenZ. Needs bash 4.4 or later."""
import json
import os
import re
import signal
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name('deploy-staging.sh')
SOURCE = SCRIPT.read_text()
EXPECTED_RC_SHA = re.search(r'^readonly EXPECTED_RC_SHA="([0-9a-f]{40})"$', SOURCE, re.M).group(1)

# The setting names of deploy/.env.prod.example at the release this runner deploys, v0.3.0 (commit
# EXPECTED_RC_SHA), in the file's order. make_env_file reads the example from that tag with git show,
# so the fake git serves these, not the checkout's example, which later releases extend (v0.4.0 adds
# KEYCLOAK_SMTP_REPLY_TO, for example).
V030_EXAMPLE_KEYS = (
    'HOOKRELAY_IMAGE', 'HOOKRELAY_POSTGRES_IMAGE', 'HOOKRELAY_FRONTEND_IMAGE', 'HOOKRELAY_PG_VOLUME',
    'HOOKRELAY_BACKUP_AZURE_ACCOUNT', 'HOOKRELAY_PGBACKREST_REPO_PATH', 'HOOKRELAY_DUMP_RECIPIENT',
    'HOOKRELAY_PUBLIC_HOST', 'HOOKRELAY_AUTH_HOST', 'HOOKRELAY_DASHBOARD_HOST', 'ACME_EMAIL',
    'HOOKRELAY_SECRETS_DIR', 'HOOKRELAY_RUNTIME_DIR', 'KEYCLOAK_IMAGE', 'KEYCLOAK_SMTP_ENABLED',
    'KEYCLOAK_SMTP_HOST', 'KEYCLOAK_SMTP_PORT', 'KEYCLOAK_SMTP_FROM', 'KEYCLOAK_SMTP_USER', 'SIGNING_KEY_VERSION',
    'SIGNING_REENCRYPT_ON_STARTUP', 'SIGNING_VERIFY_ON_STARTUP', 'FANOUT_ENABLED', 'FANOUT_ROLLOUT_REVIEWED',
    'FANOUT_ACCEPT_EVENTS_FROM', 'DELIVERY_DISPATCHER_ENABLED', 'RETENTION_ENABLED', 'HOOKRELAY_ENVIRONMENT',
    'HOOKRELAY_INSTANCE_ID', 'HOOKRELAY_HOST_NAME', 'HOOKRELAY_ALERT_RECEIVER', 'HOOKRELAY_ALERT_SMTP_HOST',
    'HOOKRELAY_ALERT_SMTP_PORT', 'HOOKRELAY_ALERT_SMTP_FROM', 'HOOKRELAY_ALERT_SMTP_TO',
    'HOOKRELAY_ALERT_SMTP_USERNAME', 'DB_POOL_MAX_SIZE', 'HOOKRELAY_CONSOLE_ENABLED',
)

# Offline stand-ins on PATH. The fake OpenSSH records its arguments and runs the remote command
# locally (stdin preserved unless -n), so the remote transport is exercised without a network.
FAKES = {
    'ssh': r'''#!/usr/bin/env bash
set -u
printf '%s\n' "$@" > "$FAKE_LOG/ssh.args"
if [ "$1" = -n ]; then exec </dev/null; fi
host=${*: -2:1}
command=${*: -1}
if [ -n "${FAKE_SSH_RECORD_ONLY:-}" ]; then exit 0; fi
if [ -n "${FAKE_SSH_SLEEP:-}" ]; then exec sleep "$FAKE_SSH_SLEEP"; fi
if [ -n "${FAKE_SSH_TRUNCATE:-}" ]; then
    input=$(cat)
    printf '%s\n' "$input" | head -n -1 | FAKE_UNAME=$host bash -c "$command"
    exit
fi
FAKE_UNAME=$host exec bash -c "$command"
''',
    'sudo': '#!/usr/bin/env bash\n[ "$1" = -n ] || exit 64\nshift\nexec "$@"\n',
    'uname': '#!/usr/bin/env bash\nif [ "${1:-}" = -n ] && [ -n "${FAKE_UNAME_OVERRIDE:-}" ]; then echo some-other-host; elif [ "${1:-}" = -n ] && [ -n "${FAKE_UNAME:-}" ]; then echo "$FAKE_UNAME"; else exec /usr/bin/uname "$@"; fi\n',
    # Reads all of its standard input, as `docker compose exec -T` forwards it to the container.
    'drain': '#!/usr/bin/env bash\ncat >/dev/null\necho drained\n',
}

# Prepended to the real §13 remote script: the host checkout lives in FAKE_ROOT, and Docker answers
# from fixtures. Each FIX_* variable injects one deviation.
SECTION13_FAKES = r"""
cd() { builtin cd "$FAKE_ROOT"; }
find() { printf '%s' "${FIX_RESIDUE:-}"; }
cat() { if [ "$1" = /var/lib/hookrelay/releases/image-digest.txt ]; then command cat "$FAKE_ROOT/releases/image-digest.txt"; else command cat "$@"; fi; }
git() {
    case "$*" in
        *rev-parse*) echo "${FIX_HEAD:-262fa2f66f80b7d87f049a013078b8dd7308f18c}" ;;
        *status*) printf '%s' "${FIX_DIRTY:-}" ;;
        *) return 94 ;;
    esac
}
pinned() { case "$1" in backend) command cat "$FAKE_ROOT/releases/image-digest.txt" ;; *) command cat "$FAKE_ROOT/deploy/$1-image-digest.txt" ;; esac; }
docker() {
    if [ "$1" = volume ]; then printf '%s\n' "${FIX_MOUNTPOINT:-/srv/hookrelay-data/docker/volumes/$3/_data}"; return; fi
    if [ "$1" = inspect ]; then
        local service=${4#id-}
        case "$3" in
            *Config.Image*) if [ "$service" = "${FIX_OTHER_IMAGE:-}" ]; then echo ghcr.io/lord-lava/other@sha256:0000; else pinned "$service"; fi ;;
            *Mounts*) echo "${FIX_MOUNTED:-hookrelay-prod_postgres_data}" ;;
            *) return 95 ;;
        esac
        return
    fi
    [ "$1" = compose ] || return 90
    shift
    while [ "$1" = --env-file ] || [ "$1" = -f ]; do shift 2; done
    case "$1" in
        config) if [ "${2:-}" = --profiles ]; then printf '%s' "${FIX_PROFILES:-}"; else printf '%s\n' "$FIX_COMPOSE_JSON"; fi; return ;;
        ps) [ "$2" = -q ] || return 96; [ "$3" = "${FIX_STOPPED:-}" ] || echo "id-$3"; return ;;
        exec) [ "$2" = -T ] || return 93; shift 2 ;;
        *) return 91 ;;
    esac
    local service=$1
    shift
    case "$service:$*" in
        postgres:*flyway_schema_history*) echo "${FIX_FLYWAY:-61}" ;;
        postgres:*realm*) echo "${FIX_REALM_ROWS:-1}" ;;
        backend:bash*) printf 'HTTP/1.1 %s \r\n' "${FIX_READINESS:-200}" ;;
        backend:sh*) return "${FIX_JAVA_TOOL_OPTIONS_STATUS:-0}" ;;
        backend:env) [ -z "${FIX_ENV_FAILS:-}" ] || return 1; printf 'PATH=/usr/bin\nHOSTNAME=backend\n%s' "${FIX_EXTRA_ENV:-}" ;;
        prometheus:*) printf '{"data":{"activeTargets":[{"labels":{"job":"hookrelay-backend"},"health":"up"},{"labels":{"job":"prometheus"},"health":"up"},{"labels":{"job":"rabbitmq"},"health":"%s"}]}}' "${FIX_RABBITMQ_TARGET:-up}" ;;
        alertmanager:wget*) printf '[{"labels":{"alertname":"HookRelayAlertingHeartbeat"},"status":{"state":"active"},"receivers":[{"name":"%s"}]}]' "${FIX_HEARTBEAT_RECEIVER:-heartbeat}" ;;
        alertmanager:amtool*) printf 'Alertname                   Starts At\n%s  2026-12-14 08:00:00 UTC\n' "${FIX_AMTOOL_ALERT:-HookRelayAlertingHeartbeat}" ;;
        grafana:*) printf '{"database":"%s"}' "${FIX_GRAFANA_DB:-ok}" ;;
        *) echo "unexpected fake docker call: $service $*" >&2; return 92 ;;
    esac
}
"""

class RunnerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.state = self.root / '.staging-deploy'
        (self.state / 'checkpoints').mkdir(parents=True)
        (self.state / 'deploy.log').touch()
        self.fakes = self.root / 'fake-bin'
        self.fakes.mkdir()
        for name, body in FAKES.items():
            (self.fakes / name).write_text(body)
            (self.fakes / name).chmod(0o755)
        self.env = dict(os.environ, GD_LOCAL=str(self.root), HOME=str(self.root), FAKE_LOG=str(self.root),
                        PATH=str(self.fakes) + os.pathsep + os.environ['PATH'], HR_STAGING_BACKUP_ACCOUNT='exampleaccount')
    def bash(self, body, *, success=True, env=None):
        r = subprocess.run(['bash','-c','source "$1"\n'+body,'test',str(SCRIPT)],env=dict(self.env,**(env or {})),capture_output=True,text=True,timeout=15)
        self.assertEqual(r.returncode == 0, success, r.stdout+r.stderr)
        # A failure must come from the guard under test, never from an unset fixture variable.
        self.assertNotIn('unbound variable', r.stderr)
        return r
    def checkpoint(self, id):
        return self.state / 'checkpoints' / (id+'.done')

    # ==================== CHECKPOINT AND STAGE TESTS ====================

    def test_givenIntermediateCommandFailure_whenAnyStageRuns_thenNoCheckpointIsWritten(self):
        for i in range(3,22):
            id=f'{i:02d}'
            with self.subTest(stage=id):
                r=self.bash(f'bad() {{ true; false; echo CONTINUED; }}; run_step {id} test bad',success=False)
                self.assertNotIn('CONTINUED',r.stdout)
                self.assertFalse(self.checkpoint(id).exists())
                self.assertIn(f'step={id} status=FAILED',(self.state/'deploy.log').read_text())
    def test_givenStageCallsDie_whenRun_thenExitsWithoutCheckpoint(self):
        r=self.bash('bad() { die "injected"; echo CONTINUED; }; run_step 13 test bad',success=False)
        self.assertNotIn('CONTINUED',r.stdout)
        self.assertFalse(self.checkpoint('13').exists())
    def test_givenFailingPipeline_whenStageRuns_thenNoCheckpointIsWritten(self):
        self.bash('bad() { false | cat; echo CONTINUED; }; run_step 16 test bad',success=False)
        self.assertFalse(self.checkpoint('16').exists())
    def test_givenFailingCommandSubstitution_whenStageRuns_thenNoCheckpointIsWritten(self):
        self.bash('bad() { result=$(false; echo hidden); echo CONTINUED; }; run_step 16 test bad',success=False)
        self.assertFalse(self.checkpoint('16').exists())
    def test_givenSuccessfulStage_whenRunTwice_thenRunsOnceAndRecordsPass(self):
        r=self.bash('ok() { echo EXECUTED; }; run_step 13 test ok; run_step 13 test ok')
        self.assertEqual(r.stdout.count('EXECUTED'),1)
        self.assertTrue(self.checkpoint('13').read_text().strip().endswith(' PASS'))
    def test_givenManualStage_whenAttested_thenCheckpointRecordsAttestedWithItsLabel(self):
        self.bash("ok() { :; }; run_step 15 test ok <<< maintainer; run_step 20 test ok <<< delegated:assistant")
        self.assertTrue(self.checkpoint('15').read_text().strip().endswith(' ATTESTED by=maintainer'))
        self.assertTrue(self.checkpoint('20').read_text().strip().endswith(' ATTESTED by=delegated:assistant'))
    def test_givenCheckpointWithoutStatus_whenResumed_thenRejected(self):
        self.checkpoint('13').write_text('2026-12-13T08:00:00Z\n')
        self.bash('ok() { :; }; run_step 13 test ok',success=False)
    def test_givenChangedBootIdentity_whenCheckBoots_thenResumeIsBlocked(self):
        (self.state/'boot-ids').write_text('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb\n')
        r=self.bash('ssh() { echo cccccccc-cccc-cccc-cccc-cccccccccccc; }; check_boots',success=False)
        self.assertIn('VM reboot detected',r.stderr)
        self.assertTrue((self.state/'boot-ids').read_text().startswith('aaaaaaaa'))
    def test_givenMutatedReleaseAsset_whenReleaseHashesAsserted_thenRefused(self):
        rc=self.root/'release-v0.3.0'; n1=self.root/'release-v0.2.1'; rc.mkdir(); n1.mkdir()
        for f in ('image-digest.txt','postgres-image-digest.txt','keycloak-image-digest.txt','frontend-image-digest.txt','rc-commit.txt'):
            (rc/f).write_text('synthetic\n')
        (n1/'image-digest.txt').write_text('synthetic n1\n')
        self.bash('release_hashes > "$STATE_DIR/release-hashes"; assert_release_hashes')
        (rc/'image-digest.txt').write_text('changed\n')
        self.bash('assert_release_hashes',success=False)
    def test_givenMissingReleaseAsset_whenReleaseHashesComputed_thenFails(self):
        self.bash('release_hashes',success=False)
    # ==================== STORE, RELEASE AND HOST CHECK TESTS ====================

    def store(self, *, plaintext=False, extra_recipient=False, extra_entries=()):
        host='age1'+'a'*58; maintainer='age1'+'b'*58
        names='grafana-admin-password hookrelay.console.keycloak-admin.client-secret hookrelay.signing.encryption-key keycloak-dashboard-client-secret keycloak-db-password keycloak-smtp-password pgbackrest-repo1-azure-key pgbackrest-repo1-cipher-pass postgres-superuser-password spring.datasource.password spring.rabbitmq.password'.split()
        cipher='ENC[AES256_GCM,data:YWJj,iv:YWJj,tag:YWJj,type:str]'
        lines=[f'{n}: '+('NEVER_PRINT_ME' if plaintext and i==0 else cipher) for i,n in enumerate(names)]
        lines+=[f'{n}: {cipher}' for n in extra_entries]
        lines+=['sops:','    age:',f'        - recipient: {host}',f'        - recipient: {maintainer}']
        if extra_recipient: lines+=[f'        - recipient: age1'+ 'c'*58]
        lines+=['    mac: '+cipher]
        f=self.root/'store.yaml'; f.write_text('\n'.join(lines)+'\n')
        return dict(HR_STAGING_STORE_FILE=str(f),HR_STAGING_HOST_RECIPIENT=host,HR_STAGING_MAINTAINER_RECIPIENT=maintainer)
    def test_givenPlaintextStoreEntry_whenValidateStore_thenRejectedWithoutEchoingTheValue(self):
        r=self.bash('validate_store',success=False,env=self.store(plaintext=True))
        self.assertNotIn('NEVER_PRINT_ME',r.stdout+r.stderr)
    def test_givenExtraSopsRecipient_whenValidateStore_thenRejected(self):
        self.bash('validate_store',success=False,env=self.store(extra_recipient=True))
    def test_givenExpectedCiphertextStore_whenValidateStore_thenAccepted(self):
        self.bash('validate_store',env=self.store())
    def test_givenInterruptedDrillMarker_whenNewDrillPolicy_thenRefusedAndMarkerKept(self):
        (self.state/'drill-policy-name').write_text('drill-existing\n')
        r=self.bash('new_drill_policy',success=False)
        self.assertIn('interrupted drill',r.stderr)
        self.assertEqual((self.state/'drill-policy-name').read_text(),'drill-existing\n')
    def test_givenUnreachableHost_whenDrillCleanup_thenPolicyIsNotRevoked(self):
        (self.state/'drill-policy-name').write_text('drill-test\n')
        r=self.bash('assert_storage_scope(){ :; }; ssh(){ return 255; }; az(){ echo REVOKED; }; DRILL_POLICY_ACTIVE=1; DRILL_POLICY=drill-test; cleanup_drill_on_exit',success=False)
        self.assertNotIn('REVOKED',r.stdout)
        self.assertTrue((self.state/'drill-policy-name').exists())
    def test_givenFailedAzureRevocation_whenDrillCleanup_thenMarkerIsKept(self):
        (self.state/'drill-policy-name').write_text('drill-test\n')
        self.bash('assert_storage_scope(){ :; }; remote_script(){ cat >/dev/null; }; policy_entries(){ printf "drill-test|rl|x\\nstore|rwdl|x\\n"; }; az(){ return 1; }; DRILL_POLICY_ACTIVE=1; DRILL_POLICY=drill-test; cleanup_drill_on_exit',success=False)
        self.assertTrue((self.state/'drill-policy-name').exists())
    def test_givenReleaseTag_whenVerifySignature_thenUsesTheExactCertificateIdentity(self):
        r=self.bash('cosign(){ printf "%s\\n" "$@" >&2; }; verify_signature fake yes v0.3.0')
        self.assertIn('@refs/tags/v0.3.0',r.stderr)
        self.assertNotIn('identity-regexp',r.stderr)
    def test_givenUnexpectedHost_whenSsh_thenRefused(self):
        self.bash('ssh hr-beta true',success=False)
    def test_givenPlanStatusOrHelp_whenRun_thenNoStateIsWritten(self):
        for arg in ('--plan','--status','--help'):
            r=subprocess.run(['bash',str(SCRIPT),arg],env=self.env,capture_output=True,text=True,timeout=10)
            self.assertEqual(r.returncode,0,r.stderr)
        self.assertFalse(any((self.state/'checkpoints').iterdir()))
    def test_givenEmbeddedScripts_whenParsed_thenAllShellAndPythonCompile(self):
        subprocess.run(['bash','-n',str(SCRIPT)],check=True)
        # Heredoc blocks in the script: remote shell blocks may contain nested Python heredocs.
        for match in re.finditer(r"<<'REMOTE'\n(.*?)\nREMOTE(?:\n|$)",SOURCE,re.S):
            r=subprocess.run(['bash','-n'],input=match[1]+'\n',capture_output=True,text=True)
            self.assertEqual(r.returncode,0,r.stderr)
        for match in re.finditer(r"<<'(PY|PYCODE)'\n(.*?)\n\1(?:\n|$)",SOURCE,re.S):
            compile(match[2],'<embedded-python>','exec')


    def test_givenHybridMaintainerRecipient_whenValidateStore_thenOnlyTheExactRecipientIsAccepted(self):
        env=self.store()
        p=Path(env['HR_STAGING_STORE_FILE'])
        hybrid='age1pq1'+'q'*1952
        p.write_text(p.read_text().replace(env['HR_STAGING_MAINTAINER_RECIPIENT'],hybrid))
        self.bash('validate_store',env=dict(env,HR_STAGING_MAINTAINER_RECIPIENT=hybrid))
        self.bash('validate_store',success=False,env=dict(env,HR_STAGING_MAINTAINER_RECIPIENT='age1pq1'+'r'*1952))
        p.write_text(p.read_text().replace('    mac:', '        - recipient: malformed\n    mac:'))
        self.bash('validate_store',success=False,env=dict(env,HR_STAGING_MAINTAINER_RECIPIENT=hybrid))

    def test_givenLargeBlobListing_whenBackupObjectExists_thenMatchesOnlyTheExactName(self):
        self.bash('blobs=$(printf "%s\\n" logical/wanted; seq 1 100000); backup_object_exists logical/wanted "$blobs"')
        self.bash('blobs=$(printf "%s\\n" logical/wanted; seq 1 100000); backup_object_exists logical/want "$blobs"',success=False)

    def test_givenCaddyWithoutHealthcheck_whenContainersChecked_thenItMustStillBeRunning(self):
        for receiver in (True, False):
            section='deploy_receiver()' if receiver else 'verify_first_start()'
            prefix='ids=$(docker compose' if receiver else 'ids=$(compose ps -q)'
            start=SOURCE.index(prefix, SOURCE.index(section))
            end=SOURCE.index('\ndone\n',start)+len('\ndone\n')
            actual=SOURCE[start:end]
            ids='receiver caddy' if receiver else 'caddy backend postgres rabbitmq keycloak frontend prometheus alertmanager grafana'
            mock=r"""
compose() { for id in $FIXTURE_IDS; do printf '%s\n' "$id"; done; }
docker() {
    if [ "$1" = compose ]; then compose; return; fi
    [ "$1" = inspect ] || return 3
    local f=$3 svc=$4
    case "$f" in
        *'com.docker.compose.service'*) printf '%s\n' "$svc" ;;
        *Health*) if [ "$svc" = caddy ]; then echo none; elif [ "$svc" = "$UNHEALTHY" ]; then echo unhealthy; else echo healthy; fi ;;
        *Running*) if [ "$svc" = "$STOPPED" ]; then echo false; else echo true; fi ;;
        *RestartCount*) echo 0 ;;
        *Memory*) echo "$MEMORY" ;;
        *) return 4 ;;
    esac
}
"""
            with self.subTest(receiver=receiver):
                env=dict(FIXTURE_IDS=ids,UNHEALTHY='',STOPPED='',MEMORY='134217728')
                self.bash(mock+actual,env=env)
                self.bash(mock+actual,env=dict(env,STOPPED='caddy'),success=False)
                self.bash(mock+actual,env=dict(env,UNHEALTHY='receiver' if receiver else 'backend'),success=False)
                if receiver:
                    self.bash(mock+actual,env=dict(env,MEMORY='0'),success=False)

    def test_givenDiscoveryDocument_whenOidcVerified_thenS256IsRequiredAndPlainAllowed(self):
        mock = r"""curl() { printf '{"issuer":"https://%s/realms/hookrelay","code_challenge_methods_supported":%s}' "$ISSUER_HOST" "$METHODS"; }"""
        env = dict(ISSUER_HOST='auth.staging.hook-relay.dev', METHODS='["plain","S256"]')
        self.bash(mock+'\nverify_oidc_discovery', env=env)
        self.bash(mock+'\nverify_oidc_discovery', env=dict(env,METHODS='["plain"]'), success=False)
        self.bash(mock+'\nverify_oidc_discovery', env=dict(env,ISSUER_HOST='wrong.invalid'), success=False)

    def test_givenDashboardClientPkce_whenVerified_thenOnlyExactlyS256IsAccepted(self):
        self.bash('remote_script() { cat >/dev/null; echo S256; }; verify_dashboard_pkce')
        self.bash('remote_script() { cat >/dev/null; echo plain; }; verify_dashboard_pkce', success=False)
        self.bash('remote_script() { cat >/dev/null; printf "S256\\nS256\\n"; }; verify_dashboard_pkce', success=False)

    # ==================== REMOTE SCRIPT TRANSPORT TESTS ====================

    def test_givenCommandReadingStdin_whenRemoteScriptRuns_thenLaterCommandsStillRun(self):
        script = 'set -euo pipefail\necho BEFORE\ndrain\necho AFTER_DRAIN\n'
        # Red: through the former `bash -s` transport the draining command swallows the rest of the
        # script, and bash exits 0 at EOF without running the remaining commands.
        old = self.bash(f"ssh hr-staging 'sudo -n bash -s' <<'REMOTE'\n{script}REMOTE\n")
        self.assertIn('BEFORE', old.stdout)
        self.assertNotIn('AFTER_DRAIN', old.stdout)
        # Green: remote_script runs the fully read script with /dev/null as its standard input.
        new = self.bash(f"remote_script hr-staging <<'REMOTE'\n{script}REMOTE\n")
        self.assertIn('drained', new.stdout)
        self.assertIn('AFTER_DRAIN', new.stdout)
        self.assertNotIn('hookrelay-remote-done-', new.stdout)

    def test_givenTruncatedTransfer_whenRemoteScriptRuns_thenNothingRunsAndItFailsClosed(self):
        r = self.bash("remote_script hr-staging <<'REMOTE'\necho STARTED\nREMOTE\n", success=False,
                      env=dict(FAKE_SSH_TRUNCATE='1'))
        self.assertNotIn('STARTED', r.stdout)
        self.assertIn('incomplete script; not run', r.stderr)
        self.assertEqual(r.returncode, 98)

    def test_givenRemoteExitWithoutToken_whenRemoteScriptRuns_thenOutcomeIsUnknown(self):
        r = self.bash("remote_script hr-staging <<'REMOTE'\necho STARTED\nexit 0\necho NEVER\nREMOTE\n", success=False)
        self.assertIn('STARTED', r.stdout)
        self.assertNotIn('NEVER', r.stdout)
        self.assertIn('ended without its completion token', r.stderr)

    def test_givenOutputWithoutFinalNewline_whenRemoteScriptRuns_thenOutputKeptAndTokenStillAccepted(self):
        r = self.bash("live=$(remote_script hr-staging <<'REMOTE'\nprintf S256\nREMOTE\n)\necho \"[$live]\"\n")
        self.assertIn('[S256]', r.stdout)
        self.assertNotIn('hookrelay-remote-done-', r.stdout)

    def test_givenFailingRemoteScript_whenRemoteScriptRuns_thenReturnsTheRemoteExitStatus(self):
        r = self.bash("status=0\nremote_script hr-staging <<'REMOTE' || status=$?\necho BEFORE\nexit 7\necho AFTER\nREMOTE\necho \"status=$status\"\n")
        self.assertIn('status=7', r.stdout)
        self.assertNotIn('AFTER', r.stdout)

    def test_givenSafeArguments_whenRemoteScriptRuns_thenTheyArriveAsPositionalParameters(self):
        r = self.bash("remote_script hr-staging-receiver v0.3.0 198.51.100.7 <<'REMOTE'\nprintf 'args=%s|%s|%s\\n' \"$1\" \"$2\" \"$(uname -n)\"\nREMOTE\n")
        self.assertIn('args=v0.3.0|198.51.100.7|hr-staging-receiver', r.stdout)

    def test_givenUnsafeArgument_whenRemoteScript_thenRefusedBeforeConnecting(self):
        for arg in ("a b", "x'y", '$(id)', ''):
            with self.subTest(arg=arg):
                r = self.bash(f"remote_script hr-staging {arg!r} <<'REMOTE'\necho RAN\nREMOTE\n", success=False)
                self.assertNotIn('RAN', r.stdout)
                self.assertFalse((self.root / 'ssh.args').exists())

    def test_givenRunnerSource_whenScanned_thenEveryRemoteHeredocUsesRemoteScript(self):
        code = [line for line in SOURCE.splitlines() if not line.lstrip().startswith('#')]
        heredocs = [line for line in code if "<<'REMOTE'" in line]
        self.assertGreaterEqual(len(heredocs), 18)
        for line in heredocs:
            self.assertRegex(line, r"^\s*(\w+=\$\()?remote_script ")
        self.assertFalse([line for line in code if 'bash -s' in line])

    # ==================== SECTION 13 ASSERTION TESTS ====================

    def section13(self, compose=None, files=None, **fixtures):
        """Runs the real §13 remote script locally against fake Docker and host tools."""
        self.bash('remote_script() { cat > "$FAKE_LOG/section13.sh"; }; verify_section13')
        host = Path(tempfile.mkdtemp(dir=self.root))
        defaults = {
            'deploy/bin/deploy.sh': '#!/bin/sh\n[ -z "$FIX_DEPLOY_FAILS" ] || exit 1\necho "deploy: environment, secrets, host firewall and Compose configuration are valid"\n',
            'deploy/bin/host-state.py': '#!/bin/sh\necho "host: ${FIX_HOST_STATE:-unlocked at 2026-12-14T08:00:00Z}"\necho "backup-full: OVERDUE"\n',
            'releases/image-digest.txt': 'ghcr.io/lord-lava/hookrelay@sha256:' + 'c' * 64 + '\n',
            'deploy/postgres-image-digest.txt': 'ghcr.io/lord-lava/hookrelay-postgres@sha256:' + 'c' * 64 + '\n',
            'deploy/keycloak-image-digest.txt': 'ghcr.io/lord-lava/hookrelay-keycloak@sha256:' + 'c' * 64 + '\n',
            'deploy/frontend-image-digest.txt': 'ghcr.io/lord-lava/hookrelay-frontend@sha256:' + 'c' * 64 + '\n',
            'deploy/.env.prod': 'HOOKRELAY_ENVIRONMENT=staging\nHOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data\n',
            'backend/src/main/resources/application.yml': 'hookrelay:\n  delivery:\n    transport:\n      # ssl-bundle: optional bundle\n',
            'backend/src/main/resources/db/migration/V7__early.sql': '',
            'backend/src/main/resources/db/migration/V61__latest.sql': '',
        }
        for name, body in dict(defaults, **(files or {})).items():
            path = host / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body)
            path.chmod(0o755)
        caddy_ports = [{'published': '80', 'target': 80, 'protocol': 'tcp', 'host_ip': '0.0.0.0'},
                       {'published': '443', 'target': 443, 'protocol': 'tcp', 'host_ip': '0.0.0.0'},
                       {'published': '443', 'target': 443, 'protocol': 'udp', 'host_ip': '0.0.0.0'}]
        config = compose or {'services': {'caddy': {'ports': caddy_ports},
                                          'backend': {'environment': {'SPRING_PROFILES_ACTIVE': 'prod'}},
                                          'postgres': {}}}
        env = dict(self.env, FAKE_ROOT=str(host), FIX_COMPOSE_JSON=json.dumps(config), FIX_DEPLOY_FAILS='')
        env.update(fixtures)
        body = (self.root / 'section13.sh').read_text()
        return subprocess.run(['bash', '-c', SECTION13_FAKES + body, 'remote-script', '262fa2f66f80b7d87f049a013078b8dd7308f18c'],
                              env=env, capture_output=True, text=True, timeout=60, stdin=subprocess.DEVNULL)

    SECTION13_CHECKS = ('deploy-check', 'flyway', 'keycloak-realm', 'readiness', 'pg-volume', 'host-unlocked',
                        'no-residue', 'java-tool-options', 'no-ssl-env', 'prom-targets', 'heartbeat-route', 'grafana',
                        'ssl-bundle-config', 'compose-ports', 'compose-profiles', 'spring-profile', 'amtool-heartbeat',
                        'release-pins')

    def test_givenHealthyHost_whenSection13Runs_thenAllEighteenChecksPassInOrder(self):
        r = self.section13()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertEqual(re.findall(r'(?m)^PASS  (\S+) ', r.stdout), list(self.SECTION13_CHECKS), r.stdout)
        self.assertIn('SECTION 13: ALL PASS', r.stdout)
        self.assertIn('V61 (newest in the release: V61)', r.stdout)

    def test_givenOneFailingCheck_whenSection13Runs_thenOtherChecksStillRunAndScriptFails(self):
        r = self.section13(FIX_DEPLOY_FAILS='1')
        self.assertNotEqual(r.returncode, 0)
        self.assertRegex(r.stdout, r'(?m)^FAIL  deploy-check ')
        self.assertEqual(r.stdout.count('PASS  '), 17, r.stdout)
        self.assertIn('SECTION 13: 1 FAILED', r.stdout)

    def test_givenUnreadableBackendEnvironment_whenSection13Runs_thenSslCheckFailsInsteadOfCountingZero(self):
        r = self.section13(FIX_ENV_FAILS='1')
        self.assertRegex(r.stdout, r'(?m)^FAIL  no-ssl-env ')
        self.assertNotEqual(r.returncode, 0)

    def test_givenTruststoreVariable_whenSection13Runs_thenFailsWithCountOnly(self):
        for variable in ('SPRING_SSL_BUNDLE_JKS_X=NEVER_PRINT_ME', 'javax_net_ssl_trustStore=NEVER_PRINT_ME'):
            with self.subTest(variable=variable.split('=')[0]):
                r = self.section13(FIX_EXTRA_ENV=variable + '\n')
                self.assertRegex(r.stdout, r'(?m)^FAIL  no-ssl-env +1 SSL bundle')
                self.assertNotIn('NEVER_PRINT_ME', r.stdout + r.stderr)

    def test_givenRunbookDeviation_whenSection13Runs_thenTheMatchingCheckFails(self):
        ports = [{'published': '80', 'protocol': 'tcp', 'host_ip': '0.0.0.0'},
                 {'published': '443', 'protocol': 'tcp', 'host_ip': '0.0.0.0'},
                 {'published': '443', 'protocol': 'udp', 'host_ip': '0.0.0.0'}]
        cases = {
            'flyway': dict(FIX_FLYWAY='60'),
            'no-residue': dict(FIX_RESIDUE='/run/hookrelay/.unlock.x'),
            'java-tool-options': dict(FIX_JAVA_TOOL_OPTIONS_STATUS='1'),
            'compose-ports': dict(compose={'services': {'caddy': {'ports': ports}, 'backend': {
                'ports': [{'published': '9090', 'protocol': 'tcp'}], 'environment': {'SPRING_PROFILES_ACTIVE': 'prod'}}}}),
            'compose-profiles': dict(FIX_PROFILES='debug\n'),
            'spring-profile': dict(compose={'services': {'caddy': {'ports': ports}, 'backend': {
                'environment': {'SPRING_PROFILES_ACTIVE': 'dev'}}}}),
            'ssl-bundle-config': dict(files={'backend/src/main/resources/application-prod.yml': 'x:\n  ssl-bundle: custom\n'}),
            'keycloak-realm': dict(FIX_REALM_ROWS='0'),
            'readiness': dict(FIX_READINESS='503'),
            'host-unlocked': dict(FIX_HOST_STATE='LOCKED since 2026-12-14T07:00:00Z'),
            'prom-targets': dict(FIX_RABBITMQ_TARGET='down'),
            'heartbeat-route': dict(FIX_HEARTBEAT_RECEIVER='page'),
            'grafana': dict(FIX_GRAFANA_DB='failing'),
            'amtool-heartbeat': dict(FIX_AMTOOL_ALERT='HookRelayBackendDown'),
        }
        for name, fixture in cases.items():
            with self.subTest(check=name):
                r = self.section13(**fixture)
                self.assertNotEqual(r.returncode, 0, r.stdout)
                self.assertRegex(r.stdout, rf'(?m)^FAIL  {re.escape(name)} ')
                self.assertIn('SECTION 13: 1 FAILED', r.stdout)

    def test_givenRestoredVolumeName_whenSection13Runs_thenThePgVolumeIsReadFromTheEnvironmentFile(self):
        env_file = 'HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data-20261214T101500Z\n'
        r = self.section13(files={'deploy/.env.prod': env_file}, FIX_MOUNTED='hookrelay-prod_postgres_data-20261214T101500Z')
        self.assertRegex(r.stdout, r'(?m)^PASS  pg-volume +hookrelay-prod_postgres_data-20261214T101500Z on the data disk, mounted by postgres')

    def test_givenVolumeDeviation_whenSection13Runs_thenPgVolumeFails(self):
        cases = {
            'off the data disk': dict(FIX_MOUNTPOINT='/var/lib/docker/volumes/hookrelay-prod_postgres_data/_data'),
            'not the mounted volume': dict(FIX_MOUNTED='hookrelay-prod_postgres_data-old'),
            'missing name': dict(files={'deploy/.env.prod': 'HOOKRELAY_ENVIRONMENT=staging\n'}),
            'invalid name': dict(files={'deploy/.env.prod': 'HOOKRELAY_PG_VOLUME=../escape\n'}),
            'postgres stopped': dict(FIX_STOPPED='postgres'),
        }
        for name, fixture in cases.items():
            with self.subTest(case=name):
                r = self.section13(**fixture)
                self.assertRegex(r.stdout, r'(?m)^FAIL  pg-volume ')
                self.assertNotEqual(r.returncode, 0)

    def test_givenOtherReleaseOnTheHost_whenSection13Runs_thenReleasePinsFails(self):
        cases = {
            'other checkout': dict(FIX_HEAD='ffffffffffffffffffffffffffffffffffffffff'),
            'dirty checkout': dict(FIX_DIRTY=' M deploy/compose.prod.yml\n'),
            'rolled-back backend': dict(FIX_OTHER_IMAGE='backend'),
            'other frontend': dict(FIX_OTHER_IMAGE='frontend'),
            'keycloak stopped': dict(FIX_STOPPED='keycloak'),
        }
        for name, fixture in cases.items():
            with self.subTest(case=name):
                r = self.section13(**fixture)
                self.assertRegex(r.stdout, r'(?m)^FAIL  release-pins ')
                self.assertNotEqual(r.returncode, 0)

    def recheck_state(self):
        self.checkpoint('03').write_text('2026-12-13T08:00:00Z ATTESTED\n')
        self.checkpoint('13').write_text('2026-12-13T10:00:00Z PASS\n')
        (self.state / 'manifest.json').write_text('{}\n')
        (self.state / 'known_hosts').write_text('hr-staging ssh-ed25519 AAAAfixture\n')
        return {p.name: p.read_text() for p in (self.state / 'checkpoints').iterdir()}

    def test_givenSection13Checkpoint_whenRecheck_thenRunsAssertionsAndKeepsCheckpoints(self):
        before = self.recheck_state()
        r = self.bash('initialise_manifest() { [ "$1" = recheck ]; }; assert_scope() { :; }; verify_section13() { echo SECTION13_RAN; }; recheck_section13')
        self.assertIn('SECTION13_RAN', r.stdout)
        self.assertEqual(before, {p.name: p.read_text() for p in (self.state / 'checkpoints').iterdir()})
        self.assertIn('step=recheck-13 status=PASS', (self.state / 'deploy.log').read_text())

    def test_givenFailingAssertion_whenRecheck_thenLogsFailureAndKeepsCheckpoints(self):
        before = self.recheck_state()
        r = self.bash('initialise_manifest() { :; }; assert_scope() { :; }; verify_section13() { return 1; }; recheck_section13', success=False)
        self.assertIn('no checkpoint was changed', r.stderr)
        self.assertEqual(before, {p.name: p.read_text() for p in (self.state / 'checkpoints').iterdir()})
        self.assertIn('step=recheck-13 status=FAILED', (self.state / 'deploy.log').read_text())

    def test_givenNoSection13Checkpoint_whenRecheck_thenRefusedWithoutRunningAssertions(self):
        self.recheck_state()
        self.checkpoint('13').unlink()
        r = self.bash('initialise_manifest() { :; }; assert_scope() { :; }; verify_section13() { echo SECTION13_RAN; }; recheck_section13', success=False)
        self.assertNotIn('SECTION13_RAN', r.stdout)

    def test_givenRecheckWithExtraArgument_whenMainParses_thenUsageError(self):
        for args in (['--recheck'], ['--recheck', '12'], ['--recheck', '13', 'extra']):
            with self.subTest(args=args):
                r = subprocess.run(['bash', str(SCRIPT), *args], env=self.env, capture_output=True, text=True, timeout=10)
                self.assertEqual(r.returncode, 2, r.stderr)

    def manifest_env(self, **overrides):
        store = self.root / 'store.enc.yaml'
        if not store.exists():
            store.write_text('fixture: ENC[AES256_GCM,data:YWJj,iv:YWJj,tag:YWJj,type:str]\n')
        values = dict(RC='v0.3.0', N1='v0.2.1', HR_RG='hookrelay-staging', HR_STAGING_BACKUP_ACCOUNT='exampleaccount',
                      HR_OPERATOR_IP='192.0.2.10', HR_STAGING_HOST_RECIPIENT='age1' + 'a' * 58,
                      HR_STAGING_DUMPS_RECIPIENT='age1' + 'd' * 58, HR_STAGING_STORE_FILE=str(store),
                      HR_ACME_EMAIL='operator@example.invalid', HR_STAGING_MAINTAINER_RECIPIENT='age1' + 'b' * 58)
        values.update(overrides)
        return values

    MANIFEST_MOCKS = ("SUBSCRIPTION_ID=00000000-0000-0000-0000-000000000000\n"
                      "git() { printf '262fa2f66f80b7d87f049a013078b8dd7308f18c\\trefs/tags/v0.3.0^{}\\n'; }\n")

    def test_givenChangedStoreOrAddress_whenManifestRechecked_thenAcceptedWithoutRewriting(self):
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env())
        manifest = (self.state / 'manifest.json').read_text()
        (self.root / 'store.enc.yaml').write_text('rotated: ENC[AES256_GCM,data:ZGVm,iv:YWJj,tag:YWJj,type:str]\n')
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', success=False, env=self.manifest_env())
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', env=self.manifest_env(HR_OPERATOR_IP='198.51.100.20'))
        self.assertEqual(manifest, (self.state / 'manifest.json').read_text())

    def test_givenOtherChangedInput_whenManifestRechecked_thenRefused(self):
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env())
        for name, value in (('HR_STAGING_BACKUP_ACCOUNT', 'otheraccount'), ('HR_ACME_EMAIL', 'other@example.invalid'),
                            ('HR_STAGING_DUMPS_RECIPIENT', 'age1' + 'e' * 58)):
            with self.subTest(changed=name):
                r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', success=False,
                              env=self.manifest_env(**{name: value}))
                self.assertIn('different inputs', r.stderr)

    def test_givenNoManifest_whenManifestRechecked_thenRefusedAndNothingWritten(self):
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', success=False, env=self.manifest_env())
        self.assertIn('no deployment manifest', r.stderr)
        self.assertFalse((self.state / 'manifest.json').exists())

    def test_givenLogicalChecksumFile_whenParsed_thenAcceptsLfAndRejectsUnsafeNames(self):
        start=SOURCE.index("import re,sys\n"+"stamp=sys.argv[2]; names=[]")
        end=SOURCE.index("\nPYCODE",start)
        code=SOURCE[start:end]
        stamp="20261213T124910Z"
        check=self.root/"checksums"
        names=[f"hookrelay-{stamp}.dump.age",f"keycloak-{stamp}.dump.age",f"hookrelay-{stamp}.manifest.json",f"hookrelay-{stamp}.manifest-after.json"]
        def run(files):
            check.write_text("".join("a"*64+"  "+name+"\n" for name in files))
            return subprocess.run(["python3","-c",code,str(check),stamp],capture_output=True).returncode
        self.assertEqual(0,run(names))
        self.assertNotEqual(0,run(names+[names[0]]))
        self.assertNotEqual(0,run(names+["../outside"]))
        self.assertNotEqual(0,run(names[1:]))

    def test_givenTlsHandshakeNotReady_whenWaitingForHttps_thenRetriesWithoutWriting(self):
        mock = r"""
n=0
curl() {
    [[ "$1" == --disable && " $* " == *" --head "* && " $* " != *" --insecure "* ]] || return 2
    n=$((n+1))
    if [ "$n" -eq 1 ]; then return 35; fi
    return 0
}
sleep() { :; }
wait_for_verified_https receiver.staging.hook-relay.dev
[ "$n" -eq 2 ]
"""
        self.bash(mock)

    def test_givenUntrustedCertificate_whenWaitingForHttps_thenFailsWithoutRetry(self):
        mock = r"""
curl() { echo PROBE; return 60; }
sleep() { echo UNEXPECTED_RETRY; }
wait_for_verified_https receiver.staging.hook-relay.dev
"""
        r = self.bash(mock, success=False)
        self.assertEqual(r.stdout.count('PROBE'), 1)
        self.assertNotIn('UNEXPECTED_RETRY', r.stdout)
        self.assertIn('curl 60', r.stderr)

    def test_givenShutdownChoice_whenVmsStarted_thenAutoShutdownChangesOnlyOnDisable(self):
        mock=r"""
az() {
    case "$1 $2" in
        "vm get-instance-view") echo "VM running" ;;
        "vm list"|"monitor metrics") : ;;
        "vm show") if [[ "$*" == *hardwareProfile.vmSize* ]]; then
            if [[ "$*" == *hr-staging-receiver* ]]; then echo Standard_B2ts_v2; else echo Standard_B2s_v2; fi
        else echo fixture-id; fi ;;
        "vm auto-shutdown") echo CHANGED ;;
        *) echo "unexpected az: $*" >&2; return 1 ;;
    esac
}
"""
        keep=self.bash(mock+'start_vms <<< $\'YES\\nKEEP\'')
        self.assertNotIn('CHANGED',keep.stdout)
        disable=self.bash(mock+'start_vms <<< $\'YES\\nDISABLE\'')
        self.assertEqual(2,disable.stdout.count('CHANGED'))

    # ==================== LOCAL DOCKER TESTS ====================

    def test_givenRemoteDockerVariable_whenRunnerSourced_thenRefused(self):
        for name, value in (('DOCKER_HOST', 'tcp://192.0.2.15:2376'), ('DOCKER_CONTEXT', 'remote-builder')):
            with self.subTest(variable=name):
                r = self.bash('echo LOADED', success=False, env={name: value})
                self.assertIn('Refusing remote Docker context', r.stderr)
                self.assertNotIn('LOADED', r.stdout)

    def pg_restore_list(self, *, native_version=None, with_socket=True, success=True):
        tools = Path(tempfile.mkdtemp(dir=self.root))
        (tools / 'docker').write_text('#!/bin/sh\nexit 0\n')
        (tools / 'docker').chmod(0o755)
        if native_version:
            (tools / 'pg_restore').write_text(f'#!/bin/sh\necho "pg_restore (PostgreSQL) {native_version}"\n')
            (tools / 'pg_restore').chmod(0o755)
        sock = tools / 'docker.sock'
        if with_socket:
            with socket.socket(socket.AF_UNIX) as listener:
                listener.bind(str(sock))
        image = 'ghcr.io/lord-lava/hookrelay-postgres@sha256:' + 'a' * 64
        r = self.bash(f'LOCAL_DOCKER_HOST=unix://{sock}; pg_restore_list_command {image}; printf "%s\\n" "${{LIST_DUMP[@]}}"',
                      env=dict(PATH=f'{tools}:/usr/bin:/bin'), success=success)
        return r, tools, sock, image

    def test_givenNoPinnedNativeTool_whenListCommandBuilt_thenDockerIsPinnedToTheLocalSocket(self):
        for version in (None, '17.2'):
            with self.subTest(native=version):
                r, tools, sock, image = self.pg_restore_list(native_version=version)
                self.assertEqual(r.stdout.splitlines(), [str(tools / 'docker'), '--host', f'unix://{sock}', 'run', '--rm', '-i',
                                                         '--network', 'none', '--entrypoint', 'pg_restore', image, '--list'])

    def test_givenPinnedNativeTool_whenListCommandBuilt_thenDockerIsNotUsed(self):
        r, tools, _, _ = self.pg_restore_list(native_version='18.7')
        self.assertEqual(r.stdout.splitlines(), [str(tools / 'pg_restore'), '--list'])

    def test_givenNoLocalDockerSocket_whenListCommandBuilt_thenRefused(self):
        r, _, _, _ = self.pg_restore_list(with_socket=False, success=False)
        self.assertIn('local Docker socket', r.stderr)

    # ==================== DRILL POLICY TESTS ====================

    MARKER = 'drill-20261213120000-0a1b2c3d'
    RWDL = 'hookrelay-backup-rw|rwdl|2027-03-09T09:12:20Z'

    DRILL_MOCKS = r"""
assert_storage_scope() { :; }
confirm() { :; }
sleep() { :; }
remote_script() { cat >/dev/null; if [ "$#" -gt 1 ]; then return "${FAKE_DRILL_STATUS:-0}"; fi; return "${FAKE_REMOTE_STATUS:-0}"; }
policy_entries() {
    if [ -e "$FAKE_LOG/deleted" ]; then printf '%s\n' "$FIX_AFTER"; return; fi
    if [ -n "${FIX_POLICIES:-}" ]; then printf '%s\n' "$FIX_POLICIES"; return; fi
    if [ -e "$FAKE_LOG/created" ]; then
        printf '%s|rl|%s\n' "$(cat "$STATE_DIR/drill-policy-name")" "$(python3 -I -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(hours=12)).strftime("%Y-%m-%dT%H:%M:%SZ"))')"
    fi
    printf '%s\n' "$FIX_AFTER"
}
az() {
    case "$*" in
        *"policy create"*) touch "$FAKE_LOG/created" ;;
        *generate-sas*) printf '%s\n' "$FAKE_SAS" ;;
        *"policy delete"*) printf '%s\n' "$*" >> "$FAKE_LOG/deleted" ;;
        *) echo "unexpected az: $*" >&2; return 1 ;;
    esac
}
ssh() { cat > "$FAKE_LOG/sas-stdin"; }
"""

    def deleted(self):
        path = self.root / 'deleted'
        return path.read_text() if path.exists() else ''

    def revoke(self, policies, *, marker=MARKER, success, **env):
        (self.state / 'drill-policy-name').write_text(marker + '\n')
        (self.state / 'known_hosts').write_text('hr-staging ssh-ed25519 AAAAfixture\n')
        return self.bash(self.DRILL_MOCKS + 'revoke_interrupted_drill', success=success,
                         env=dict(FIX_POLICIES='\n'.join(policies), FIX_AFTER=self.RWDL, **env))

    def test_givenOwnedRlAndOneRwdl_whenRevokeDrill_thenDeletesOnlyTheOwnedPolicy(self):
        self.revoke([f'{self.MARKER}|rl|2026-12-14T00:00:00Z', self.RWDL], success=True)
        self.assertEqual(self.deleted().count('policy delete'), 1)
        self.assertIn(f'--name {self.MARKER} ', self.deleted() + ' ')
        self.assertNotIn('hookrelay-backup-rw', self.deleted())
        self.assertFalse((self.state / 'drill-policy-name').exists())
        self.assertIn('step=revoke-drill status=PASS', (self.state / 'deploy.log').read_text())

    def test_givenUnexpectedPolicies_whenRevokeDrill_thenRefusesAndNeverDeletes(self):
        owned = f'{self.MARKER}|rl|2026-12-14T00:00:00Z'
        cases = {
            'no owned rl policy, other policy': [self.RWDL, 'other|r|2026-12-20T00:00:00Z'],
            'two rwdl policies': [owned, self.RWDL, 'second-rw|rwdl|2027-01-01T00:00:00Z'],
            'unknown policy': [owned, self.RWDL, 'other|r|2026-12-20T00:00:00Z'],
            'foreign rl policy': ['drill-20261201000000-ffffffff|rl|2026-12-02T00:00:00Z', self.RWDL],
            'owned name with rwdl': [f'{self.MARKER}|rwdl|2027-03-09T00:00:00Z', 'other|rl|2026-12-20T00:00:00Z'],
        }
        for name, policies in cases.items():
            with self.subTest(case=name):
                (self.root / 'deleted').unlink(missing_ok=True)
                r = self.revoke(policies, success=False)
                self.assertEqual(self.deleted(), '')
                self.assertTrue((self.state / 'drill-policy-name').exists())
                self.assertIn('refusing deletion', r.stderr)

    def test_givenOnlyTheRwdlPolicyLeft_whenRevokeDrill_thenNothingIsDeletedAndMarkerCleared(self):
        # The create never took effect, or the delete did and the run stopped before clearing the marker.
        r = self.revoke([self.RWDL], success=True)
        self.assertEqual(self.deleted(), '')
        self.assertFalse((self.state / 'drill-policy-name').exists())
        self.assertIn('nothing was deleted', r.stdout)
        self.assertIn('step=revoke-drill status=PASS detail=already-absent', (self.state / 'deploy.log').read_text())
        r = self.revoke([self.RWDL], success=False, FAKE_REMOTE_STATUS='1')
        self.assertTrue((self.state / 'drill-policy-name').exists())

    def test_givenActiveDrillOrForeignMarker_whenRevokeDrill_thenRefusesBeforeAnyDeletion(self):
        owned = [f'{self.MARKER}|rl|2026-12-14T00:00:00Z', self.RWDL]
        self.revoke(owned, success=False, FAKE_REMOTE_STATUS='1')
        self.assertEqual(self.deleted(), '')
        r = self.revoke(owned, marker='hookrelay-backup-rw', success=False)
        self.assertIn('does not name a drill policy', r.stderr)
        self.assertEqual(self.deleted(), '')
        self.assertTrue((self.state / 'drill-policy-name').exists())

    def test_givenNoMarker_whenRevokeDrill_thenNothingToRevoke(self):
        r = self.bash(self.DRILL_MOCKS + 'revoke_interrupted_drill', success=False)
        self.assertIn('nothing to revoke', r.stderr)
        self.assertEqual(self.deleted(), '')

    SAS = 'sv=2026-02-06&si=drill&sr=c&spr=https&sig=NEVERPRINTSAS%2Bfixture'

    def drill(self, status, *, success):
        return self.bash(self.DRILL_MOCKS + 'restore_drill', success=success,
                         env=dict(FIX_AFTER=self.RWDL, FAKE_SAS=self.SAS, FAKE_DRILL_STATUS=str(status)))

    def test_givenSuccessfulDrill_whenRestoreDrill_thenSasOnlyReachesTheHostAndPolicyIsRevoked(self):
        r = self.drill(0, success=True)
        self.assertEqual((self.root / 'sas-stdin').read_text().strip(), self.SAS)
        for text in (r.stdout, r.stderr, (self.state / 'deploy.log').read_text()):
            self.assertNotIn('NEVERPRINTSAS', text)
        self.assertEqual(self.deleted().count('policy delete'), 1)
        self.assertNotIn('hookrelay-backup-rw', self.deleted())
        self.assertFalse((self.state / 'drill-policy-name').exists())

    def test_givenDefiniteDrillFailure_whenRestoreDrill_thenPolicyIsRevokedAndStageFails(self):
        for status in (1, 3, 98):
            with self.subTest(exit=status):
                for name in ('deleted', 'created'):
                    (self.root / name).unlink(missing_ok=True)
                r = self.drill(status, success=False)
                self.assertIn('its read/list policy was revoked', r.stderr)
                self.assertEqual(self.deleted().count('policy delete'), 1)
                self.assertFalse((self.state / 'drill-policy-name').exists())
                self.assertNotIn('NEVERPRINTSAS', r.stdout + r.stderr)

    def test_givenHostOrBootGuardStop_whenRestoreDrill_thenPolicyAndMarkerAreKeptForRecovery(self):
        for status in (96, 97):
            with self.subTest(exit=status):
                for name in ('deleted', 'created'):
                    (self.root / name).unlink(missing_ok=True)
                (self.state / 'drill-policy-name').unlink(missing_ok=True)
                r = self.drill(status, success=False)
                self.assertIn('did not start', r.stderr)
                self.assertEqual(self.deleted(), '')
                self.assertTrue((self.state / 'drill-policy-name').exists())

    def test_givenUncertainDrillOutcome_whenRestoreDrill_thenPolicyAndMarkerAreKept(self):
        for status in (255, 124, 130):
            with self.subTest(exit=status):
                for name in ('deleted', 'created'):
                    (self.root / name).unlink(missing_ok=True)
                (self.state / 'drill-policy-name').unlink(missing_ok=True)
                r = self.drill(status, success=False)
                self.assertIn('outcome is unknown', r.stderr)
                self.assertEqual(self.deleted(), '')
                self.assertTrue((self.state / 'drill-policy-name').exists())
                self.assertIn('--revoke-drill', r.stderr)

    # ==================== SSH AND TIMEOUT TESTS ====================

    RECORD_TIMEOUT = 'timeout() { printf "%s\\n" "$@" > "$FAKE_LOG/timeout.args"; shift 2; "$@"; }\n'

    def test_givenBootGuard_whenSsh_thenOptionsPinTrustAndCommandAssertsHostAndBoot(self):
        app, receiver = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'
        (self.state / 'boot-ids').write_text(f'{app} {receiver}\n')
        for host, name, boot in (('hr-staging', 'api.staging.hook-relay.dev', app),
                                 ('hr-staging-receiver', 'receiver.staging.hook-relay.dev', receiver)):
            with self.subTest(host=host):
                self.bash(self.RECORD_TIMEOUT + f'BOOT_GUARD=1; ssh -n {host} true', env=dict(FAKE_SSH_RECORD_ONLY='1'))
                self.assertEqual((self.root / 'timeout.args').read_text().splitlines()[:2], ['--foreground', '3h'])
                args = (self.root / 'ssh.args').read_text().splitlines()
                self.assertEqual(args[0], '-n')
                options = {args[i + 1] for i, a in enumerate(args[:-2]) if a == '-o'}
                for option in (f'HostName={name}', 'StrictHostKeyChecking=yes', f'UserKnownHostsFile={self.state}/known_hosts',
                               'GlobalKnownHostsFile=/dev/null', f'HostKeyAlias={host}', 'HostKeyAlgorithms=ssh-ed25519',
                               'BatchMode=yes', 'ProxyCommand=none', 'ProxyJump=none', 'ControlPath=none',
                               'ForwardAgent=no', 'ClearAllForwardings=yes', 'RequestTTY=no', 'PermitLocalCommand=no',
                               'IdentitiesOnly=yes', 'User=deploy', 'Port=22'):
                    self.assertIn(option, options)
                self.assertEqual(args[-2], host)
                self.assertEqual(args[-1], f'set -o pipefail; test "$(uname -n)" = \'{host}\' || exit 96; '
                                           f'test "$(cat /proc/sys/kernel/random/boot_id)" = \'{boot}\' || exit 97; true')

    def test_givenNoStdinFlag_whenSsh_thenRemoteCommandReadsNothing(self):
        kept = self.bash("printf 'typed-ahead\\n' | ssh hr-staging cat")
        self.assertIn('typed-ahead', kept.stdout)
        dropped = self.bash("printf 'typed-ahead\\n' | ssh -n hr-staging cat")
        self.assertNotIn('typed-ahead', dropped.stdout)

    def test_givenWrongHostname_whenSsh_thenGuardStopsTheCommand(self):
        r = self.bash('ssh -n hr-staging "echo RAN"', success=False, env=dict(FAKE_UNAME_OVERRIDE='1'))
        self.assertNotIn('RAN', r.stdout)

    def test_givenLongRemoteCall_whenInterrupted_thenCtrlCStopsItPromptly(self):
        # The terminal sends SIGINT to its foreground process group, as killpg does here.
        proc = subprocess.Popen(['bash', '-c', 'source "$1"\nssh -n hr-staging true', 'test', str(SCRIPT)],
                                env=dict(self.env, FAKE_SSH_SLEEP='60'), start_new_session=True,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        self.addCleanup(lambda: proc.poll() is not None or os.killpg(proc.pid, signal.SIGKILL))
        deadline = time.monotonic() + 10
        while not (self.root / 'ssh.args').exists():
            self.assertLess(time.monotonic(), deadline, 'the fake SSH never started')
            time.sleep(0.05)
        interrupted = time.monotonic()
        os.killpg(proc.pid, signal.SIGINT)
        proc.communicate(timeout=20)
        self.assertLess(time.monotonic() - interrupted, 10)
        self.assertEqual(proc.returncode, 130)

    def test_givenBoundedCloudTools_whenCalled_thenForegroundTimeoutAndNoTerminalInput(self):
        for tool in ('az', 'gh', 'cosign'):
            with self.subTest(tool=tool):
                self.bash('SUBSCRIPTION_ID=00000000-0000-0000-0000-000000000000\n'
                          'timeout() { printf "%s\\n" "$@" > "$FAKE_LOG/timeout.args"; cat > "$FAKE_LOG/stdin"; }\n'
                          f"printf 'typed-ahead\\n' | {tool} version")
                self.assertEqual((self.root / 'timeout.args').read_text().splitlines()[0], '--foreground')
                self.assertEqual((self.root / 'stdin').read_text(), '')

    def test_givenRunnerSource_whenScanned_thenEveryTimeoutRunsInTheForeground(self):
        code = [line for line in SOURCE.splitlines() if not line.lstrip().startswith('#')]
        calls = [line for line in code if re.search(r'(?<![-\w])timeout\s+[-\d]', line)]
        self.assertGreaterEqual(len(calls), 9)
        for line in calls:
            self.assertRegex(line, r'(?<![-\w])timeout --foreground ')

    # ==================== RECEIVER AND KEYCLOAK CHECK TESTS ====================

    def ledger_check(self, entries, smoke='0123456789abcdef'):
        start = SOURCE.index('import base64,json,sys\nsmoke,ledger=sys.argv[1:]')
        code = SOURCE[start:SOURCE.index('\nPYCODE', start)]
        ledger = self.root / 'requests.jsonl'
        ledger.write_text(''.join(json.dumps(e) + '\n' for e in entries))
        return subprocess.run(['python3', '-I', '-c', code, smoke, str(ledger)], capture_output=True, text=True)

    @staticmethod
    def smoke_entry(route, smoke='0123456789abcdef', body='e30='):
        return {'path': f'/hook/{route}?smoke={smoke}', 'headers': {}, 'body_b64': body, 'received_at': '2026-12-13T10:00:00Z'}

    def test_givenThisRunsSmokeRequests_whenLedgerChecked_thenOnlyThoseCount(self):
        noise = [{'path': '/hook/ok', 'headers': {}, 'body_b64': 'e30=', 'received_at': 'x'},
                 self.smoke_entry('ok', smoke='ffffffffffffffff'), self.smoke_entry('gone', smoke='ffffffffffffffff')]
        ours = [self.smoke_entry(route) for route in ('ok', 'gone', 'http503')]
        self.assertEqual(0, self.ledger_check(noise + ours + noise).returncode)

    def test_givenMissingDuplicateOrAlteredSmokeRequest_whenLedgerChecked_thenFails(self):
        ours = [self.smoke_entry(route) for route in ('ok', 'gone', 'http503')]
        cases = {
            'missing': ours[:2],
            'duplicate': ours + [self.smoke_entry('gone')],
            'other run only': [self.smoke_entry(route, smoke='ffffffffffffffff') for route in ('ok', 'gone', 'http503')],
            'altered body': ours[:2] + [self.smoke_entry('http503', body='eyJ4IjoxfQ==')],
        }
        for name, entries in cases.items():
            with self.subTest(case=name):
                self.assertNotEqual(0, self.ledger_check(entries).returncode)

    def test_givenReceiverSmoke_whenDeployReceiver_thenAllRequestsAndTheLedgerCheckShareOneMarker(self):
        mocks = r"""
make_receiver_env() { :; }
scp() { :; }
wait_for_verified_https() { :; }
remote_script() { cat >/dev/null; printf '%s\n' "$*" >> "$FAKE_LOG/remote.calls"; }
curl() {
    local url=${*: -1}
    printf '%s\n' "$url" >> "$FAKE_LOG/curl.urls"
    case "$url" in
        */hook/ok\?smoke=*) echo '200 0' ;;
        */hook/gone\?smoke=*) echo 410 ;;
        */hook/http503\?smoke=*) echo 503 ;;
        *) echo 000 ;;
    esac
}
"""
        self.bash(mocks + 'deploy_receiver')
        urls = (self.root / 'curl.urls').read_text().splitlines()
        markers = {re.fullmatch(r'https://receiver\.staging\.hook-relay\.dev/hook/(?:ok|gone|http503)\?smoke=([0-9a-f]{16})', u)[1] for u in urls}
        self.assertEqual(len(urls), 3)
        self.assertEqual(len(markers), 1)
        self.assertIn(f'hr-staging-receiver {markers.pop()}', (self.root / 'remote.calls').read_text().splitlines())

    def keycloak_check(self, rows):
        self.bash('remote_script() { cat > "$FAKE_LOG/keycloak.sh"; }; verify_keycloak_accounts')
        host = self.root / 'kc-host'
        (host / 'deploy').mkdir(parents=True, exist_ok=True)
        (host / 'deploy/.env.prod').write_text('KEYCLOAK_SMTP_ENABLED=false\nACME_EMAIL=operator+acme@example.invalid\n')
        prelude = ('cd() { builtin cd "$FAKE_ROOT"; }\n'
                   'docker() { printf "%s\\n" "$@" > "$FAKE_LOG/psql.args"; cat > "$FAKE_LOG/psql.sql"; printf "%b\\n" "$FIX_ROWS"; }\n')
        return subprocess.run(['bash', '-c', prelude + (self.root / 'keycloak.sh').read_text()], capture_output=True, text=True,
                              env=dict(self.env, FAKE_ROOT=str(host), FIX_ROWS=rows), stdin=subprocess.DEVNULL, timeout=30)

    def test_givenVerifiedAliasesWithoutRequiredAction_whenKeycloakChecked_thenPasses(self):
        r = self.keycloak_check('2\\n0\\n0\\n0')
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        args = (self.root / 'psql.args').read_text().splitlines()
        self.assertIn('owner=operator+hookrelay-gd-owner@example.invalid', args)
        self.assertIn('member=operator+hookrelay-gd-member@example.invalid', args)
        self.assertIn('user_required_action', (self.root / 'psql.sql').read_text())

    def test_givenPendingRequiredActionOrOtherDeviation_whenKeycloakChecked_thenFails(self):
        for rows in ('2\\n0\\n0\\n1', '1\\n0\\n0\\n0', '2\\n1\\n0\\n0', '2\\n0\\n1\\n0', '2\\n0\\n0'):
            with self.subTest(rows=rows):
                r = self.keycloak_check(rows)
                self.assertNotEqual(r.returncode, 0)
                self.assertIn('required-action check failed', r.stderr)

    # ==================== ATTESTATION AND PROCESS TESTS ====================

    def test_givenUnknownOrMissingLabel_whenManualStageAttested_thenRefusedWithoutCheckpoint(self):
        for label in ('Some Operator', 'operator@example.invalid', 'delegated', ''):
            with self.subTest(label=label):
                r = self.bash(f"ok() {{ :; }}; printf '%s\\n' {label!r} {label!r} {label!r} | run_step 15 test ok", success=False)
                self.assertIn('attestation label', r.stderr)
                self.assertFalse(self.checkpoint('15').exists())
        self.bash('ok() { :; }; run_step 20 test ok < /dev/null', success=False)
        self.assertFalse(self.checkpoint('20').exists())

    def test_givenCheckpointFormats_whenIsDone_thenOnlyKnownLabelsAndLegacyAttestationAccepted(self):
        accepted = {'15': ('2026-12-13T08:00:00Z ATTESTED', '2026-12-13T08:00:00Z ATTESTED by=maintainer',
                           '2026-12-13T08:00:00Z ATTESTED by=delegated:assistant'),
                    '13': ('2026-12-13T08:00:00Z PASS',)}
        refused = {'15': ('2026-12-13T08:00:00Z ATTESTED by=someone', '2026-12-13T08:00:00Z PASS',
                          '2026-12-13T08:00:00Z ATTESTED by=maintainer extra'),
                   '13': ('2026-12-13T08:00:00Z ATTESTED by=maintainer', '2026-12-13T08:00:00Z ATTESTED')}
        for id, values in accepted.items():
            for value in values:
                with self.subTest(id=id, value=value):
                    self.checkpoint(id).write_text(value + '\n')
                    self.bash(f'is_done {id}')
        for id, values in refused.items():
            for value in values:
                with self.subTest(id=id, value=value):
                    self.checkpoint(id).write_text(value + '\n')
                    self.bash(f'is_done {id}', success=False)

    def test_givenRunnerSource_whenScanned_thenEmbeddedPythonIsIsolatedAndNoExportMasksAFailure(self):
        code = [line for line in SOURCE.splitlines() if not line.lstrip().startswith('#')]
        embedded = [line for line in code if re.search(r'python3 (-c|-)(\s|$)', line)]
        self.assertEqual(embedded, [])
        self.assertGreaterEqual(sum('python3 -I ' in line for line in code), 25)
        self.assertEqual([line for line in code if re.search(r'\bexport\s+\w+=\$\(', line)], [])

    def operator_ip_state(self):
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env())
        self.checkpoint('08').write_text('2026-12-13T08:00:00Z PASS\n')
        (self.state / 'known_hosts').write_text('hr-staging ssh-ed25519 AAAAfixture\n')
        return json.loads((self.state / 'manifest.json').read_text())

    OPERATOR_IP_MOCKS = MANIFEST_MOCKS + ('assert_scope() { :; }\n'
                                          'ssh() { printf "%s\\n" "$*" >> "$FAKE_LOG/ssh.calls"; }\n'
                                          'remote_script() { cat >/dev/null; printf "%s\\n" "$*" >> "$FAKE_LOG/remote.calls"; return "${FAKE_REMOTE_STATUS:-0}"; }\n')

    def test_givenHostAllowlistMatchesNewAddress_whenUpdateOperatorIp_thenOnlyTheAddressChanges(self):
        before = self.operator_ip_state()
        self.bash(self.OPERATOR_IP_MOCKS + 'update_operator_ip', env=self.manifest_env(HR_OPERATOR_IP='198.51.100.20'))
        after = json.loads((self.state / 'manifest.json').read_text())
        self.assertEqual(after, dict(before, operator_ip='198.51.100.20'))
        self.assertIn('hr-staging 198.51.100.20', (self.root / 'remote.calls').read_text())
        self.assertIn('-n hr-staging-receiver true', (self.root / 'ssh.calls').read_text())
        self.assertIn('step=update-operator-ip status=PASS', (self.state / 'deploy.log').read_text())
        self.assertNotIn('198.51.100.20', (self.state / 'deploy.log').read_text())

    def test_givenHostAllowlistMismatch_whenUpdateOperatorIp_thenManifestUnchanged(self):
        self.operator_ip_state()
        manifest = (self.state / 'manifest.json').read_text()
        self.bash(self.OPERATOR_IP_MOCKS + 'update_operator_ip', success=False,
                  env=dict(self.manifest_env(HR_OPERATOR_IP='198.51.100.20'), FAKE_REMOTE_STATUS='1'))
        self.assertEqual(manifest, (self.state / 'manifest.json').read_text())

    def test_givenOtherChangedInputOrSameAddress_whenUpdateOperatorIp_thenRefusedBeforeTheHostCheck(self):
        self.operator_ip_state()
        manifest = (self.state / 'manifest.json').read_text()
        for name, env in (('other input', self.manifest_env(HR_OPERATOR_IP='198.51.100.20', HR_STAGING_BACKUP_ACCOUNT='otheraccount')),
                          ('same address', self.manifest_env())):
            with self.subTest(case=name):
                self.bash(self.OPERATOR_IP_MOCKS + 'update_operator_ip', success=False, env=env)
                self.assertFalse((self.root / 'remote.calls').exists())
                self.assertEqual(manifest, (self.state / 'manifest.json').read_text())

    def test_givenNoFirewallCheckpoint_whenUpdateOperatorIp_thenRefused(self):
        self.operator_ip_state()
        self.checkpoint('08').unlink()
        r = self.bash(self.OPERATOR_IP_MOCKS + 'update_operator_ip', success=False, env=self.manifest_env(HR_OPERATOR_IP='198.51.100.20'))
        self.assertIn('§8', r.stderr)

    # ==================== INPUT AND SCOPE REFUSAL TESTS ====================

    def valid_inputs(self, **overrides):
        values = self.manifest_env(HR_STAGING_HOST_AGEKEY=str(self.root / 'host.agekey'),
                                   HR_STAGING_DUMPS_AGEKEY=str(self.root / 'dumps.agekey'))
        values.update(overrides)
        return values

    def test_givenWrongInput_whenRequireEnv_thenRefusedWithItsReason(self):
        cases = {
            'resource group': (dict(HR_RG='hookrelay-beta'), 'HR_RG must be exactly hookrelay-staging'),
            'release': (dict(RC='v0.3.1'), 'pinned to v0.3.0'),
            'unset variable': (dict(HR_ACME_EMAIL=''), 'required environment variable is unset: HR_ACME_EMAIL'),
            'backup account': (dict(HR_STAGING_BACKUP_ACCOUNT='Bad_Account'), 'backup account name is invalid'),
            'host recipient': (dict(HR_STAGING_HOST_RECIPIENT='age1short'), 'host recipient is not a classic X25519'),
            'dump recipient': (dict(HR_STAGING_DUMPS_RECIPIENT='age1pq1' + 'q' * 1952), 'dump recipient is not a classic X25519'),
            'maintainer recipient': (dict(HR_STAGING_MAINTAINER_RECIPIENT='age1pq1' + 'q' * 10), 'maintainer recipient must be'),
            'shared recipient': (dict(HR_STAGING_DUMPS_RECIPIENT='age1' + 'a' * 58), 'recipients must be distinct'),
            'acme email': (dict(HR_ACME_EMAIL='not-an-address'), 'invalid ACME email'),
            'documentation address': (dict(HR_OPERATOR_IP='192.0.2.10'), 'public IPv4 address allowlisted'),
            'IPv6 address': (dict(HR_OPERATOR_IP='2001:db8::10'), 'public IPv4 address allowlisted'),
            'not an address': (dict(HR_OPERATOR_IP='staging-laptop'), 'must be an IPv4 address'),
        }
        for name, (overrides, reason) in cases.items():
            with self.subTest(case=name):
                r = self.bash('require_env', success=False, env=self.valid_inputs(**overrides))
                self.assertIn(reason, r.stderr)
                self.assertFalse((self.root / '.hookrelay-staging-deploy.lock').exists())

    def test_givenIdentityNotMatchingItsRecipient_whenVerified_thenRefused(self):
        (self.fakes / 'age-keygen').write_text('#!/usr/bin/env bash\n[ "$1" = -y ] && exec cat "$2"\n')
        (self.fakes / 'age-keygen').chmod(0o755)
        inputs = self.valid_inputs()
        # The fake derives the "recipient" by reading the fixture file; no key material is involved.
        (self.root / 'host.agekey').write_text(inputs['HR_STAGING_HOST_RECIPIENT'] + '\n')
        (self.root / 'dumps.agekey').write_text(inputs['HR_STAGING_DUMPS_RECIPIENT'] + '\n')
        self.bash('verify_local_identities', env=inputs)
        (self.root / 'host.agekey').write_text('age1' + 'z' * 58 + '\n')
        r = self.bash('verify_local_identities', success=False, env=inputs)
        self.assertIn('staging host identity does not match', r.stderr)
        (self.root / 'host.agekey').write_text(inputs['HR_STAGING_HOST_RECIPIENT'] + '\n')
        (self.root / 'dumps.agekey').write_text('age1' + 'z' * 58 + '\n')
        r = self.bash('verify_local_identities', success=False, env=inputs)
        self.assertIn('staging dump identity does not match', r.stderr)

    SCOPE_MOCKS = r"""
assert_storage_scope() { :; }
az() {
    case "$*" in
        *"account show"*state*) echo Enabled ;;
        *"account show"*name*) echo "${FIX_SUBSCRIPTION:-Azure for Students}" ;;
        *"vm show"*vmSize*) if [[ "$*" == *hr-staging-receiver* ]]; then echo Standard_B2ts_v2; else echo "${FIX_APP_SIZE:-Standard_B2s_v2}"; fi ;;
        *"vm show"*vmId*) if [[ "$*" == *hr-staging-receiver* ]]; then echo 22222222-2222-2222-2222-222222222222; else echo "${FIX_APP_VM_ID:-11111111-1111-1111-1111-111111111111}"; fi ;;
        *) echo "unexpected az: $*" >&2; return 1 ;;
    esac
}
"""

    def test_givenRecordedVmIdentities_whenScopeAsserted_thenAReplacedVmIsRefused(self):
        self.bash(self.SCOPE_MOCKS + 'assert_scope')
        bindings = (self.state / 'azure-vm-ids').read_text()
        self.assertEqual(bindings, 'hr-staging 11111111-1111-1111-1111-111111111111\nhr-staging-receiver 22222222-2222-2222-2222-222222222222\n')
        self.bash(self.SCOPE_MOCKS + 'assert_scope')
        r = self.bash(self.SCOPE_MOCKS + 'assert_scope', success=False, env=dict(FIX_APP_VM_ID='33333333-3333-3333-3333-333333333333'))
        self.assertIn('Azure VM identity changed', r.stderr)
        self.assertEqual(bindings, (self.state / 'azure-vm-ids').read_text())

    def test_givenWrongSubscriptionSizeOrMissingBinding_whenScopeAsserted_thenRefused(self):
        self.bash(self.SCOPE_MOCKS + 'assert_scope', success=False, env=dict(FIX_SUBSCRIPTION='Pay-As-You-Go'))
        self.bash(self.SCOPE_MOCKS + 'assert_scope', success=False, env=dict(FIX_APP_SIZE='Standard_B4s_v2'))
        self.checkpoint('03').write_text('2026-12-13T08:00:00Z ATTESTED by=maintainer\n')
        r = self.bash(self.SCOPE_MOCKS + 'assert_scope', success=False)
        self.assertIn('missing Azure VM identity binding', r.stderr)
        self.assertFalse((self.state / 'azure-vm-ids').exists())

    def test_givenChangedInput_whenManifestInitialised_thenDeploymentStateIsNotReused(self):
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env())
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env())
        for name, value in (('HR_OPERATOR_IP', '198.51.100.20'), ('HR_STAGING_BACKUP_ACCOUNT', 'otheraccount')):
            with self.subTest(changed=name):
                r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', success=False, env=self.manifest_env(**{name: value}))
                self.assertIn('different inputs', r.stderr)
        r = self.bash("SUBSCRIPTION_ID=x\ngit() { printf 'ffffffffffffffffffffffffffffffffffffffff\\trefs/tags/v0.3.0^{}\\n'; }\ninitialise_manifest",
                      success=False, env=self.manifest_env())
        self.assertIn('expected 262fa2f66f80b7d87f049a013078b8dd7308f18c', r.stderr)

    # ==================== ENVIRONMENT FILE AND STORE POLICY TESTS ====================

    def staging_env(self, mutate=None):
        # git -C <repo> show v0.3.0:<path> answers from a tree that holds the v0.3.0 example only
        tag_tree = self.root / 'tag-v0.3.0'
        (tag_tree / 'deploy').mkdir(parents=True, exist_ok=True)
        (tag_tree / 'deploy' / '.env.prod.example').write_text(''.join(f'{key}=\n' for key in V030_EXAMPLE_KEYS))
        (self.fakes / 'git').write_text('#!/usr/bin/env bash\n'
                                        f'[ "$1" = -C ] && [ "$3" = show ] && [ "${{4%%:*}}" = v0.3.0 ] && exec cat "{tag_tree}/${{4#*:}}"\n'
                                        'exit 64\n')
        (self.fakes / 'git').chmod(0o755)
        release = self.root / 'release-v0.3.0'
        release.mkdir(exist_ok=True)
        for name, repo in (('image-digest.txt', 'hookrelay'), ('postgres-image-digest.txt', 'hookrelay-postgres'),
                           ('frontend-image-digest.txt', 'hookrelay-frontend'), ('keycloak-image-digest.txt', 'hookrelay-keycloak')):
            (release / name).write_text(f'ghcr.io/lord-lava/{repo}@sha256:' + 'b' * 64 + '\n')
        env = self.manifest_env()
        self.bash('make_env_file', env=env)
        if mutate:
            path = self.state / 'staging.env'
            path.write_text(mutate(path.read_text()))
        return env

    def test_givenGeneratedStagingEnvironment_whenValidated_thenItHasTheReleaseKeysAndStagingPolicy(self):
        env = self.staging_env()
        r = self.bash('make_env_file', env=env)
        self.assertIn('38 keys match release example', r.stdout)
        text = (self.state / 'staging.env').read_text()
        self.assertIn('KEYCLOAK_SMTP_ENABLED=false\n', text)
        self.assertIn('HOOKRELAY_ALERT_RECEIVER=private\n', text)
        self.assertEqual(oct((self.state / 'staging.env').stat().st_mode & 0o777), '0o600')

    def test_givenTheV030Tag_whenItsExampleIsRead_thenItNamesTheFixturesSettingsInOrder(self):
        # Given: the tag of this clone; a CI checkout may have none
        root = SCRIPT.parent.parent
        shown = subprocess.run(['git', '-C', str(root), 'show', f'{EXPECTED_RC_SHA}:deploy/.env.prod.example'],
                               capture_output=True, text=True, check=False)
        if shown.returncode != 0:
            self.skipTest(f'the v0.3.0 commit is not in this clone: {shown.stderr.strip()[:120]}')

        # When
        keys = tuple(re.findall(r'^([A-Z][A-Z0-9_]*)=', shown.stdout, re.M))

        # Then: the fixture of make_env_file's tests is the example the runner reads at v0.3.0
        self.assertEqual(V030_EXAMPLE_KEYS, keys)

    def test_givenSmtpOrEmailAlertsEnabled_whenStagingEnvironmentValidated_thenRefused(self):
        cases = {
            'Keycloak SMTP on': ('KEYCLOAK_SMTP_ENABLED=false', 'KEYCLOAK_SMTP_ENABLED=true', 'KEYCLOAK_SMTP_ENABLED does not match'),
            'email alerts': ('HOOKRELAY_ALERT_RECEIVER=private', 'HOOKRELAY_ALERT_RECEIVER=email', 'HOOKRELAY_ALERT_RECEIVER does not match'),
            'alert SMTP host': ('HOOKRELAY_ALERT_SMTP_HOST=', 'HOOKRELAY_ALERT_SMTP_HOST=smtp.example.invalid', 'HOOKRELAY_ALERT_SMTP_HOST must remain empty'),
            'Keycloak SMTP host': ('KEYCLOAK_SMTP_HOST=', 'KEYCLOAK_SMTP_HOST=smtp.example.invalid', 'KEYCLOAK_SMTP_HOST must remain empty'),
            'beta environment': ('HOOKRELAY_ENVIRONMENT=staging', 'HOOKRELAY_ENVIRONMENT=beta', 'HOOKRELAY_ENVIRONMENT does not match'),
            'extra key': ('DB_POOL_MAX_SIZE=24', 'DB_POOL_MAX_SIZE=24\nEXTRA_SETTING=1', 'environment keys differ'),
        }
        for name, (old, new, reason) in cases.items():
            with self.subTest(case=name):
                env = self.staging_env(mutate=lambda text: text.replace(old + '\n', new + '\n', 1))
                r = self.bash('make_env_file', success=False, env=env)
                self.assertIn(reason, r.stderr)
                (self.state / 'staging.env').unlink()

    def test_givenAlertmanagerEntries_whenValidateStore_thenRefused(self):
        for entry in ('alertmanager-smtp-password', 'alertmanager-heartbeat-url'):
            with self.subTest(entry=entry):
                r = self.bash('validate_store', success=False, env=self.store(extra_entries=(entry,)))
                self.assertIn('unexpected staging store entry', r.stderr)

    # ==================== REVIEW FOLLOW-UP TESTS ====================

    def test_givenRunnerSource_whenScanned_thenOnlyTheUnlockSasAndRemoteScriptGiveSshInput(self):
        code = [line for line in SOURCE.splitlines() if not line.lstrip().startswith('#')]
        with_input = [line.strip() for line in code
                      if re.search(r'(?<![-\w])ssh "\$', line) and 'ssh -n' not in line]
        self.assertEqual(len(with_input), 3, with_input)
        self.assertTrue(any('| ssh "$host" "$command" |' in line for line in with_input))
        self.assertTrue(any("unlock.sh --defer-overdue' < \"$HR_STAGING_HOST_AGEKEY\"" in line for line in with_input))
        self.assertTrue(any('drill-secrets/pgbackrest-repo1-azure-key' in line for line in with_input))

    def test_givenMistypedLabel_whenAttested_thenAskedAgainAndTheValidLabelIsRecorded(self):
        r = self.bash("ok() { :; }; printf 'maintainr\\nmaintainer\\n' | run_step 21 test ok")
        self.assertIn('attempt 1 of 3', r.stderr)
        self.assertTrue(self.checkpoint('21').read_text().strip().endswith(' ATTESTED by=maintainer'))

    def test_givenNoDeploymentState_whenOperatorModeRuns_thenRefusedBeforeAnyCheck(self):
        for args in (['--recheck', '13'], ['--revoke-drill'], ['--update-operator-ip']):
            with self.subTest(args=args):
                r = subprocess.run(['bash', str(SCRIPT), *args], env=self.env, capture_output=True, text=True, timeout=10)
                self.assertEqual(r.returncode, 1)
                self.assertIn('set GD_LOCAL to the directory the deployment used', r.stderr)
                self.assertFalse((self.root / '.hookrelay-staging-deploy.lock').exists())

    def loaded_allowlist(self, v4, v6=''):
        start = SOURCE.index('import ipaddress,re,subprocess,sys\ndef loaded(name):')
        code = SOURCE[start:SOURCE.index('\nPYCODE', start)]
        nft = self.fakes / 'nft'
        nft.write_text('#!/usr/bin/env bash\n[ "$1 $2 $3 $4" = "list set inet hookrelay_egress" ] || exit 2\n'
                       'case "$5" in ssh_allowed_v4) e=$FIX_V4 ;; ssh_allowed_v6) e=$FIX_V6 ;; *) exit 3 ;; esac\n'
                       'printf "table inet hookrelay_egress {\\n\\tset %s {\\n\\t\\ttype ipv4_addr\\n\\t\\tflags interval\\n" "$5"\n'
                       '[ -z "$e" ] || printf "\\t\\telements = { %s }\\n" "$e"\n'
                       'printf "\\t}\\n}\\n"\n')
        nft.chmod(0o755)
        return subprocess.run(['python3', '-I', '-c', code, '198.51.100.20'], capture_output=True, text=True,
                              env=dict(self.env, FIX_V4=v4, FIX_V6=v6))

    def test_givenLoadedSshSets_whenOperatorAddressChecked_thenOnlyExactlyTheNewAddressPasses(self):
        self.assertEqual(0, self.loaded_allowlist('198.51.100.20').returncode)
        for v4, v6 in (('192.0.2.10, 198.51.100.20', ''), ('198.51.100.0/24', ''), ('', ''),
                       ('198.51.100.20', '2001:db8::10'), ('192.0.2.10', '')):
            with self.subTest(v4=v4, v6=v6):
                self.assertNotEqual(0, self.loaded_allowlist(v4, v6).returncode)

if __name__ == '__main__': unittest.main(verbosity=2)
