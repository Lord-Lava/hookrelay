#!/usr/bin/env python3
"""Offline regression tests for scripts/deploy-staging.sh. No Azure, network, Docker or SSH operation
is executed: fakes stand in for them. Test names follow givenX_whenY_thenZ. Needs bash 4.4 or later."""
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name('deploy-staging.sh')
SOURCE = SCRIPT.read_text()
# The commits the annotated release tags point to, as the runner pins them.
V030 = '262fa2f66f80b7d87f049a013078b8dd7308f18c'
V031 = '63afdb1ba963ad67515fa973b972dc39a9316501'
V032 = '071beb8c7df6e7165181af8d6c3092c452a06655'
V040 = 'f890e6faef2fa1ca288ef735437facb7d923c0c1'
V041 = '3a9a89e4cfa2caef36c472343b0e2232d67812ef'
V042 = 'bc62781cbc9cf780bc4aefd88d66924824995280'
V043 = '65194f8df59c4786439733ace07385b94a91750b'
V044 = '3b8dbb86382c324a909077b69c906515773b61af'

# The setting names of deploy/.env.prod.example at every candidate of the runner's table (v0.3.0,
# v0.3.1 and v0.3.2: the same 38, in the same order). The runner reads the example at the candidate's
# pinned commit with git show, so the fake git serves these for a pinned commit only, never the
# checkout's example: main runs the runner, and later releases extend main's example (v0.4.0 adds
# KEYCLOAK_SMTP_REPLY_TO, for example).
CANDIDATE_EXAMPLE_KEYS = (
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
# v0.4.0's example (45 settings): Keycloak's SMTP reply-to after its sender, and the six settings of
# transactional email at the end (rule CFG-21: a console needs email).
EMAIL_CANDIDATE_EXAMPLE_KEYS = (
    CANDIDATE_EXAMPLE_KEYS[:17] + ('KEYCLOAK_SMTP_USER', 'KEYCLOAK_SMTP_FROM', 'KEYCLOAK_SMTP_REPLY_TO')
    + CANDIDATE_EXAMPLE_KEYS[19:]
    + ('HOOKRELAY_EMAIL_ENABLED', 'HOOKRELAY_EMAIL_FROM_ADDRESS', 'HOOKRELAY_EMAIL_FROM_NAME', 'HOOKRELAY_EMAIL_REPLY_TO',
       'HOOKRELAY_EMAIL_BUDGET_DAILY', 'HOOKRELAY_EMAIL_BUDGET_MONTHLY')
)
# The example each pinned commit serves in the tests (the fake git), and that the real commit has.
EXAMPLE_KEYS_AT = {V030: CANDIDATE_EXAMPLE_KEYS, V031: CANDIDATE_EXAMPLE_KEYS, V032: CANDIDATE_EXAMPLE_KEYS,
                   V040: EMAIL_CANDIDATE_EXAMPLE_KEYS, V041: EMAIL_CANDIDATE_EXAMPLE_KEYS,
                   V042: EMAIL_CANDIDATE_EXAMPLE_KEYS, V043: EMAIL_CANDIDATE_EXAMPLE_KEYS,
                   V044: EMAIL_CANDIDATE_EXAMPLE_KEYS}
# A synthetic reply-to mailbox: shape only, never a real mailbox. No test asserts on a real value.
REPLY_FIXTURE = 'reply-fixture@hook-relay.dev'
RABBITMQ_FIXTURE = 'rabbitmq:4.4.2-management@sha256:' + 'd' * 64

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
        *rev-parse*) echo "${FIX_HEAD:-071beb8c7df6e7165181af8d6c3092c452a06655}" ;;
        *status*) printf '%s' "${FIX_DIRTY:-}" ;;
        *) return 94 ;;
    esac
}
pinned() { case "$1" in rabbitmq) echo "$FIX_RABBITMQ_IMAGE" ;; backend) command cat "$FAKE_ROOT/releases/image-digest.txt" ;; *) command cat "$FAKE_ROOT/deploy/$1-image-digest.txt" ;; esac; }
docker() {
    if [ "$1" = volume ]; then printf '%s\n' "${FIX_MOUNTPOINT:-/srv/hookrelay-data/docker/volumes/$3/_data}"; return; fi
    if [ "$1" = inspect ]; then
        local service=${4#id-}
        case "$3" in
            *Config.Image*) if [ "$service" = "${FIX_OTHER_IMAGE:-}" ]; then echo ghcr.io/lord-lava/other@sha256:0000; else pinned "$service"; fi ;;
            *NanoCpus*) echo "${FIX_NANO:-500000000}" ;;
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
        postgres:*frontendUrl*) echo "${FIX_KEYCLOAK_ADMIN:-0|http://localhost:8081}" ;;
        postgres:*realm*) echo "${FIX_REALM_ROWS:-1}" ;;
        backend:bash*) printf 'HTTP/1.1 %s \r\n' "${FIX_READINESS:-200}" ;;
        backend:sh*) return "${FIX_JAVA_TOOL_OPTIONS_STATUS:-0}" ;;
        backend:env) [ -z "${FIX_ENV_FAILS:-}" ] || return 1; printf 'PATH=/usr/bin\nHOSTNAME=backend\n%s' "${FIX_EXTRA_ENV:-}" ;;
        prometheus:*) python3 -I -c 'import json,os; jobs=os.environ.get("FIX_PROM_JOBS","hookrelay-backend prometheus alertmanager rabbitmq").split(); print(json.dumps({"data":{"activeTargets":[{"labels":{"job":j},"health":os.environ.get("FIX_RABBITMQ_TARGET","up") if j=="rabbitmq" else "up"} for j in jobs]}}))' ;;
        alertmanager:wget*) printf '[{"labels":{"alertname":"HookRelayAlertingHeartbeat"},"status":{"state":"active"},"receivers":[{"name":"%s"}]}]' "${FIX_HEARTBEAT_RECEIVER:-heartbeat}" ;;
        alertmanager:amtool*) printf 'Alertname                   Starts At\n%s  2026-12-14 08:00:00 UTC\n' "${FIX_AMTOOL_ALERT:-HookRelayAlertingHeartbeat}" ;;
        grafana:*) printf '{"database":"%s"}' "${FIX_GRAFANA_DB:-ok}" ;;
        *) echo "unexpected fake docker call: $service $*" >&2; return 92 ;;
    esac
}
"""

# The scrape jobs of deploy/observability/prometheus/prometheus.prod.yml: v0.3.1 added alertmanager.
PROMETHEUS_V030 = ('scrape_configs:\n  - job_name: hookrelay-backend\n    metrics_path: /actuator/prometheus\n'
                   '  - job_name: prometheus\n  - job_name: rabbitmq\n')
PROMETHEUS_V032 = ('scrape_configs:\n  - job_name: hookrelay-backend\n    metrics_path: /actuator/prometheus\n'
                   '  - job_name: prometheus\n  # Alertmanager\'s own metrics\n  - job_name: alertmanager\n'
                   '  - job_name: rabbitmq\n')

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
                        PATH=str(self.fakes) + os.pathsep + os.environ['PATH'], HR_STAGING_BACKUP_ACCOUNT='exampleaccount',
                        # The fixtures below are v0.3.2's (N-1 v0.3.1); the runner's defaults follow its table.
                        RC='v0.3.2', N1='v0.3.1')
        self.serve_candidate_examples()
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
        rc=self.root/'release-v0.3.2'; n1=self.root/'release-v0.3.1'; rc.mkdir(); n1.mkdir()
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
        lines+=['    lastmodified: "2026-12-16T08:00:00Z"', '    mac: '+cipher]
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

    # The last command that remote_script appends to every script: a harness that runs a script's body
    # without the transport adds it, so a success that skips the completion token fails there as well.
    COMPLETION = '\nprintf "%s\\n" SCRIPT-COMPLETED\n'

    def completed(self, result):
        """Requires the completion line at the end of a successful remote script's output and removes it."""
        if result.returncode == 0:
            self.assertTrue(result.stdout.endswith('SCRIPT-COMPLETED\n'),
                            'a success without the completion token, which remote_script refuses:\n' + result.stdout)
        result.stdout = result.stdout.removesuffix('SCRIPT-COMPLETED\n')
        return result

    def test_givenRunnerSource_whenScanned_thenNoRemoteScriptExitsWithSuccessBeforeItsCompletionToken(self):
        scripts = re.findall(r"<<'REMOTE'[^\n]*\n(.*?)\nREMOTE(?:\n|$)", SOURCE, re.S)
        self.assertGreater(len(scripts), 20)
        for script in scripts:
            self.assertNotRegex(script, r'(?m)(^|[;{]|&&|\|\||then|else)\s*exit(\s+0)?\s*($|[;}#])')

    def test_givenRunnerSource_whenScanned_thenEveryRemoteHeredocUsesRemoteScript(self):
        code = [line for line in SOURCE.splitlines() if not line.lstrip().startswith('#')]
        heredocs = [line for line in code if "<<'REMOTE'" in line]
        self.assertGreaterEqual(len(heredocs), 18)
        for line in heredocs:
            self.assertRegex(line, r"^\s*(\w+=\$\()?remote_script ")
        self.assertFalse([line for line in code if 'bash -s' in line])

    # ==================== SECTION 13 ASSERTION TESTS ====================

    def section13(self, compose=None, files=None, phase=None, **fixtures):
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
            'deploy/observability/prometheus/prometheus.prod.yml': PROMETHEUS_V032,
            'deploy/keycloak/bin/configure-realm.sh': 'readonly admin_console_url=http://localhost:8081\n',
        }
        for name, body in dict(defaults, **(files or {})).items():
            path = host / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body)
            path.chmod(0o755)
        caddy_ports = [{'published': '80', 'target': 80, 'protocol': 'tcp', 'host_ip': '0.0.0.0'},
                       {'published': '443', 'target': 443, 'protocol': 'tcp', 'host_ip': '0.0.0.0'},
                       {'published': '443', 'target': 443, 'protocol': 'udp', 'host_ip': '0.0.0.0'}]
        config = compose or {'services': {'caddy': {'ports': caddy_ports, 'deploy': {'resources': {'limits': {'cpus': 0.5}}}},
                                          'backend': {'environment': {'SPRING_PROFILES_ACTIVE': 'prod'}},
                                          'postgres': {}}}
        config['services'].setdefault('rabbitmq', {'image': RABBITMQ_FIXTURE})
        env = dict(self.env, FAKE_ROOT=str(host), FIX_COMPOSE_JSON=json.dumps(config), FIX_DEPLOY_FAILS='', FIX_RABBITMQ_IMAGE=RABBITMQ_FIXTURE)
        env.update(fixtures)
        body = (self.root / 'section13.sh').read_text()
        return subprocess.run(['bash', '-c', SECTION13_FAKES + body, 'remote-script', V032, *([phase] if phase else [])],
                              env=env, capture_output=True, text=True, timeout=60, stdin=subprocess.DEVNULL)

    SECTION13_CHECKS = ('deploy-check', 'flyway', 'keycloak-realm', 'readiness', 'pg-volume', 'host-unlocked',
                        'no-residue', 'java-tool-options', 'no-ssl-env', 'prom-targets', 'heartbeat-route', 'grafana',
                        'ssl-bundle-config', 'compose-ports', 'compose-profiles', 'spring-profile', 'amtool-heartbeat',
                        'release-pins', 'caddy-cpu')

    def test_givenHealthyHost_whenSection13Runs_thenAllNineteenChecksPassInOrder(self):
        r = self.section13()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertEqual(re.findall(r'(?m)^PASS  (\S+) ', r.stdout), list(self.SECTION13_CHECKS), r.stdout)
        self.assertIn('SECTION 13: ALL PASS', r.stdout)
        self.assertIn('V61 (newest in the release: V61)', r.stdout)

    def test_givenOneFailingCheck_whenSection13Runs_thenOtherChecksStillRunAndScriptFails(self):
        r = self.section13(FIX_DEPLOY_FAILS='1')
        self.assertNotEqual(r.returncode, 0)
        self.assertRegex(r.stdout, r'(?m)^FAIL  deploy-check ')
        self.assertEqual(r.stdout.count('PASS  '), 18, r.stdout)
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

    def test_givenCaddyCpu_whenSection13Runs_thenOnlyTheCheckoutsLimitPassesAndNoneIsRequiredWithoutOne(self):
        ports = [{'published': p, 'protocol': q, 'host_ip': '0.0.0.0'} for p, q in (('80', 'tcp'), ('443', 'tcp'), ('443', 'udp'))]
        no_limit = {'services': {'caddy': {'ports': ports}, 'backend': {'environment': {'SPRING_PROFILES_ACTIVE': 'prod'}}}}
        for name, fixture, ok in (('not recreated', dict(FIX_NANO='0'), False), ('a manual limit', dict(FIX_NANO='250000000'), False),
                                  ('v0.4.1 with a manual limit', dict(compose=no_limit), True)):
            with self.subTest(case=name):
                r = self.section13(**fixture)
                self.assertRegex(r.stdout, rf'(?m)^{"PASS" if ok else "FAIL"}  caddy-cpu ')
                self.assertEqual(r.returncode == 0, ok, r.stdout)

    def test_givenReleasesManualKeycloakStep_whenRechecked_thenItIsRequiredThereButNotRightAfterTheDeployment(self):
        # Given: configure-realm.sh has not run since the upgrade, or its administrator is still there
        cases = {'done': ('0|http://localhost:8081', True), 'not run': ('0|', False), 'administrator left': ('1|http://localhost:8081', False),
                 'another URL': ('0|https://auth.staging.hook-relay.dev', False)}
        for name, (rows, ok) in cases.items():
            with self.subTest(case=name):
                # When / Then
                r = self.section13(phase='recheck', FIX_KEYCLOAK_ADMIN=rows)
                self.assertRegex(r.stdout, rf'(?m)^{"PASS" if ok else "FAIL"}  keycloak-admin ')
                self.assertEqual(r.returncode == 0, ok, r.stdout)
                r = self.section13(FIX_KEYCLOAK_ADMIN=rows)
                self.assertNotIn('keycloak-admin', r.stdout)
                self.assertEqual(r.returncode, 0, r.stdout)
        # a release before v0.4.3 has no such step
        r = self.section13(phase='recheck', files={'deploy/keycloak/bin/configure-realm.sh': 'realm=hookrelay\n'}, FIX_KEYCLOAK_ADMIN='0|')
        self.assertRegex(r.stdout, r'(?m)^PASS  keycloak-admin ')
        self.assertIn('verify_section13 recheck', SOURCE)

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
            'rabbitmq not replaced': dict(FIX_OTHER_IMAGE='rabbitmq'),
            'rabbitmq stopped': dict(FIX_STOPPED='rabbitmq'),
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
        values = dict(RC='v0.3.2', N1='v0.3.1', HR_RG='hookrelay-staging', HR_STAGING_BACKUP_ACCOUNT='exampleaccount',
                      HR_OPERATOR_IP='192.0.2.10', HR_STAGING_HOST_RECIPIENT='age1' + 'a' * 58,
                      HR_STAGING_DUMPS_RECIPIENT='age1' + 'd' * 58, HR_STAGING_STORE_FILE=str(store),
                      HR_ACME_EMAIL='operator@example.invalid', HR_STAGING_MAINTAINER_RECIPIENT='age1' + 'b' * 58)
        values.update(overrides)
        return values

    # git ls-remote answers each pinned tag with its pinned commit; FIX_MOVED_TAG names one that moved.
    MANIFEST_MOCKS = "SUBSCRIPTION_ID=00000000-0000-0000-0000-000000000000\n" + r"""
git() {
    if [ "${3:-}" = show ]; then command git "$@"; return; fi
    local ref=${*: -1} tag
    tag=${ref#refs/tags/}; tag=${tag%'^{}'}
    if [ "$tag" = "${FIX_MOVED_TAG:-}" ]; then printf 'ffffffffffffffffffffffffffffffffffffffff\t%s\n' "$ref"; return; fi
    printf '%s\t%s\n' "$(pinned_commit "$tag")" "$ref"
}
"""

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

    def test_givenReceiverCaddy_whenItsCpuLimitIsChecked_thenOnlyTheCheckoutsLimitPasses(self):
        # Given: the CPU check of the real remote script (v0.4.2 limits the receiver's Caddy to 0.25 CPU)
        start = SOURCE.index('cpus=$(docker compose', SOURCE.index('deploy_receiver()'))
        body = SOURCE[start:SOURCE.index('\nREMOTE', start)]
        fake = r"""
set -euo pipefail
docker() {
    case "$*" in
        *"config --format json") printf '%s\n' "$FIX_CONFIG" ;;
        *"ps -q caddy") echo caddy-id ;;
        "inspect --format {{.HostConfig.NanoCpus}} caddy-id") echo "$FIX_NANO" ;;
        *) echo "unexpected docker: $*" >&2; return 92 ;;
    esac
}
free() { :; }
"""
        limit = lambda cpus: json.dumps({'services': {'caddy': {'deploy': {'resources': {'limits': {'cpus': cpus}}}}}})
        none = json.dumps({'services': {'caddy': {'deploy': {'resources': {'limits': {'memory': '134217728'}}}}}})
        cases = {'the limit': (limit(0.25), '250000000', True), 'the limit as text': (limit('0.25'), '250000000', True),
                 'not recreated': (limit(0.25), '0', False), 'another limit': (limit(0.25), '500000000', False),
                 'a release without a limit': (none, '0', True), 'a manual limit there': (none, '250000000', True)}
        for name, (config, nano, ok) in cases.items():
            with self.subTest(case=name):
                # When
                r = subprocess.run(['bash', '-c', fake + body], capture_output=True, text=True, timeout=30,
                                   stdin=subprocess.DEVNULL, env=dict(self.env, FIX_CONFIG=config, FIX_NANO=nano))

                # Then
                self.assertEqual(r.returncode == 0, ok, r.stdout + r.stderr)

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
            'candidate outside the table': (dict(RC='v0.3.3'), 'v0.3.3 is not in the runner\'s pinned release table'),
            'rollback outside the table': (dict(N1='v0.2.1'), 'v0.2.1 is not in the runner\'s pinned release table'),
            'not a release tag': (dict(RC='v0.3.2]'), 'not a release tag'),
            'rollback not the previous release': (dict(N1='v0.3.0'), 'N1 must be the release immediately before RC'),
            'rollback newer than the candidate': (dict(RC='v0.3.1', N1='v0.3.2'), 'N1 must be the release immediately before RC'),
            'rollback equal to the candidate': (dict(N1='v0.3.2'), 'N1 must be the release immediately before RC'),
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
        for tag, commit in (('v0.3.2', V032), ('v0.3.1', V031)):
            with self.subTest(moved=tag):
                r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', success=False,
                              env=dict(self.manifest_env(), FIX_MOVED_TAG=tag))
                self.assertIn(f'{tag} resolves to ffffffffffffffffffffffffffffffffffffffff, expected {commit}', r.stderr)

    # ==================== ENVIRONMENT FILE AND STORE POLICY TESTS ====================

    def serve_candidate_examples(self):
        """A fake git whose `git -C <repo> show <commit>:<path>` answers only for the three pinned commits,
        from a tree that holds the candidates' example. Any other revision (main's checkout, HEAD, a tag
        name) exits 64, so a runner that read main's example instead would fail. Arguments go to git.args."""
        for commit, keys in EXAMPLE_KEYS_AT.items():
            tree = self.root / 'candidate-tree' / commit
            (tree / 'deploy').mkdir(parents=True, exist_ok=True)
            (tree / 'deploy' / '.env.prod.example').write_text(''.join(f'{key}=\n' for key in keys))
        tree = self.root / 'candidate-tree'
        (self.fakes / 'git').write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$@" >> "$FAKE_LOG/git.args"\n'
                                        f'case "${{4%%:*}}" in {"|".join(EXAMPLE_KEYS_AT)}) ;; *) exit 64 ;; esac\n'
                                        f'[ "$1" = -C ] && [ "$3" = show ] && exec cat "{tree}/${{4%%:*}}/${{4#*:}}"\n'
                                        'exit 64\n')
        (self.fakes / 'git').chmod(0o755)

    def staging_env(self, mutate=None):
        self.serve_candidate_examples()
        release = self.root / 'release-v0.3.2'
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

    def test_givenEveryPinnedCommit_whenItsExampleIsRead_thenItNamesTheFixturesSettingsInOrder(self):
        # Given: the pinned commits in this clone; a CI checkout or the test container may have none
        git = shutil.which('git')
        if not git:
            self.skipTest('git is not installed here; run this test in a checkout with git')
        root = str(SCRIPT.parent.parent)
        for tag, commit in self.pinned_table().items():
            with self.subTest(tag=tag):
                shown = subprocess.run([git, '-C', root, 'show', f'{commit}:deploy/.env.prod.example'],
                                       capture_output=True, text=True, check=False)
                if shown.returncode != 0:
                    self.skipTest(f'the {tag} commit is not in this clone: {shown.stderr.strip()[:120]}')

                # When
                keys = tuple(re.findall(r'^([A-Z][A-Z0-9_]*)=', shown.stdout, re.M))

                # Then: the fixture of the environment file's tests is the example the runner reads at the pin
                self.assertEqual(EXAMPLE_KEYS_AT[commit], keys)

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
        self.assertEqual(len(with_input), 4, with_input)
        self.assertTrue(any('| ssh "$host" "$command" |' in line for line in with_input))
        self.assertTrue(any("unlock.sh --defer-overdue' < \"$HR_STAGING_HOST_AGEKEY\"" in line for line in with_input))
        # The upgrade's unlock: the jobs exist since §17, so nothing is deferred.
        self.assertTrue(any("deploy/bin/unlock.sh' < \"$HR_STAGING_HOST_AGEKEY\"" in line for line in with_input))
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

    # ==================== RELEASE TABLE TESTS ====================

    @staticmethod
    def pinned_table():
        """The runner's RELEASE_TABLE read from its source, without bash (for the tag comparison)."""
        block = re.search(r'(?ms)^readonly RELEASE_TABLE=\(\n(.*?)^\)', SOURCE)
        assert block, 'RELEASE_TABLE not found in the runner'
        return dict(re.findall(r'(?m)^\s+(v\d+\.\d+\.\d+)=([0-9a-f]{40})(?:\s+#.*)?$', block[1]))

    def test_givenRunnerSource_whenReleaseTableRead_thenItPinsTheEightReleasesInOrderWithFullCommits(self):
        r = self.bash('printf "%s\\n" "${RELEASE_TABLE[@]}"')
        entries = [line.split('=', 1) for line in r.stdout.splitlines()]
        self.assertEqual(entries, [['v0.3.0', V030], ['v0.3.1', V031], ['v0.3.2', V032], ['v0.4.0', V040], ['v0.4.1', V041],
                                   ['v0.4.2', V042], ['v0.4.3', V043], ['v0.4.4', V044]])
        self.assertEqual(self.pinned_table(), dict(entries))
        self.assertNotIn('EXPECTED_RC_SHA', SOURCE)

    def test_givenLocalReleaseTags_whenComparedWithThePinnedTable_thenEveryEntryMatchesItsTag(self):
        git = shutil.which('git')
        if not git:
            self.skipTest('git is not installed here; run this test in a checkout with git to compare the pins with the tags')
        repo = str(SCRIPT.parent)
        if subprocess.run([git, '-C', repo, 'rev-parse', '--git-dir'], capture_output=True).returncode:
            self.skipTest('not a git checkout; the pins cannot be compared with the tags here')
        table = self.pinned_table()
        self.assertIn('v0.3.2', table)
        for tag, commit in table.items():
            with self.subTest(tag=tag):
                r = subprocess.run([git, '-C', repo, 'rev-parse', '--verify', '--quiet', f'refs/tags/{tag}^{{commit}}'],
                                   capture_output=True, text=True)
                if r.returncode:
                    self.skipTest(f"tag {tag} does not exist locally yet: once it is pushed, run git fetch --tags and "
                                  f"confirm the pin with git rev-parse '{tag}^{{commit}}'")
                self.assertEqual(r.stdout.strip(), commit,
                                 f'RELEASE_TABLE pins {tag} to {commit}, but the tag points elsewhere: '
                                 'update the table in a reviewed change before running')

    def test_givenNoReleaseVariables_whenSourced_thenTheCandidateIsTheTablesLastEntryAndTheRollbackTheOneBefore(self):
        # Given / When
        r = self.bash('printf "%s %s\\n" "$RC" "$N1"', env=dict(RC='', N1=''))

        # Then
        table = list(self.pinned_table())
        self.assertEqual(r.stdout.split(), [table[-1], table[-2]])
        self.assertEqual(r.stdout.strip(), 'v0.4.4 v0.4.3')

    def test_givenEntryWithoutACommit_whenItsCommitIsLookedUp_thenRefused(self):
        # Given: an entry prepared before its tag exists
        source = self.root / 'runner.sh'
        source.write_text(re.sub(r'(?m)^  v0\.4\.3=[0-9a-f]{40}$', '  v0.4.3=TAG_COMMIT_MISSING', SOURCE))

        # require_env comes before every mode except --plan and --status, for the candidate and for N-1
        for command, pair in (('pinned_commit v0.4.3', {}), ('require_env', dict(RC='v0.4.3', N1='v0.4.2')),
                              ('require_env', dict(RC='v0.4.4', N1='v0.4.3'))):
            with self.subTest(command=command, **pair):
                # When
                r = subprocess.run(['bash', '-c', f'source "$1"; {command}; echo LEAKED', 'test', str(source)],
                                   env=dict(self.env, **self.valid_inputs(**pair)), capture_output=True, text=True, timeout=15)

                # Then
                self.assertNotEqual(r.returncode, 0)
                self.assertNotIn('LEAKED', r.stdout)
                self.assertRegex(r.stderr, r'no commit for v0\.4\.[34] yet')

    def test_givenDocumentedReleaseTable_whenCompared_thenItHasTheRunnersReleasesAndCommits(self):
        guide = (SCRIPT.parents[1] / 'docs' / 'operations' / 'staging-deployment.md').read_text()
        self.assertEqual(dict(re.findall(r'(?m)^\| (v\d+\.\d+\.\d+) \| `([0-9a-f]{40})` \|', guide)), self.pinned_table())

    def test_givenPinnedRelease_whenItsCommitIsLookedUp_thenTheFullCommitIsReturnedAndOthersRefused(self):
        r = self.bash('pinned_commit v0.3.0; pinned_commit v0.3.1; pinned_commit v0.3.2')
        self.assertEqual(r.stdout.split(), [V030, V031, V032])
        for tag in ('v0.2.1', 'v0.3.3', 'v0.3', 'latest', 'v0.3.2 ', '$(id)', 'v0.3.0=x'):
            with self.subTest(tag=tag):
                r = self.bash(f'pinned_commit {tag!r}; echo LEAKED', success=False)
                self.assertNotIn('LEAKED', r.stdout)

    def test_givenDecoyRefEndingInTheTag_whenTagResolved_thenOnlyTheExactPeeledRefCounts(self):
        decoy = f'ffffffffffffffffffffffffffffffffffffffff\\trefs/tags/x/refs/tags/v0.3.2^{{}}\\n'
        exact = f'{V032}\\trefs/tags/v0.3.2^{{}}\\n'
        cases = {'decoy first': (decoy + exact, V032), 'decoy only': (decoy, None),
                 'lightweight tag (no peeled line)': (f'{V032}\\trefs/tags/v0.3.2\\n', None), 'nothing': ('', None)}
        for name, (listing, expected) in cases.items():
            with self.subTest(case=name):
                r = self.bash(f"git() {{ printf '{listing}'; }}; remote_tag_commit v0.3.2", success=expected is not None)
                if expected:
                    self.assertEqual(r.stdout.strip(), expected)

    RUNS = r"""gh() { printf '%s\n' "$FIX_RUNS"; }"""

    def test_givenReleaseRuns_whenWorkflowGateChecked_thenOnlyASuccessfulTagPushRunOfThePinnedCommitPasses(self):
        def run(event, branch, sha=V032, conclusion='success'):
            return dict(status='completed', conclusion=conclusion, headSha=sha, event=event, headBranch=branch)
        cases = {
            'tag push run': ([run('push', 'v0.3.2')], True),
            'dispatch run on main at the same commit': ([run('workflow_dispatch', 'main')], False),
            'failed tag push run': ([run('push', 'v0.3.2', conclusion='failure')], False),
            'push run of another commit': ([run('push', 'v0.3.2', sha=V031)], False),
            'push run of another tag': ([run('push', 'v0.3.1')], False),
        }
        for name, (runs, ok) in cases.items():
            with self.subTest(case=name):
                self.bash(self.RUNS + '\nassert_release_workflow v0.3.2', success=ok, env=dict(FIX_RUNS=json.dumps(runs)))

    # ==================== CANDIDATE-DRIVEN CHECK TESTS ====================

    def test_givenCandidate_whenSection13Built_thenTheRemoteCheckGetsItsPinnedCommit(self):
        capture = 'remote_script() { printf "%s\\n" "$@" > "$FAKE_LOG/args"; cat >/dev/null; }; verify_section13'
        for rc, n1, commit in (('v0.3.2', 'v0.3.1', V032), ('v0.3.1', 'v0.3.0', V031)):
            with self.subTest(rc=rc):
                self.bash(capture, env=dict(RC=rc, N1=n1))
                self.assertEqual((self.root / 'args').read_text().split(), ['hr-staging', commit, 'deploy'])

    def test_givenReleaseScrapeJobs_whenSection13Runs_thenPromTargetsFollowTheCheckout(self):
        cases = {
            'v0.3.0 jobs, three targets': (PROMETHEUS_V030, 'hookrelay-backend prometheus rabbitmq', True),
            'v0.3.2 jobs, four targets': (PROMETHEUS_V032, 'hookrelay-backend prometheus alertmanager rabbitmq', True),
            'v0.3.2 jobs, alertmanager not scraped': (PROMETHEUS_V032, 'hookrelay-backend prometheus rabbitmq', False),
            'v0.3.0 jobs, an unexpected target': (PROMETHEUS_V030, 'hookrelay-backend prometheus alertmanager rabbitmq', False),
            'no scrape jobs in the checkout': ('scrape_configs: []\n', 'hookrelay-backend prometheus rabbitmq', False),
        }
        for name, (config, jobs, ok) in cases.items():
            with self.subTest(case=name):
                r = self.section13(files={'deploy/observability/prometheus/prometheus.prod.yml': config}, FIX_PROM_JOBS=jobs)
                self.assertRegex(r.stdout, rf'(?m)^{"PASS" if ok else "FAIL"}  prom-targets ')
                self.assertEqual(r.returncode == 0, ok, r.stdout)

    def test_givenEnvironmentFile_whenValidated_thenTheReleaseExampleIsReadAtThePinnedCommit(self):
        env = self.staging_env()
        self.bash('make_env_file', env=env)
        self.assertIn(f'{V032}:deploy/.env.prod.example', (self.root / 'git.args').read_text().splitlines())

    # ==================== MANIFEST AND CANDIDATE TESTS ====================

    def manifest(self):
        return json.loads((self.state / 'manifest.json').read_text())

    def test_givenNewState_whenManifestInitialised_thenItRecordsTheCandidateTheRollbackAndTheirCommits(self):
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env())
        m = self.manifest()
        self.assertEqual((m['rc'], m['rc_commit'], m['n1'], m['n1_commit'], m['schema']), ('v0.3.2', V032, 'v0.3.1', V031, '3'))
        self.assertNotIn('upgrade', m)

    def test_givenStateOfAnotherCandidate_whenManifestUsed_thenRefusedNamingBothCandidates(self):
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.manifest_env(RC='v0.3.1', N1='v0.3.0'))
        before = (self.state / 'manifest.json').read_text()
        for mode in ('', 'recheck'):
            with self.subTest(mode=mode or 'init'):
                r = self.bash(self.MANIFEST_MOCKS + f'initialise_manifest {mode}', success=False, env=self.manifest_env())
                self.assertIn('belongs to v0.3.1', r.stderr)
                self.assertIn('--upgrade', r.stderr)
                self.assertEqual(before, (self.state / 'manifest.json').read_text())

    def legacy_state(self, **overrides):
        """The state the 2026-12-13 run left: a schema-2 manifest for v0.3.0 and N-1 v0.2.1, §§3–21 checkpointed."""
        env = self.manifest_env()
        store = Path(env['HR_STAGING_STORE_FILE'])
        import hashlib
        manifest = dict(rc='v0.3.0', n1='v0.2.1', resource_group='hookrelay-staging', backup_account='exampleaccount',
                        operator_ip='192.0.2.10', host_recipient='age1' + 'a' * 58, dump_recipient='age1' + 'd' * 58,
                        store_sha256=hashlib.sha256(store.read_bytes()).hexdigest(), rc_commit=V030,
                        subscription='00000000-0000-0000-0000-000000000000', acme_email='operator@example.invalid',
                        maintainer='age1' + 'b' * 58, schema='2')
        manifest.update(overrides)
        self.legacy_manifest = json.dumps(manifest, indent=2, sort_keys=True) + '\n'
        (self.state / 'manifest.json').write_text(self.legacy_manifest)
        for i in range(3, 22):
            id = f'{i:02d}'
            self.checkpoint(id).write_text('2026-12-13T08:%02d:00Z %s\n' % (i, 'ATTESTED' if id in ('03', '15', '20', '21') else 'PASS'))
        (self.state / 'known_hosts').write_text('hr-staging ssh-ed25519 AAAAfixture\n')
        return env

    def test_givenSchemaTwoState_whenNormalRunOrRecheck_thenDirectedToUpgrade(self):
        env = self.legacy_state()
        for mode in ('', 'recheck'):
            with self.subTest(mode=mode or 'init'):
                r = self.bash(self.MANIFEST_MOCKS + f'initialise_manifest {mode}', success=False, env=env)
                self.assertIn('schema 2', r.stderr)
                self.assertIn('--upgrade', r.stderr)

    def test_givenCompletedV030State_whenUpgradePhasesRun_thenBeginResumeAndCompleteInOrder(self):
        env = self.legacy_state()
        phase = lambda: self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', env=env).stdout.strip()
        self.assertEqual(phase(), 'begin')
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=env)
        m = self.manifest()
        self.assertEqual((m['rc'], m['rc_commit'], m['n1'], m['n1_commit'], m['schema']), ('v0.3.2', V032, 'v0.3.1', V031, '3'))
        self.assertEqual(m['upgrade']['from'], dict(rc='v0.3.0', rc_commit=V030, n1='v0.2.1', n1_commit=None,
                                                    store_sha256=json.loads(self.legacy_manifest)['store_sha256']))
        self.assertEqual(phase(), 'resume')
        for mode in ('', 'recheck'):
            with self.subTest(during_upgrade=mode or 'init'):
                r = self.bash(self.MANIFEST_MOCKS + f'initialise_manifest {mode}', success=False, env=env)
                self.assertIn('upgrade from v0.3.0 to v0.3.2 is in progress', r.stderr)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-complete', env=env)
        m = self.manifest()
        self.assertNotIn('upgrade', m)
        self.assertEqual([(h['rc'], h['rc_commit'], h['n1']) for h in m['history']], [('v0.3.0', V030, 'v0.2.1')])
        self.assertRegex(m['history'][0]['superseded_at'], r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$')
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', success=False, env=env)
        self.assertIn('already at v0.3.2', r.stderr)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=env)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', env=env)

    def test_givenUnsafeUpgradeSource_whenUpgradeChecked_thenRefusedAndNothingWritten(self):
        cases = {
            'moved previous tag': (dict(rc_commit='f' * 40), {}, 'not the pinned commit'),
            'previous outside the table': (dict(rc='v0.2.1', rc_commit='e' * 40), {}, 'not in the runner\'s pinned release table'),
            'downgrade': (dict(rc='v0.3.2', rc_commit=V032, schema='3', n1='v0.3.1', n1_commit=V031),
                          dict(RC='v0.3.1', N1='v0.3.0'), 'refusing to move from v0.3.2 to the older v0.3.1'),
            'other backup account': (dict(backup_account='otheraccount'), {}, 'different inputs'),
            'operator address changed': (dict(operator_ip='198.51.100.20'), {}, '--update-operator-ip'),
        }
        for name, (manifest, env_overrides, reason) in cases.items():
            with self.subTest(case=name):
                env = dict(self.legacy_state(**manifest), **env_overrides)
                before = (self.state / 'manifest.json').read_text()
                for mode in ('upgrade-check', 'upgrade-begin'):
                    r = self.bash(self.MANIFEST_MOCKS + f'initialise_manifest {mode}', success=False, env=env)
                    self.assertIn(reason, r.stderr)
                    self.assertEqual(before, (self.state / 'manifest.json').read_text())

    def test_givenV041StateAndANewerCandidateThanTheNextRelease_whenUpgradeChecked_thenTheSkippedReleaseIsOnlyN1(self):
        # Given: the state game day 3's upgrade left (v0.4.1, N-1 v0.4.0); staging never ran v0.4.2
        env = dict(self.legacy_state(rc='v0.4.1', rc_commit=V041, n1='v0.4.0', n1_commit=V040, schema='3',
                                     email_reply_to=REPLY_FIXTURE), RC='v0.4.3', N1='v0.4.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)

        # When
        phase = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', env=env).stdout.strip()
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=env)

        # Then
        self.assertEqual(phase, 'begin')
        m = self.manifest()
        self.assertEqual((m['rc'], m['rc_commit'], m['n1'], m['n1_commit']), ('v0.4.3', V043, 'v0.4.2', V042))
        self.assertEqual(m['upgrade']['from']['rc'], 'v0.4.1')

    def test_givenRotatedStore_whenUpgradeBegins_thenTheCurrentStoreIsRecordedAndMustThenStayTheSame(self):
        env = self.legacy_state(store_sha256='0' * 64)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=env)
        import hashlib
        self.assertEqual(self.manifest()['store_sha256'], hashlib.sha256(Path(env['HR_STAGING_STORE_FILE']).read_bytes()).hexdigest())
        Path(env['HR_STAGING_STORE_FILE']).write_text('rotated: ENC[AES256_GCM,data:ZGVm,iv:YWJj,tag:YWJj,type:str]\n')
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', success=False, env=env)
        self.assertIn('different inputs', r.stderr)

    def test_givenLegacyOrUpgradingState_whenOperatorAddressUpdated_thenOnlyTheAddressChanges(self):
        for upgrading in (False, True):
            with self.subTest(upgrading=upgrading):
                env = self.legacy_state()
                if upgrading:
                    self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=env)
                before = self.manifest()
                self.bash(self.MANIFEST_MOCKS + 'initialise_manifest operator-ip-write', env=dict(env, HR_OPERATOR_IP='198.51.100.20'))
                self.assertEqual(self.manifest(), dict(before, operator_ip='198.51.100.20'))

    def test_givenLegacyStateWithDrillMarker_whenRevokeManifestChecked_thenAcceptedUnlessAnotherInputDiffers(self):
        # --upgrade refuses while a drill marker remains, so --revoke-drill must accept the older state.
        env = self.legacy_state()
        before = (self.state / 'manifest.json').read_text()
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest revoke', env=env)
        self.assertEqual(before, (self.state / 'manifest.json').read_text())
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest revoke', success=False,
                      env=dict(env, HR_STAGING_BACKUP_ACCOUNT='otheraccount'))
        self.assertIn('different inputs', r.stderr)
        self.assertIn("initialise_manifest revoke", SOURCE)

    # ==================== UPGRADE TESTS ====================

    UPGRADE_MOCKS = MANIFEST_MOCKS + r"""
for f in assert_scope validate_store start_vms guard_upgrade_boots assert_release_hashes; do
    eval "$f() { echo CALL $f; }"
done
assert_upgrade_hosts() { echo "CALL assert_upgrade_hosts $*"; [ -z "${FAIL_HOSTS:-}" ] || return 1; }
verify_fingerprint() { echo "CALL verify_fingerprint $1"; }
download_and_verify_releases() { echo CALL download; }
checkout_hosts() { echo CALL checkout; }
require_keycloak_dump() { echo "CALL dump $1"; [ -z "${FAIL_DUMP:-}" ] || return 1; }
build_upgrade_env_file() { echo CALL build-env; }
upgrade_env_file() { echo "CALL env from=$UPGRADE_FROM"; [ -z "${FAIL_ENV:-}" ] || return 1; }
deploy_receiver() { echo CALL receiver; }
upgrade_unlock_and_deploy() { echo CALL deploy; }
confirm() { echo "CALL confirm ${1%% *}"; }
"""
    @staticmethod
    def upgrade_calls(phase, dump=True):
        """The read-only checks every --upgrade run makes before it changes anything."""
        return ['assert_scope', 'validate_store', 'start_vms', 'verify_fingerprint hr-staging',
                'verify_fingerprint hr-staging-receiver', 'guard_upgrade_boots', f'assert_upgrade_hosts {phase}'] + ([f'dump {phase}'] if dump else [])

    def calls(self, r):
        return [line[5:] for line in r.stdout.splitlines() if line.startswith('CALL ')]

    def checkpoints(self, directory=None):
        d = directory or self.state / 'checkpoints'
        return {p.name: p.read_text() for p in d.iterdir() if p.is_file()}

    def test_givenCompletedV030Deployment_whenUpgrade_thenOnlyTheUpgradeSectionsRunAndTheStateMovesToTheCandidate(self):
        env = self.legacy_state()
        before = self.checkpoints()
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', env=env)
        self.assertEqual(self.calls(r), self.upgrade_calls('begin') + ['download', 'assert_release_hashes', 'build-env',
                                                                       'checkout', 'env from=v0.3.0', 'receiver', 'deploy'])
        after = self.checkpoints()
        bound = {'06.done', '07.done', '11.done', '12.done', '13.done'}
        self.assertEqual({k: v for k, v in after.items() if k not in bound}, {k: v for k, v in before.items() if k not in bound})
        for name in bound:
            self.assertRegex(after[name], r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ PASS\n$')
            self.assertNotEqual(after[name], before[name])
        self.assertEqual(self.checkpoints(self.state / 'superseded' / 'v0.3.0'), {k: before[k] for k in bound})
        m = self.manifest()
        self.assertEqual((m['rc'], m['n1'], m['schema']), ('v0.3.2', 'v0.3.1', '3'))
        self.assertNotIn('upgrade', m)
        self.assertEqual(m['history'][0]['rc'], 'v0.3.0')
        log = (self.state / 'deploy.log').read_text()
        self.assertIn('step=upgrade status=STARTED detail=from=v0.3.0', log)
        self.assertIn('step=upgrade status=PASS detail=to=v0.3.2', log)

    def test_givenFailedUpgradeSection_whenUpgradeRunsAgain_thenItResumesAfterTheCompletedSections(self):
        env = self.legacy_state()
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=dict(env, FAIL_ENV='1'))
        self.assertIn('run --upgrade again', r.stderr)
        self.assertEqual(self.manifest()['upgrade']['from']['rc'], 'v0.3.0')
        self.assertFalse(self.checkpoint('11').exists())
        self.assertFalse(self.checkpoint('13').exists())
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', success=False, env=env)
        self.assertIn('in progress', r.stderr)
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', env=env)
        self.assertEqual(self.calls(r), self.upgrade_calls('resume') + ['assert_release_hashes', 'build-env', 'env from=v0.3.0', 'receiver', 'deploy'])
        self.assertNotIn('upgrade', self.manifest())
        self.assertEqual(set(self.checkpoints(self.state / 'superseded' / 'v0.3.0')), {'06.done', '07.done', '11.done', '12.done', '13.done'})

    def test_givenIncompleteDeploymentOrDrillMarker_whenUpgrade_thenRefusedBeforeAnyChange(self):
        cases = {'§17 missing': ('17', None, '§17 has no checkpoint'),
                 'interrupted drill': (None, 'drill-policy-name', 'interrupted drill')}
        for name, (missing, marker, reason) in cases.items():
            with self.subTest(case=name):
                env = self.legacy_state()
                shutil.rmtree(self.state / 'superseded', ignore_errors=True)
                if missing:
                    self.checkpoint(missing).unlink()
                if marker:
                    (self.state / marker).write_text('drill-20261213120000-0a1b2c3d\n')
                before, manifest = self.checkpoints(), (self.state / 'manifest.json').read_text()
                r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=env)
                self.assertIn(reason, r.stderr)
                self.assertEqual(self.calls(r), [])
                self.assertEqual(before, self.checkpoints())
                self.assertEqual(manifest, (self.state / 'manifest.json').read_text())
                self.assertFalse((self.state / 'superseded').exists())
                if marker:
                    (self.state / marker).unlink()

    def test_givenCandidateCheckpointInBothPlaces_whenSuperseded_thenRefused(self):
        self.legacy_state()
        (self.state / 'superseded' / 'v0.3.0').mkdir(parents=True)
        (self.state / 'superseded' / 'v0.3.0' / '06.done').write_text('2026-12-13T08:06:00Z PASS\n')
        r = self.bash('supersede_candidate_checkpoints v0.3.0', success=False)
        self.assertIn('§06 is checkpointed both', r.stderr)
        self.assertTrue(self.checkpoint('06').exists())

    def test_givenUpgrade_whenBootsGuarded_thenTheDeploymentsBootRecordIsUntouched(self):
        (self.state / 'boot-ids').write_text('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb\n')
        r = self.bash('ssh() { echo cccccccc-cccc-cccc-cccc-cccccccccccc; }; guard_upgrade_boots; echo "guard=$BOOT_GUARD file=$BOOT_FILE"')
        self.assertIn(f'guard=1 file={self.state}/upgrade-boot-ids', r.stdout)
        self.assertTrue((self.state / 'boot-ids').read_text().startswith('aaaaaaaa'))
        self.assertTrue((self.state / 'upgrade-boot-ids').read_text().startswith('cccccccc'))

    HOST_STATE_MOCKS = r"""
ssh() {
    case "$*" in
        *rev-parse*) [ "$2" = hr-staging ] && echo "$FIX_HEAD" || echo "${FIX_RECEIVER_HEAD:-$FIX_HEAD}" ;;
        *status*) printf '%s' "${FIX_DIRTY:-}" ;;
        *hookrelay.prod.enc.yaml*) echo "$FIX_STORE_SHA" ;;
        *.env.prod*) echo "$FIX_ENV_SHA" ;;
        *) echo "unexpected ssh: $*" >&2; return 1 ;;
    esac
}
"""

    def test_givenHostState_whenUpgradePreconditionsChecked_thenOnlyKnownCheckoutsAndTheRecordedFilesPass(self):
        import hashlib
        env = self.legacy_state()
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=env)
        self.checkpoint('06').unlink(); self.checkpoint('07').unlink()
        (self.state / 'staging.env').write_text('RECORDED=1\n')
        (self.state / 'staging.env.next').write_text('UPGRADED=1\n')
        sha = lambda p: hashlib.sha256(Path(p).read_bytes()).hexdigest()
        good = dict(env, FIX_HEAD=V030, FIX_STORE_SHA=sha(env['HR_STAGING_STORE_FILE']), FIX_ENV_SHA=sha(self.state / 'staging.env'),
                    UPGRADE_FROM_COMMIT=V030)
        cases = {
            'at the previous candidate': ({}, True),
            'at the candidate (resumed)': (dict(FIX_HEAD=V032), True),
            'environment already upgraded': (dict(FIX_ENV_SHA=sha(self.state / 'staging.env.next')), True),
            'another checkout': (dict(FIX_HEAD=V031), False),
            'receiver at another checkout': (dict(FIX_RECEIVER_HEAD='e' * 40), False),
            'dirty checkout': (dict(FIX_DIRTY=' M deploy/compose.prod.yml\n'), False),
            'other store on the host': (dict(FIX_STORE_SHA='0' * 64), False),
            'environment changed on the host': (dict(FIX_ENV_SHA='0' * 64), False),
        }
        check = self.HOST_STATE_MOCKS + 'UPGRADE_FROM_COMMIT=' + V030 + '; assert_upgrade_hosts '
        for name, (overrides, ok) in cases.items():
            with self.subTest(case=name):
                self.bash(check + 'resume', success=ok, env=dict(good, **overrides))
        # Once the upgrade's own §7 is checkpointed, only RC's commit passes.
        self.checkpoint('07').write_text('2026-12-14T08:07:00Z PASS\n')
        self.bash(check + 'resume', env=dict(good, FIX_HEAD=V032))
        self.bash(check + 'resume', success=False, env=good)
        # Before the upgrade begins, §7's checkpoint is still the earlier candidate's: it says nothing about RC.
        self.bash(check + 'begin', env=good)
        self.bash(check + 'begin', env=dict(good, FIX_HEAD=V032))
        self.bash(check + 'begin', success=False, env=dict(good, FIX_HEAD=V031))

    def upgrade_env(self):
        """A recorded v0.3.0 environment file, and v0.3.2's verified digests next to it."""
        self.serve_candidate_examples()
        for tag, digit in (('v0.3.0', 'a'), ('v0.3.2', 'b')):
            release = self.root / f'release-{tag}'
            release.mkdir(exist_ok=True)
            for name, repo in (('image-digest.txt', 'hookrelay'), ('postgres-image-digest.txt', 'hookrelay-postgres'),
                               ('frontend-image-digest.txt', 'hookrelay-frontend'), ('keycloak-image-digest.txt', 'hookrelay-keycloak')):
                (release / name).write_text(f'ghcr.io/lord-lava/{repo}@sha256:' + digit * 64 + '\n')
        env = self.manifest_env()
        (self.state / 'staging.env').unlink(missing_ok=True)
        self.bash('make_env_file', env=dict(env, RC='v0.3.0'))  # the file the v0.3.0 deployment recorded
        return env, (self.state / 'staging.env').read_text()

    ENV_MOCKS = r"""
UPGRADE_FROM=v0.3.0
scp() { printf '%s\n' "$*" >> "$FAKE_LOG/scp.calls"; }
remote_script() { printf '%s\n' "$@" > "$FAKE_LOG/remote.args"; cat > "$FAKE_LOG/cas.sh"; }
"""

    def test_givenRecordedEnvironment_whenUpgradeEnvironmentBuilt_thenOnlyTheFourImageLinesChange(self):
        import hashlib
        env, recorded = self.upgrade_env()
        self.bash(self.ENV_MOCKS + 'upgrade_env_file', env=env)
        upgraded = (self.state / 'staging.env').read_text()
        changed = {a.split('=')[0] for a, b in zip(recorded.splitlines(), upgraded.splitlines()) if a != b}
        self.assertEqual(changed, {'HOOKRELAY_IMAGE', 'HOOKRELAY_POSTGRES_IMAGE', 'HOOKRELAY_FRONTEND_IMAGE', 'KEYCLOAK_IMAGE'})
        self.assertEqual(len(recorded.splitlines()), len(upgraded.splitlines()))
        self.assertNotIn('a' * 64, upgraded)
        self.assertEqual((self.state / 'superseded' / 'v0.3.0' / 'staging.env').read_text(), recorded)
        self.assertFalse((self.state / 'staging.env.next').exists())
        self.assertEqual(oct((self.state / 'staging.env').stat().st_mode & 0o777), '0o600')
        sha = lambda text: hashlib.sha256(text.encode()).hexdigest()
        self.assertEqual((self.root / 'remote.args').read_text().split(), ['hr-staging', sha(recorded), sha(upgraded), '38'])
        self.assertIn('hr-staging:staging.env', (self.root / 'scp.calls').read_text())
        # Resumed after the swap: the same file again, nothing else superseded.
        self.bash(self.ENV_MOCKS + 'upgrade_env_file', env=env)
        self.assertEqual((self.state / 'staging.env').read_text(), upgraded)
        self.assertEqual((self.root / 'remote.args').read_text().split(), ['hr-staging', sha(upgraded), sha(upgraded), '38'])
        self.assertEqual((self.state / 'superseded' / 'v0.3.0' / 'staging.env').read_text(), recorded)

    def test_givenRecordedEnvironmentOutsideThePolicy_whenUpgradeEnvironmentBuilt_thenRefusedAndNothingCopied(self):
        cases = {'missing image line': ('KEYCLOAK_IMAGE=', 'DROPPED='),
                 'unfinished key rotation': ('SIGNING_REENCRYPT_ON_STARTUP=false', 'SIGNING_REENCRYPT_ON_STARTUP=true'),
                 'malformed key version': ('SIGNING_KEY_VERSION=v1', 'SIGNING_KEY_VERSION=1'),
                 "another project's volume": ('HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data', 'HOOKRELAY_PG_VOLUME=other_postgres_data')}
        for name, (old, new) in cases.items():
            with self.subTest(case=name):
                env, recorded = self.upgrade_env()
                (self.state / 'staging.env').write_text(recorded.replace(old, new, 1))
                (self.root / 'scp.calls').unlink(missing_ok=True)
                self.bash(self.ENV_MOCKS + 'upgrade_env_file', success=False, env=env)
                self.assertFalse((self.root / 'scp.calls').exists())
                self.assertEqual((self.state / 'staging.env').read_text(), recorded.replace(old, new, 1))

    def run_cas(self, current, staged, old, new):
        """Runs the upgrade's real compare-and-swap host script against files in the test directory."""
        env, recorded = self.upgrade_env()
        self.bash(self.ENV_MOCKS + 'upgrade_env_file', env=env)
        host = Path(tempfile.mkdtemp(dir=self.root))
        target, copied = host / 'env.prod', host / 'staging.env'
        target.write_text(current); copied.write_text(staged)
        target.chmod(0o600)  # as root:600 on the host
        script = (self.root / 'cas.sh').read_text()
        self.assertIn('/opt/hookrelay/deploy/.env.prod', script)
        script = script.replace('/opt/hookrelay/deploy/.env.prod', str(target)).replace('/home/deploy/staging.env', str(copied))
        r = subprocess.run(['bash', '-c', script, 'remote-script', old, new, '38'], capture_output=True, text=True,
                           stdin=subprocess.DEVNULL, timeout=30)
        return r, target, copied

    def test_givenHostEnvironmentFile_whenSwapped_thenOnlyTheRecordedOrTheUpgradedFileIsAccepted(self):
        import hashlib
        if os.geteuid() != 0:
            self.skipTest('the host script installs the file owned by root; run the suite as root in the test container')
        sha = lambda text: hashlib.sha256(text.encode()).hexdigest()
        lines = ''.join(f'KEY_{i}=v\n' for i in range(38))
        old, new = lines.replace('KEY_0=v', 'KEY_0=old'), lines.replace('KEY_0=v', 'KEY_0=new')
        cases = {'recorded file on the host': (old, new, True, new), 'already upgraded': (new, new, True, new),
                 'changed on the host': (lines, new, False, lines), 'other file copied': (old, old, False, old)}
        for name, (current, staged, ok, final) in cases.items():
            with self.subTest(case=name):
                r, target, copied = self.run_cas(current, staged, sha(old), sha(new))
                self.assertEqual(r.returncode == 0, ok, r.stdout + r.stderr)
                self.assertEqual(target.read_text(), final)
                self.assertFalse(copied.exists())
                self.assertFalse(list(target.parent.glob('*.upgrade')))
                if ok:
                    self.assertEqual(oct(target.stat().st_mode & 0o777), '0o600')

    def test_givenV041HostAfterGameDay3_whenUpgradedToV043_thenEveryStepRunsInOrderAndTheStateMoves(self):
        # Given: the state of game day 3's deployment, and the host identity rotated since (P11)
        env = dict(self.legacy_state(rc='v0.4.1', rc_commit=V041, n1='v0.4.0', n1_commit=V040, schema='3', email_reply_to=REPLY_FIXTURE),
                   RC='v0.4.3', N1='v0.4.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE, HR_STAGING_HOST_RECIPIENT='age1' + 'f' * 58)

        # When
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', env=env)

        # Then: no email prerequisite is asked again; the dump comes before the state and the hosts change
        self.assertEqual(self.calls(r), self.upgrade_calls('begin', dump=False) + [
            'confirm hr-staging', 'dump begin', 'download', 'assert_release_hashes', 'build-env', 'checkout', 'env from=v0.4.1', 'receiver', 'deploy'])
        m = self.manifest()
        self.assertEqual((m['rc'], m['n1'], [h['rc'] for h in m['history']]), ('v0.4.3', 'v0.4.2', ['v0.4.1']))
        self.assertIn('manual steps of the release notes', r.stdout)

    def test_givenV043HostAfterTheLoadTrial_whenUpgradedToV044_thenEveryStepRunsInOrderAndTheStateMoves(self):
        # Given: the state the upgrade to v0.4.3 left; the load trial changed neither the environment file
        # nor an identity, so nothing about the host is asked
        env = dict(self.legacy_state(rc='v0.4.3', rc_commit=V043, n1='v0.4.2', n1_commit=V042, schema='3', email_reply_to=REPLY_FIXTURE),
                   RC='v0.4.4', N1='v0.4.3', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)

        # When
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', env=env)

        # Then
        self.assertEqual(self.calls(r), self.upgrade_calls('begin', dump=False) + [
            'dump begin', 'download', 'assert_release_hashes', 'build-env', 'checkout', 'env from=v0.4.3', 'receiver', 'deploy'])
        m = self.manifest()
        self.assertEqual((m['rc'], m['rc_commit'], m['n1'], m['n1_commit']), ('v0.4.4', V044, 'v0.4.3', V043))
        self.assertEqual([h['rc'] for h in m['history']], ['v0.4.3'])

    # ==================== GAME-DAY CHANGES BEFORE AN UPGRADE (GD-4, GD-6, P11) ====================

    RESTORED = 'hookrelay-prod_postgres_data-20261227T090556Z'

    def test_givenRotatedHostIdentity_whenUpgradeOrOperatorAddressChecked_thenAcceptedAndRecordedOnlyByTheUpgrade(self):
        # Given: P11 rotated the host identity after the deployment recorded its recipient
        rotated = 'age1' + 'f' * 58
        env = dict(self.legacy_state(), HR_STAGING_HOST_RECIPIENT=rotated)

        # When / Then: a normal run still refuses the state
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest revoke', success=False, env=env)
        self.assertIn('different inputs', r.stderr)
        # the operator's address can be recorded, and the upgrade begins
        moved = dict(env, HR_OPERATOR_IP='198.51.100.20')
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest operator-ip-write', env=moved)
        self.assertEqual(self.manifest()['host_recipient'], 'age1' + 'a' * 58)
        self.assertEqual(self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', env=moved).stdout.strip(), 'begin')
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=moved)
        self.assertEqual(self.manifest()['host_recipient'], rotated)
        self.assertEqual(self.manifest()['upgrade']['from']['host_recipient'], 'age1' + 'a' * 58)
        # from then on that identity belongs to the upgrade
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', success=False, env=dict(moved, HR_STAGING_HOST_RECIPIENT='age1' + 'a' * 58))
        self.assertIn('different inputs', r.stderr)

    def host_setting_script(self, env_text, volumes):
        """Runs the real remote script that reads the two settings a game day changes. volumes maps a
        Docker volume to (restore label, mount point)."""
        self.bash('remote_script() { [ "$1" = hr-staging ] && cat > "$FAKE_LOG/settings.sh"; return 1; }; reconcile_recorded_env x', success=False)
        host = Path(tempfile.mkdtemp(dir=self.root))
        (host / 'env').write_text(env_text)
        body = (self.root / 'settings.sh').read_text().replace('/opt/hookrelay/deploy/.env.prod', str(host / 'env'))
        fake = r"""
docker() {
    [ "$1 $2 $3" = 'volume inspect --format' ] || return 92
    python3 -I -c 'import json,os,sys; v=json.loads(os.environ["FIX_VOLUMES"]).get(sys.argv[2]); v or sys.exit(1); print(v[1] if "Mountpoint" in sys.argv[1] else v[0])' "$4" "$5"
}
"""
        return self.completed(subprocess.run(['bash', '-c', fake + body + self.COMPLETION, 'remote-script'], capture_output=True, text=True,
                                             timeout=30, stdin=subprocess.DEVNULL, env=dict(self.env, FIX_VOLUMES=json.dumps(volumes))))

    def test_givenHostSettings_whenRead_thenOnlyARestoredVolumeOnTheDataDiskAndAKeyVersionPass(self):
        disk = '/srv/hookrelay-data/docker/volumes/x/_data'
        restored = {self.RESTORED: ('restore-host.sh', disk)}
        text = lambda version='v3', volume=self.RESTORED: f'SIGNING_KEY_VERSION={version}\nHOOKRELAY_PG_VOLUME={volume}\n'
        cases = {'restored and rotated': (text(), restored, True), 'original volume': (text(volume='hookrelay-prod_postgres_data'), {'hookrelay-prod_postgres_data': ('<no value>', disk)}, True),
                 'volume without the restore label': (text(), {self.RESTORED: ('<no value>', disk)}, False),
                 'volume off the data disk': (text(), {self.RESTORED: ('restore-host.sh', '/var/lib/docker/volumes/x/_data')}, False),
                 'missing volume': (text(), {}, False), 'other volume name': (text(volume='other'), {'other': ('restore-host.sh', disk)}, False),
                 'malformed version': (text(version='v3;id'), restored, False), 'duplicate setting': (text() + 'SIGNING_KEY_VERSION=v3\n', restored, False)}
        for name, (env_text, volumes, ok) in cases.items():
            with self.subTest(case=name):
                r = self.host_setting_script(env_text, volumes)
                self.assertEqual(r.returncode == 0, ok, r.stdout + r.stderr)
                if ok:
                    self.assertEqual(r.stdout.split(), env_text.replace('SIGNING_KEY_VERSION=', '').replace('HOOKRELAY_PG_VOLUME=', '').split())

    def test_givenHostFileOfAGameDay_whenReconciled_thenOnlyThoseTwoLinesMayDifferAndNothingIsRecordedYet(self):
        import hashlib
        # Given: the file the deployment recorded, and the host's after GD-4's restore and GD-6's rotations
        _, recorded = self.upgrade_env()
        host = recorded.replace('SIGNING_KEY_VERSION=v1', 'SIGNING_KEY_VERSION=v3').replace(
            'HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data\n', f'HOOKRELAY_PG_VOLUME={self.RESTORED}\n')
        sha = lambda text: hashlib.sha256(text.encode()).hexdigest()
        mocks = f'remote_script() {{ cat >/dev/null; echo "v3 {self.RESTORED}"; }}\n'

        # When / Then
        self.bash(mocks + f'reconcile_recorded_env {sha(host)}')
        self.assertEqual((self.state / 'staging.env.reconciled').read_text(), host)
        self.assertEqual((self.state / 'staging.env').read_text(), recorded)
        r = self.bash(mocks + f'reconcile_recorded_env {sha(host + "EXTRA=1")}', success=False)
        self.assertIn('is not the one the deployment recorded', r.stderr)
        self.assertFalse((self.state / 'staging.env.reconciled').exists())

    def test_givenReconciledFile_whenAdopted_thenItBecomesTheRecordAndTheDeployedOneIsKept(self):
        (self.state / 'staging.env').write_text('DEPLOYED=1\n')
        self.bash('UPGRADE_FROM=v0.4.1; adopt_reconciled_env')
        self.assertFalse((self.state / 'superseded').exists())
        for _ in range(2):  # again after an interruption before the manifest names the candidate
            (self.state / 'staging.env.reconciled').write_text('RECONCILED=1\n')
            self.bash('UPGRADE_FROM=v0.4.1; adopt_reconciled_env')
        self.assertEqual((self.state / 'staging.env').read_text(), 'RECONCILED=1\n')
        self.assertEqual((self.state / 'superseded' / 'v0.4.1' / 'staging.env.deployed').read_text(), 'DEPLOYED=1\n')

    def test_givenGameDayChanges_whenUpgradeWouldBegin_thenTheOperatorConfirmsThemBeforeTheDumpAndAnyChange(self):
        # Given: a rotated identity and a reconciled environment file
        env = dict(self.legacy_state(), HR_STAGING_HOST_RECIPIENT='age1' + 'f' * 58)
        (self.state / 'staging.env').write_text('DEPLOYED=1\n')
        before, manifest = self.checkpoints(), (self.state / 'manifest.json').read_text()
        mocks = self.UPGRADE_MOCKS + r"""
assert_upgrade_hosts() { echo "CALL assert_upgrade_hosts $*"; printf 'RECONCILED=1\n' > "$STATE_DIR/staging.env.reconciled"; }
"""

        # When: refused
        r = self.bash(mocks + 'confirm() { echo "CALL confirm"; return 1; }\nupgrade_deployment', success=False, env=env)

        # Then
        self.assertEqual(self.calls(r), self.upgrade_calls('begin', dump=False) + ['confirm'])
        self.assertEqual((before, manifest), (self.checkpoints(), (self.state / 'manifest.json').read_text()))
        self.assertEqual((self.state / 'staging.env').read_text(), 'DEPLOYED=1\n')
        # and confirmed, both are recorded
        r = self.bash(mocks + 'confirm() { echo "CALL confirm"; }\nupgrade_deployment', env=env)
        self.assertEqual(self.calls(r)[len(self.upgrade_calls('begin', dump=False)):][:3], ['confirm', 'dump begin', 'download'])
        self.assertEqual((self.state / 'staging.env').read_text(), 'RECONCILED=1\n')
        self.assertEqual(self.manifest()['host_recipient'], 'age1' + 'f' * 58)

    def test_givenUnchangedHost_whenUpgradeWouldBegin_thenAStaleReconciledFileIsNotAdopted(self):
        # Given: a file an earlier, refused upgrade left; the host's file is the recorded one again
        import hashlib
        env = self.legacy_state()
        (self.state / 'staging.env').write_text('RECORDED=1\n')
        (self.state / 'staging.env.reconciled').write_text('STALE=1\n')
        sha = lambda p: hashlib.sha256(Path(p).read_bytes()).hexdigest()

        # When
        self.bash(self.HOST_STATE_MOCKS + f'UPGRADE_FROM_COMMIT={V030}; assert_upgrade_hosts begin',
                  env=dict(env, FIX_HEAD=V030, FIX_STORE_SHA=sha(env['HR_STAGING_STORE_FILE']), FIX_ENV_SHA=sha(self.state / 'staging.env')))

        # Then
        self.assertFalse((self.state / 'staging.env.reconciled').exists())

    def test_givenRestoredVolumeInTheRecord_whenLivePrerequisitesAsserted_thenThatVolumeIsInspected(self):
        # Given: a recorded file with GD-4's volume and GD-6's key version, §11 checkpointed
        env = self.staging_env(mutate=lambda text: text.replace('=hookrelay-prod_postgres_data\n', f'={self.RESTORED}\n').replace(
            'SIGNING_KEY_VERSION=v1', 'SIGNING_KEY_VERSION=v3'))
        self.checkpoint('11').write_text('2026-12-28T08:11:00Z PASS\n')
        mocks = r'''
ssh() { case "$*" in *sha256sum*) sha_file "$STATE_DIR/staging.env" ;; *'volume inspect'*) echo "$3" >> "$FAKE_LOG/volumes" ;; *) return 1 ;; esac; }
'''

        # When
        self.bash(mocks + 'assert_live_prereqs', env=env)

        # Then
        self.assertEqual((self.root / 'volumes').read_text(), f"sudo -n docker volume inspect '{self.RESTORED}' >/dev/null\n")

    # ==================== KEYCLOAK DUMP BEFORE AN UPGRADE (v0.4.2's mandatory step) ====================

    ORIGIN_KEYCLOAK = 'ghcr.io/lord-lava/hookrelay-keycloak@sha256:' + 'a' * 64
    NEW_KEYCLOAK = 'ghcr.io/lord-lava/hookrelay-keycloak@sha256:' + 'b' * 64

    def test_givenRefusedKeycloakDump_whenUpgradeWouldBegin_thenTheStateIsByteIdentical(self):
        # Given
        env = self.legacy_state()
        before, manifest = self.checkpoints(), (self.state / 'manifest.json').read_text()

        # When
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=dict(env, FAIL_DUMP='1'))

        # Then
        self.assertEqual(self.calls(r), self.upgrade_calls('begin'))
        self.assertEqual(before, self.checkpoints())
        self.assertEqual(manifest, (self.state / 'manifest.json').read_text())
        self.assertFalse((self.state / 'superseded').exists())

    def dump_on_host(self, *, stamp='none', sha='none', image=None, unlocked=True, job='ok', dumps=(), running='true', ids='kc-id'):
        """Runs the real remote script of require_keycloak_dump. host-state.py run logical-dump writes a dump
        of the current second; dumps are earlier (stamp, content) files. Returns the result and the
        backup directory."""
        (self.state / 'staging.env').write_text(f'KEYCLOAK_IMAGE={self.ORIGIN_KEYCLOAK}\n')
        self.bash('remote_script() { [ "$1" = hr-staging ] && cat > "$FAKE_LOG/dump.sh"; return 1; }; UPGRADE_FROM=v0.4.1; require_keycloak_dump begin',
                  success=False)
        host = Path(tempfile.mkdtemp(dir=self.root))
        backups = host / 'backups'
        backups.mkdir()
        import hashlib
        for old_stamp, content in dumps:
            (backups / f'keycloak-{old_stamp}.dump.age').write_text(content)
            (backups / f'hookrelay-{old_stamp}.sha256').write_text(
                f'{hashlib.sha256(content.encode()).hexdigest()}  keycloak-{old_stamp}.dump.age\n')
        body = (self.root / 'dump.sh').read_text()
        self.assertEqual(1, body.count('/var/backups/hookrelay'))
        body = body.replace('/var/backups/hookrelay', str(backups))
        fake = r"""
cd() { if [ "$1" = /opt/hookrelay ]; then builtin cd "$FAKE_HOST"; else builtin cd "$@"; fi; }
docker() {
    case "$*" in
        "ps --all --quiet"*project=hookrelay-prod*service=keycloak*) printf '%s' "${FIX_IDS-kc-id}" ;;
        "inspect --format {{.Config.Image}} kc-id") echo "$FIX_IMAGE" ;;
        "inspect --format {{.State.Running}} kc-id") echo "$FIX_RUNNING" ;;
        *) echo "unexpected docker: $*" >&2; return 92 ;;
    esac
}
"""
        (host / 'deploy' / 'bin').mkdir(parents=True)
        tool = host / 'deploy' / 'bin' / 'host-state.py'
        tool.write_text(r"""#!/usr/bin/env bash
set -eu
case "$*" in
    status) echo "host: $FIX_HOST" ;;
    'run logical-dump')
        echo ran >> "$FAKE_HOST/jobs"
        echo 'pg-dump: wrote a dump'
        [ "$FIX_JOB" != fails ] || exit 1
        [ "$FIX_JOB" != no-keycloak ] || exit 0
        stamp=$(date -u +%Y%m%dT%H%M%SZ)
        printf 'fresh' > "$FAKE_BACKUPS/keycloak-$stamp.dump.age"
        cd "$FAKE_BACKUPS"
        sha256sum "keycloak-$stamp.dump.age" > "hookrelay-$stamp.sha256"
        [ "$FIX_JOB" != altered ] || printf 'other' > "keycloak-$stamp.dump.age" ;;
    *) exit 92 ;;
esac
""")
        tool.chmod(0o755)
        r = subprocess.run(['bash', '-c', fake + body + self.COMPLETION, 'remote-script', self.ORIGIN_KEYCLOAK, stamp, sha], capture_output=True,
                           text=True, timeout=30, stdin=subprocess.DEVNULL,
                           env=dict(self.env, FAKE_HOST=str(host), FAKE_BACKUPS=str(backups), FIX_IMAGE=image or self.ORIGIN_KEYCLOAK,
                                    FIX_RUNNING=running, FIX_JOB=job, FIX_IDS=ids,
                                    FIX_HOST='unlocked at 2026-12-28T08:00:00Z' if unlocked else 'LOCKED; booted 2026-12-28T07:00:00Z'))
        return self.completed(r), host

    @staticmethod
    def hours_ago(hours):
        return time.strftime('%Y%m%dT%H%M%SZ', time.gmtime(time.time() - hours * 3600))

    def test_givenUnlockedHostWithTheEarlierKeycloak_whenDumpRequired_thenANewDumpIsTakenAndNamed(self):
        # Given: a dump of an hour ago does not count when a new one can be taken
        old = self.hours_ago(1)

        # When
        r, host = self.dump_on_host(dumps=[(old, 'old')])

        # Then: only the result line is on standard output
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertRegex(r.stdout, r'^\d{8}T\d{6}Z [0-9a-f]{64}\n$')
        self.assertNotIn(old, r.stdout)
        self.assertEqual((host / 'jobs').read_text(), 'ran\n')

    def test_givenDumpThatFailedOrIsNotKeycloaks_whenDumpRequired_thenTheUpgradeIsRefused(self):
        for job in ('fails', 'no-keycloak', 'altered'):
            with self.subTest(job=job):
                r, _ = self.dump_on_host(job=job, dumps=[(self.hours_ago(1), 'old')])
                self.assertNotEqual(r.returncode, 0, r.stdout)
                self.assertEqual(r.stdout, '')

    def test_givenLockedHost_whenDumpRequired_thenOnlyTheRecordedDumpPasses(self):
        import hashlib
        recent, old = self.hours_ago(2), self.hours_ago(30)
        sha = hashlib.sha256(b'kept').hexdigest()
        cases = {'nothing recorded': (dict(), 75), 'recorded two hours ago': (dict(stamp=recent, sha=sha), 0),
                 'recorded 30 hours ago (the operator confirms it)': (dict(stamp=old, sha=sha), 0),
                 'recorded, then altered': (dict(stamp=recent, sha='0' * 64), 1)}
        for name, (recorded, status) in cases.items():
            with self.subTest(case=name):
                r, host = self.dump_on_host(unlocked=False, dumps=[(recent, 'kept'), (old, 'kept')], **recorded)
                self.assertEqual(r.returncode, status, r.stdout + r.stderr)
                self.assertFalse((host / 'jobs').exists())

    def test_givenKeycloakAlreadyOnAnotherImage_whenDumpRequired_thenOnlyTheRecordedDumpCountsAndNoneIsTaken(self):
        import hashlib
        old = self.hours_ago(30)
        sha = hashlib.sha256(b'kept').hexdigest()
        other, gone, two = dict(image=self.NEW_KEYCLOAK), dict(ids=''), dict(ids='kc-id\nother')
        for name, recorded, status in (('recorded', dict(other, stamp=old, sha=sha), 0), ('not recorded', other, 1),
                                       ('no container, recorded', dict(gone, stamp=old, sha=sha), 0),
                                       ('no container, not recorded', gone, 1),
                                       ('two containers of an interrupted recreation, recorded', dict(two, stamp=old, sha=sha), 0),
                                       ('two containers, not recorded', two, 1)):
            with self.subTest(case=name):
                r, host = self.dump_on_host(dumps=[(old, 'kept')], **recorded)
                self.assertEqual(r.returncode, status, r.stdout + r.stderr)
                self.assertFalse((host / 'jobs').exists())

    def test_givenUnlockedHostWithoutARunningKeycloak_whenDumpRequired_thenRefused(self):
        r, host = self.dump_on_host(running='false')
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse((host / 'jobs').exists())

    DUMP_MOCKS = r"""
UPGRADE_FROM=v0.4.1
remote_script() { cat >/dev/null; printf '%s\n' "$*" >> "$FAKE_LOG/remote.calls"; [ "${FIX_STATUS:-0}" = 0 ] || return "$FIX_STATUS"; printf '%s\n' "$FIX_RESULT"; }
verify_logical_backups() { echo "CALL readable $*"; [ -z "${FAIL_READABLE:-}" ] || return 1; }
"""

    def recorded_images(self):
        postgres = 'ghcr.io/lord-lava/hookrelay-postgres@sha256:' + 'a' * 64
        (self.state / 'staging.env').write_text(f'HOOKRELAY_POSTGRES_IMAGE={postgres}\nKEYCLOAK_IMAGE={self.ORIGIN_KEYCLOAK}\n')
        return postgres

    def test_givenNewDump_whenDumpRequired_thenItIsReadOffTheHostAndThenRecorded(self):
        # Given
        postgres, result = self.recorded_images(), f'20261228T100000Z {"c" * 64}'

        # When: the off-host check fails, then passes
        self.bash(self.DUMP_MOCKS + 'require_keycloak_dump begin', success=False, env=dict(FIX_RESULT=result, FAIL_READABLE='1'))
        self.assertFalse((self.state / 'keycloak-dump').exists())
        r = self.bash(self.DUMP_MOCKS + 'require_keycloak_dump begin', env=dict(FIX_RESULT=result))

        # Then
        self.assertEqual(self.calls(r), [f'readable {postgres} 20261228T100000Z'])
        self.assertEqual((self.state / 'keycloak-dump').read_text(), f'v0.4.1 {result}\n')
        self.assertEqual(oct((self.state / 'keycloak-dump').stat().st_mode & 0o777), '0o600')
        self.assertEqual((self.root / 'remote.calls').read_text().splitlines()[-1], f'hr-staging {self.ORIGIN_KEYCLOAK} none none')

    def test_givenRecordedDump_whenUpgradeResumes_thenItIsCheckedAgainstTheOriginsImageAndNotReadAgain(self):
        # Given: §11 already replaced the recorded environment file; the earlier one is superseded
        self.recorded_images()
        (self.state / 'superseded' / 'v0.4.1').mkdir(parents=True)
        (self.state / 'staging.env').rename(self.state / 'superseded' / 'v0.4.1' / 'staging.env')
        (self.state / 'staging.env').write_text(f'KEYCLOAK_IMAGE={self.NEW_KEYCLOAK}\n')
        result = f'{self.hours_ago(2)} {"c" * 64}'
        (self.state / 'keycloak-dump').write_text(f'v0.4.1 {result}\n')

        # When
        r = self.bash(self.DUMP_MOCKS + 'require_keycloak_dump resume', env=dict(FIX_RESULT=result))

        # Then
        self.assertEqual(self.calls(r), [])
        self.assertEqual((self.root / 'remote.calls').read_text(), f'hr-staging {self.ORIGIN_KEYCLOAK} {result}\n')

    def test_givenRecordedDumpOlderThanADay_whenUpgradeResumes_thenTheOperatorMustConfirmIt(self):
        self.recorded_images()
        result = f'{self.hours_ago(30)} {"c" * 64}'
        (self.state / 'keycloak-dump').write_text(f'v0.4.1 {result}\n')
        for answer, ok in (('YES', True), ('no', False)):
            with self.subTest(answer=answer):
                r = self.bash(self.DUMP_MOCKS + f'require_keycloak_dump resume <<< {answer}', success=ok, env=dict(FIX_RESULT=result))
                self.assertIn('more than 24 hours ago', r.stderr)

    def test_givenLockedHostOrDumpOfAnotherUpgrade_whenDumpRequired_thenRefusedWithTheNextStep(self):
        self.recorded_images()
        r = self.bash(self.DUMP_MOCKS + 'require_keycloak_dump begin', success=False, env=dict(FIX_STATUS='75'))
        self.assertIn('unlock hr-staging with v0.4.1', r.stderr)
        # An earlier upgrade's record never counts, and a new upgrade starts without one
        (self.state / 'keycloak-dump').write_text(f'v0.3.2 20261216T094700Z {"c" * 64}\n')
        self.bash(self.DUMP_MOCKS + 'require_keycloak_dump resume', success=False, env=dict(FIX_STATUS='75'))
        self.assertEqual((self.root / 'remote.calls').read_text().splitlines()[-1], f'hr-staging {self.ORIGIN_KEYCLOAK} none none')

    # ==================== DOCKER DROP-IN OF AN UPGRADE (v0.4.3's mandatory step 1) ====================

    DROP_IN = '/etc/systemd/system/docker.service.d/hookrelay-egress.conf'

    def docker_drop_in(self, checkout, installed=None, **fixtures):
        """Runs the real remote script of install_docker_drop_in with its two paths in the test directory
        and a fake systemctl that knows a changed drop-in only after daemon-reload. Returns the result,
        the installed file and the systemctl calls."""
        self.bash('remote_script() { [ "$1" = hr-staging ] && cat > "$FAKE_LOG/drop-in.sh"; }; install_docker_drop_in')
        host = Path(tempfile.mkdtemp(dir=self.root))
        source, target = host / 'docker-requires-egress.conf', host / 'docker.service.d' / 'hookrelay-egress.conf'
        source.write_text(checkout)
        if installed is not None:
            target.parent.mkdir()
            target.write_text(installed)
        body = (self.root / 'drop-in.sh').read_text()
        self.assertEqual(1, body.count(self.DROP_IN))
        body = body.replace(self.DROP_IN, str(target)).replace('/opt/hookrelay/deploy/egress/docker-requires-egress.conf', str(source))
        fake = r"""
systemctl() {
    printf '%s\n' "$*" >> "$FAKE_HOST/systemctl"
    case "$*" in
        daemon-reload) [ -z "${FIX_RELOAD_FAILS:-}" ] || return 1; touch "$FAKE_HOST/reloaded" ;;
        'show docker.service --property=DropInPaths --value') echo "${FIX_DROP_INS-$FAKE_TARGET}" ;;
        'show docker.service --property=NeedDaemonReload --value') if [ -e "$FAKE_HOST/reloaded" ]; then echo no; else echo yes; fi ;;
        'show docker.service --property=TimeoutStopUSec --value') echo "${FIX_STOP:-2min 30s}" ;;
        *) echo "unexpected systemctl: $*" >&2; return 92 ;;
    esac
}
"""
        r = self.completed(subprocess.run(['bash', '-c', fake + body + self.COMPLETION, 'remote-script'], capture_output=True, text=True, timeout=30,
                                          stdin=subprocess.DEVNULL, env=dict(self.env, FAKE_HOST=str(host), FAKE_TARGET=str(target), **fixtures)))
        calls = (host / 'systemctl').read_text().splitlines() if (host / 'systemctl').exists() else []
        return r, target, calls

    DROP_IN_V041 = '[Service]\nExecStartPre=/usr/sbin/nft list table inet hookrelay_egress\n'
    DROP_IN_V043 = DROP_IN_V041 + 'TimeoutStopSec=150\n'

    def test_givenOlderOrMissingDropIn_whenInstalledForAnUpgrade_thenTheCheckoutsIsLoadedWithoutARestart(self):
        for name, installed in (('v0.4.1 drop-in', self.DROP_IN_V041), ('no drop-in', None), ('already current', self.DROP_IN_V043)):
            with self.subTest(case=name):
                # Given / When
                r, target, calls = self.docker_drop_in(self.DROP_IN_V043, installed)

                # Then
                self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
                self.assertEqual(target.read_text(), self.DROP_IN_V043)
                self.assertEqual(oct(target.stat().st_mode & 0o777), '0o644')
                self.assertEqual(calls[0], 'daemon-reload')
                self.assertFalse([call for call in calls if 'restart' in call or 'stop ' in call or 'start ' in call])

    def test_givenDropInWithoutAStopTimeout_whenInstalledForAnUpgrade_thenOnlyItsLoadingIsChecked(self):
        r, _, calls = self.docker_drop_in(self.DROP_IN_V041, None, FIX_STOP='1min 30s')
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertNotIn('show docker.service --property=TimeoutStopUSec --value', calls)

    def test_givenDropInThatSystemdDoesNotApply_whenInstalledForAnUpgrade_thenTheUpgradeFails(self):
        cases = {'stop timeout not applied': (self.DROP_IN_V043, dict(FIX_STOP='1min 30s'), 'stop timeout'),
                 'drop-in not loaded': (self.DROP_IN_V043, dict(FIX_DROP_INS=''), 'not loaded'),
                 'daemon-reload fails': (self.DROP_IN_V043, dict(FIX_RELOAD_FAILS='1'), ''),
                 'another stop timeout than this runner knows': (self.DROP_IN_V041 + 'TimeoutStopSec=300\n', {}, 'reviewed runner change')}
        for name, (checkout, fixtures, reason) in cases.items():
            with self.subTest(case=name):
                r, _, _ = self.docker_drop_in(checkout, self.DROP_IN_V041, **fixtures)
                self.assertNotEqual(r.returncode, 0, r.stdout)
                self.assertIn(reason, r.stderr)

    # ==================== CADDY CONFIGURATION AFTER AN UPGRADE (R9.2-D2 follow-up) ====================

    # Prepended to the real remote script: the checkout lives in FAKE_ROOT. docker compose config prints
    # the bind mounts of the checkout's Caddy files (a directory mount with FIX_DIRECTORY_MOUNT); exec -T
    # caddy sha256sum hashes the files the running Caddy mounted (FAKE_ROOT/mounted; a failure when one is
    # absent); the recreation mounts the checkout's files again unless FIX_STALE is set, and fails with
    # FIX_RECREATE_FAILS. Calls go to FAKE_LOG/docker.
    CADDY_FAKES = r"""
cd() { builtin cd "$FAKE_ROOT"; }
docker() {
    printf '%s\n' "$*" >> "$FAKE_LOG/docker"
    [ "$1" = compose ] || return 90
    shift
    while [ "$1" = --env-file ] || [ "$1" = -f ]; do shift 2; done
    case "$*" in
        'config --format json') python3 -I -c 'import json,os
root=os.environ["FAKE_ROOT"]
binds=[{"type":"bind","source":root+"/deploy/caddy/"+n,"target":"/etc/caddy/"+n,"read_only":True} for n in ("Caddyfile","hookrelay-site.caddy")]
if os.environ.get("FIX_DIRECTORY_MOUNT"): binds=[{"type":"bind","source":root+"/deploy/caddy","target":"/etc/caddy"}]
print(json.dumps({"services":{"caddy":{"volumes":binds+[{"type":"volume","source":"caddy_data","target":"/data"}]}}}))' ;;
        'exec -T caddy sha256sum '*)
            shift 4
            local target
            for target in "$@"; do
                [ -f "$FAKE_ROOT/mounted/${target##*/}" ] || return 1
                printf '%s  %s\n' "$(sha256sum < "$FAKE_ROOT/mounted/${target##*/}" | cut -d ' ' -f 1)" "$target"
            done ;;
        'up --detach --wait --wait-timeout 300 --no-deps --force-recreate caddy')
            [ -z "${FIX_RECREATE_FAILS:-}" ] || return 1
            [ -n "${FIX_STALE:-}" ] || command cp "$FAKE_ROOT"/deploy/caddy/* "$FAKE_ROOT/mounted/" ;;
        *) echo "unexpected fake docker call: $*" >&2; return 92 ;;
    esac
}
"""

    def caddy_on_host(self, mounted, deploy_applies=False, **fixtures):
        """Runs the real remote script of apply_caddy_configuration_on_host against a checkout whose two
        Caddy files are the release's, with a running Caddy that mounted mounted (name -> content). With
        deploy_applies the checkout's deploy.sh defines apply_caddy_configuration (v0.4.1 and later).
        Returns the result and the recreations of Caddy."""
        self.bash('remote_script() { [ "$1" = hr-staging ] && cat > "$FAKE_LOG/caddy.sh"; }; apply_caddy_configuration_on_host')
        host = Path(tempfile.mkdtemp(dir=self.root))
        (host / 'deploy' / 'caddy').mkdir(parents=True)
        (host / 'deploy' / 'bin').mkdir(parents=True)
        (host / 'mounted').mkdir()
        for name in ('Caddyfile', 'hookrelay-site.caddy'):
            (host / 'deploy' / 'caddy' / name).write_text(f'# {name} of the release\n')
        (host / 'deploy' / 'bin' / 'deploy.sh').write_text(
            '#!/usr/bin/env bash\n' + ('apply_caddy_configuration() {\n\t:\n}\n' if deploy_applies else ''))
        for name, content in mounted.items():
            (host / 'mounted' / name).write_text(content)
        (self.root / 'docker').unlink(missing_ok=True)
        # The host's deployment lock, here a file of the test.
        body = (self.root / 'caddy.sh').read_text()
        self.assertEqual(1, body.count('/run/lock/hookrelay-deploy.lock'))
        body = body.replace('/run/lock/hookrelay-deploy.lock', str(host / 'deploy.lock'))
        result = subprocess.run(['bash', '-c', self.CADDY_FAKES + body + self.COMPLETION, 'remote-script'],
                                env=dict(self.env, FAKE_ROOT=str(host), **fixtures), capture_output=True, text=True,
                                timeout=60, stdin=subprocess.DEVNULL)
        calls = (self.root / 'docker').read_text().splitlines() if (self.root / 'docker').exists() else []
        return self.completed(result), [call for call in calls if '--force-recreate caddy' in call]

    RELEASE_CADDY = {'Caddyfile': '# Caddyfile of the release\n', 'hookrelay-site.caddy': '# hookrelay-site.caddy of the release\n'}
    EARLIER_CADDY = dict(RELEASE_CADDY, **{'hookrelay-site.caddy': '# earlier\n'})

    def test_givenCaddyWithTheReleasesFiles_whenAppliedAfterAnUpgrade_thenItIsNotRecreated(self):
        for deploy_applies in (False, True):
            with self.subTest(deploy_applies=deploy_applies):
                # Given / When: the running Caddy mounted the release's files
                r, recreations = self.caddy_on_host(dict(self.RELEASE_CADDY), deploy_applies)

                # Then
                self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
                self.assertIn("Caddy runs the checkout's configuration files", r.stdout)
                self.assertEqual(recreations, [])

    def test_givenEarlierCandidateLeftOtherCaddyFiles_whenAppliedAfterAnUpgrade_thenItIsRecreatedAndVerified(self):
        cases = {'a changed site file': self.EARLIER_CADDY,
                 'a file the container no longer shows': {'Caddyfile': self.RELEASE_CADDY['Caddyfile']},
                 'Caddy not running': {}}
        for name, mounted in cases.items():
            with self.subTest(case=name):
                # Given / When: a candidate whose deploy.sh does not apply Caddy's files
                r, recreations = self.caddy_on_host(mounted)

                # Then
                self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
                self.assertEqual(len(recreations), 1, recreations)
                self.assertIn("Caddy recreated with the checkout's configuration files", r.stdout)

    def test_givenDeployShThatAppliesCaddyLeftOtherFiles_whenAppliedAfterAnUpgrade_thenTheUpgradeFailsWithoutRecreating(self):
        # Given / When: the candidate's deploy.sh has apply_caddy_configuration, yet Caddy runs other files
        r, recreations = self.caddy_on_host(self.EARLIER_CADDY, deploy_applies=True)

        # Then: its defect is reported, not hidden by a recreation
        self.assertNotEqual(r.returncode, 0, r.stdout)
        self.assertIn('its apply_caddy_configuration failed to apply them', r.stderr)
        self.assertEqual(recreations, [])

    def test_givenCaddyStillWithoutTheReleasesFilesOrNotStarting_whenAppliedAfterAnUpgrade_thenTheUpgradeFails(self):
        cases = {'stale after recreation': (dict(FIX_STALE='1'), "the recreated Caddy has not mounted the checkout's configuration files"),
                 'recreation fails': (dict(FIX_RECREATE_FAILS='1'), None)}
        for name, (fixture, message) in cases.items():
            with self.subTest(case=name):
                # Given / When
                r, recreations = self.caddy_on_host(self.EARLIER_CADDY, **fixture)

                # Then
                self.assertNotEqual(r.returncode, 0, r.stdout)
                self.assertEqual(len(recreations), 1, recreations)
                self.assertNotIn('Caddy recreated', r.stdout)
                if message:
                    self.assertIn(message, r.stderr)

    def test_givenUnreadableCaddyMounts_whenAppliedAfterAnUpgrade_thenTheUpgradeFailsBeforeRecreating(self):
        # Given / When: compose.prod.yml mounts a directory instead of the configuration files
        r, recreations = self.caddy_on_host(dict(self.RELEASE_CADDY), FIX_DIRECTORY_MOUNT='1')

        # Then
        self.assertNotEqual(r.returncode, 0, r.stdout)
        self.assertIn("the caddy service's configuration mounts could not be read", r.stderr)
        self.assertEqual(recreations, [])

    def test_givenAnotherDeploymentHoldingTheLock_whenAppliedAfterAnUpgrade_thenRefusedWithoutRecreating(self):
        # Given: the remote script, with the deployment lock held by another process
        self.bash('remote_script() { [ "$1" = hr-staging ] && cat > "$FAKE_LOG/caddy.sh"; }; apply_caddy_configuration_on_host')
        lock = self.root / 'held.lock'
        body = (self.root / 'caddy.sh').read_text().replace('/run/lock/hookrelay-deploy.lock', str(lock))
        holder = subprocess.Popen(['flock', str(lock), 'sleep', '30'])
        try:
            time.sleep(0.5)

            # When
            r = subprocess.run(['bash', '-c', self.CADDY_FAKES + body, 'remote-script'],
                               env=dict(self.env, FAKE_ROOT=str(self.root)), capture_output=True, text=True,
                               timeout=60, stdin=subprocess.DEVNULL)
        finally:
            holder.kill()
            holder.wait()

        # Then
        self.assertNotEqual(r.returncode, 0, r.stdout)
        self.assertIn('another deployment is running', r.stderr)

    def test_givenUpgradeDeploy_whenRun_thenTheFirewallIsReloadedTheHostUnlockedWithoutDeferringAndSection13Checked(self):
        (self.fakes / 'age-keygen').write_text('#!/usr/bin/env bash\n[ "$1" = -y ] && exec cat "$2"\n')
        (self.fakes / 'age-keygen').chmod(0o755)
        env = self.valid_inputs()
        (self.root / 'host.agekey').write_text(env['HR_STAGING_HOST_RECIPIENT'] + '\n')
        mocks = r"""
UPGRADE_FROM=v0.3.0
confirm() { echo "CALL confirm $1"; }
remote_script() { cat > "$FAKE_LOG/reload.sh"; echo CALL reload; }
ssh() { echo "CALL ssh $*"; cat > "$FAKE_LOG/unlock.stdin"; }
apply_caddy_configuration_on_host() { echo CALL caddy; }
install_docker_drop_in() { echo CALL drop-in; }
install_upgrade_store() { echo CALL store; }
verify_egress() { echo "CALL egress $*"; }
verify_section13() { echo CALL section13; }
verify_first_start() { echo CALL first-start; }
"""
        r = self.bash(mocks + 'upgrade_unlock_and_deploy', env=env)
        calls = self.calls(r)
        # Follow-up of R9.2-D2: Caddy's configuration is applied after the deployment, before §13's edge checks.
        # A candidate without email: the store is already the host's (checked), and no email egress check runs.
        self.assertEqual([c.split()[0] for c in calls], ['confirm', 'reload', 'ssh', 'drop-in', 'store', 'ssh', 'caddy', 'section13'])
        self.assertIn('from v0.3.0 to v0.3.2', calls[0])
        self.assertIn('SECOND SSH session', calls[0])
        self.assertEqual(calls[2], 'ssh -n hr-staging true')
        self.assertEqual(calls[5], 'ssh hr-staging sudo -n /opt/hookrelay/deploy/bin/unlock.sh')
        reload = (self.root / 'reload.sh').read_text()
        self.assertIn('systemctl reload hookrelay-egress', reload)
        self.assertIn('load-egress-policy.sh --verify-loaded', reload)
        self.assertEqual((self.root / 'unlock.stdin').read_text(), env['HR_STAGING_HOST_RECIPIENT'] + '\n')

    def test_givenUpgradeArgument_whenMainParses_thenOnlyTheBareOptionIsAccepted(self):
        r = subprocess.run(['bash', str(SCRIPT), '--upgrade', 'extra'], env=self.env, capture_output=True, text=True, timeout=10)
        self.assertEqual(r.returncode, 2, r.stderr)
        r = subprocess.run(['bash', str(SCRIPT), '--upgrade'], env=self.env, capture_output=True, text=True, timeout=10)
        self.assertEqual(r.returncode, 1)
        self.assertIn('set GD_LOCAL to the directory the deployment used', r.stderr)
        r = subprocess.run(['bash', str(SCRIPT), '--help'], env=self.env, capture_output=True, text=True, timeout=10)
        self.assertIn('--upgrade', r.stdout)

    def test_givenUpgradeInProgress_whenStatusShown_thenTheCandidateAndTheUpgradeAreNamed(self):
        env = self.legacy_state()
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=env)
        r = subprocess.run(['bash', str(SCRIPT), '--status'], env=self.env, capture_output=True, text=True, timeout=10)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('Candidate: v0.3.2 (N-1 v0.3.1)', r.stdout)
        self.assertIn('Upgrade from v0.3.0 in progress', r.stdout)
        self.assertNotIn('192.0.2.10', r.stdout)

    # ==================== REVIEW FOLLOW-UP TESTS (v0.3.2) ====================

    def test_givenFailingReadOnlyCheck_whenUpgradeWouldBegin_thenTheStateIsByteIdentical(self):
        env = self.legacy_state()
        before, manifest = self.checkpoints(), (self.state / 'manifest.json').read_text()
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=dict(env, FAIL_HOSTS='1'))
        self.assertEqual(self.calls(r), self.upgrade_calls('begin', dump=False))
        self.assertEqual(before, self.checkpoints())
        self.assertEqual(manifest, (self.state / 'manifest.json').read_text())
        self.assertFalse((self.state / 'superseded').exists())
        self.assertNotIn('step=upgrade status=STARTED', (self.state / 'deploy.log').read_text())

    def test_givenUpgradeInProgressWithAMissingCarriedSection_whenResumed_thenRefusedBeforeAnyCheck(self):
        env = self.legacy_state()
        self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=dict(env, FAIL_ENV='1'))
        self.checkpoint('17').unlink()
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=env)
        self.assertIn('§17 has no checkpoint', r.stderr)
        self.assertEqual(self.calls(r), [])

    def test_givenRotatedStoreAndNewOperatorAddress_whenAddressRecordedThenUpgraded_thenNoModeDeadlocks(self):
        env = dict(self.legacy_state(store_sha256='0' * 64), HR_OPERATOR_IP='198.51.100.20')
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', success=False, env=env)
        self.assertIn('--update-operator-ip', r.stderr)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest operator-ip-check', env=env)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest operator-ip-write', env=env)
        self.assertEqual(self.manifest(), dict(json.loads(self.legacy_manifest), operator_ip='198.51.100.20'))
        # With the address recorded, neither the rotated store nor the older candidate blocks a mode.
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest revoke', env=env)
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', env=env)
        self.assertEqual(r.stdout.strip(), 'begin')

    def test_givenRecordedCheckout_whenLivePrerequisitesAsserted_thenTheHostMustRunRcsPinnedCommit(self):
        for tag, digit in (('v0.3.2', 'b'), ('v0.3.1', 'c')):
            release = self.root / f'release-{tag}'
            release.mkdir()
            for name in ('image-digest.txt', 'postgres-image-digest.txt', 'keycloak-image-digest.txt', 'frontend-image-digest.txt'):
                (release / name).write_text(f'{digit}-{name}\n')
        self.checkpoint('07').write_text('2026-12-14T08:07:00Z PASS\n')
        installed = ''.join(f'b-{n}\n' for n in ('image-digest.txt', 'postgres-image-digest.txt', 'keycloak-image-digest.txt',
                                                  'frontend-image-digest.txt')) + 'c-image-digest.txt\n'
        mocks = r"""
ssh() {
    case "$*" in
        *rev-parse*) echo "$FIX_HEAD" ;;
        *status*) : ;;
        *"sudo -n cat"*) printf '%s' "$FIX_INSTALLED" ;;
        *) echo "unexpected ssh: $*" >&2; return 1 ;;
    esac
}
"""
        for head, ok in ((V032, True), (V031, False), (V030, False)):
            with self.subTest(head=head[:8]):
                self.bash(mocks + 'assert_live_prereqs', success=ok, env=dict(FIX_HEAD=head, FIX_INSTALLED=installed))

    RELEASE_GATE_MOCKS = MANIFEST_MOCKS + r"""
cosign() { echo 'cosign: v3.1.6'; }
gh() {
    case "$1 $2" in
        "run list") printf '%s\n' "$FIX_RUNS" ;;
        "release view")
            if [ "$3" = "${FIX_UNPUBLISHED:-}" ]; then printf '{"tagName":"%s","isDraft":false,"publishedAt":null}\n' "$3"
            else printf '{"tagName":"%s","isDraft":false,"publishedAt":"2026-12-14T17:53:28Z"}\n' "$3"; fi ;;
        *) echo "unexpected gh: $*" >&2; return 1 ;;
    esac
}
download_release() { echo "CALL download_release $1"; mkdir -p "$2"; }
release_hashes() { :; }
"""

    @staticmethod
    def release_runs(*tags):
        commits = {'v0.3.0': V030, 'v0.3.1': V031, 'v0.3.2': V032, 'v0.4.0': V040, 'v0.4.1': V041, 'v0.4.2': V042,
                   'v0.4.3': V043, 'v0.4.4': V044}
        return json.dumps([dict(status='completed', conclusion='success', headSha=commits[t], event='push', headBranch=t)
                           for t in tags])

    def test_givenRollbackOrCandidateGateFails_whenReleasesDownloaded_thenRefusedBeforeAnyDownload(self):
        good = dict(FIX_RUNS=self.release_runs('v0.3.1', 'v0.3.2'))
        r = self.bash(self.RELEASE_GATE_MOCKS + 'download_and_verify_releases', env=good)
        self.assertEqual(self.calls(r), ['download_release v0.3.2', 'download_release v0.3.1'])
        self.assertEqual((self.root / 'release-v0.3.2' / 'rc-commit.txt').read_text(), V032 + '\n')
        cases = {
            'no N1 tag-push run': dict(FIX_RUNS=self.release_runs('v0.3.2')),
            'no RC tag-push run': dict(FIX_RUNS=self.release_runs('v0.3.1')),
            'N1 tag moved': dict(good, FIX_MOVED_TAG='v0.3.1'),
            'RC tag moved': dict(good, FIX_MOVED_TAG='v0.3.2'),
            'RC not published': dict(good, FIX_UNPUBLISHED='v0.3.2'),
            'N1 not published': dict(good, FIX_UNPUBLISHED='v0.3.1'),
        }
        for name, env in cases.items():
            with self.subTest(case=name):
                r = self.bash(self.RELEASE_GATE_MOCKS + 'download_and_verify_releases', success=False, env=env)
                self.assertEqual(self.calls(r), [])

    def test_givenRollbackGateFails_whenPreflightRuns_thenRefusedBeforeTheOperatorConfirms(self):
        (self.fakes / 'jq').write_text('#!/bin/sh\ncat >/dev/null\nexit 0\n')  # the account check only
        (self.fakes / 'jq').chmod(0o755)
        mocks = self.RELEASE_GATE_MOCKS + r"""
az() {
    case "$*" in
        *"group show"*) echo Succeeded ;;
        *"storage account show"*) echo hookrelay-staging ;;
        *"account show"*) echo '{}' ;;
        *"vm show"*) echo fixture-id ;;
        *) echo "unexpected az: $*" >&2; return 1 ;;
    esac
}
confirm() { echo "CALL confirm"; }
"""
        good = dict(FIX_RUNS=self.release_runs('v0.3.1', 'v0.3.2'))
        self.assertEqual(self.calls(self.bash(mocks + 'preflight', env=good)), ['confirm'])
        for name, env in {'N1 tag moved': dict(good, FIX_MOVED_TAG='v0.3.1'),
                          'no N1 tag-push run': dict(FIX_RUNS=self.release_runs('v0.3.2')),
                          'RC not published': dict(good, FIX_UNPUBLISHED='v0.3.2')}.items():
            with self.subTest(case=name):
                r = self.bash(mocks + 'preflight', success=False, env=env)
                self.assertEqual(self.calls(r), [])

    def test_givenSymlinkedSupersededDirectory_whenCheckpointsSuperseded_thenRefusedAndNothingMoves(self):
        self.legacy_state()
        elsewhere = self.root / 'elsewhere'
        elsewhere.mkdir()
        for link in ('superseded', 'superseded/v0.3.0'):
            with self.subTest(link=link):
                shutil.rmtree(self.state / 'superseded', ignore_errors=True)
                (self.state / 'superseded').unlink(missing_ok=True)
                if link == 'superseded/v0.3.0':
                    (self.state / 'superseded').mkdir()
                (self.state / link).symlink_to(elsewhere)
                r = self.bash('supersede_candidate_checkpoints v0.3.0', success=False)
                self.assertIn('symlinked state directory refused', r.stderr)
                self.assertTrue(self.checkpoint('06').exists())
                self.assertEqual(list(elsewhere.iterdir()), [])
                (self.state / link).unlink()

    def test_givenDraftOrOtherRelease_whenPublishedChecked_thenRefused(self):
        mock = r"""gh() { printf '%s\n' "$FIX_RELEASE"; }"""
        ok = dict(tagName='v0.3.2', isDraft=False, publishedAt='2026-12-14T17:53:28Z')
        cases = {'published': (ok, True), 'draft with a date': (dict(ok, isDraft=True), False),
                 'unpublished': (dict(ok, publishedAt=None), False), 'other tag': (dict(ok, tagName='v0.3.1'), False),
                 'missing draft flag': ({k: v for k, v in ok.items() if k != 'isDraft'}, False)}
        for name, (release, success) in cases.items():
            with self.subTest(case=name):
                self.bash(mock + '\nassert_release_published v0.3.2', success=success, env=dict(FIX_RELEASE=json.dumps(release)))

    # ==================== CANDIDATE EXAMPLE, NOT MAIN'S ====================

    def test_givenMainsExampleWithLaterKeys_whenTheCandidatesEnvironmentIsValidated_thenOnlyTheCandidatesKeysPass(self):
        # Given: the runner runs from main, whose example gained keys after v0.3.2 (v0.4.0's Keycloak SMTP)
        checkout = (SCRIPT.parent.parent / 'deploy' / '.env.prod.example').read_text()
        later = [k for k in re.findall(r'^([A-Z][A-Z0-9_]*)=', checkout, re.M) if k not in CANDIDATE_EXAMPLE_KEYS]
        if not later:
            self.skipTest("main's example has no key beyond the candidates' 38; nothing to tell apart")
        env = self.staging_env()

        # When / Then: the 38 keys of v0.3.2's example are exactly what passes
        r = self.bash('make_env_file', env=env)
        self.assertIn('38 keys match release example', r.stdout)
        for key in later:
            with self.subTest(key=key):
                path = self.state / 'staging.env'
                path.write_text(path.read_text() + f'{key}=\n')
                r = self.bash('make_env_file', success=False, env=env)
                self.assertIn('environment keys differ from v0.3.2 example (expected 38, got 39)', r.stderr)
                path.write_text(path.read_text().replace(f'{key}=\n', ''))

        # And the upgrade refuses a recorded file with main's keys before anything reaches the host
        env, recorded = self.upgrade_env()
        (self.state / 'staging.env').write_text(recorded + ''.join(f'{key}=\n' for key in later))
        r = self.bash(self.ENV_MOCKS + 'upgrade_env_file', success=False, env=env)
        self.assertIn('environment keys differ from v0.3.2 example', r.stderr)
        self.assertFalse((self.root / 'scp.calls').exists())

    # ==================== TRANSACTIONAL EMAIL (v0.4.0 AND LATER) TESTS ====================

    def email_env(self, **overrides):
        """Inputs for v0.4.0, the first candidate that sends email, with a synthetic reply-to mailbox."""
        values = self.manifest_env(RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)
        values.update(overrides)
        return values

    def release_digests(self, tag, digit):
        release = self.root / f'release-{tag}'
        release.mkdir(exist_ok=True)
        for name, repo in (('image-digest.txt', 'hookrelay'), ('postgres-image-digest.txt', 'hookrelay-postgres'),
                           ('frontend-image-digest.txt', 'hookrelay-frontend'), ('keycloak-image-digest.txt', 'hookrelay-keycloak')):
            (release / name).write_text(f'ghcr.io/lord-lava/{repo}@sha256:' + digit * 64 + '\n')

    def settings(self):
        return dict(line.split('=', 1) for line in (self.state / 'staging.env').read_text().splitlines())

    def v032_state(self):
        """The state game day 2 left: v0.3.2 (N-1 v0.3.1), schema 3, no email settings, §§3–21 checkpointed."""
        return self.legacy_state(rc='v0.3.2', rc_commit=V032, n1='v0.3.1', n1_commit=V031, schema='3')

    def test_givenPinnedReleases_whenEmailReleaseAsked_thenOnlyV040AndLaterSendEmail(self):
        # When
        r = self.bash('for t in v0.3.0 v0.3.1 v0.3.2 v0.4.0; do if email_release $t; then echo "$t yes"; else echo "$t no"; fi; done; '
                      'example_key_count v0.3.2; example_key_count v0.4.0')

        # Then: read at the pinned commit (the fake git answers nothing else)
        self.assertEqual(r.stdout.split('\n')[:6], ['v0.3.0 no', 'v0.3.1 no', 'v0.3.2 no', 'v0.4.0 yes', '38', '45'])
        self.assertIn(f'{V040}:deploy/.env.prod.example', (self.root / 'git.args').read_text())

    def test_givenUnreadableExample_whenEmailReleaseAsked_thenItFailsClosedInsteadOfAnsweringNo(self):
        # Given: a checkout without the pinned commit
        (self.fakes / 'git').write_text('#!/usr/bin/env bash\nexit 128\n')

        # When
        r = self.bash('if email_release v0.4.0; then echo SENDS; else echo SILENT; fi', success=False)

        # Then
        self.assertNotIn('SENDS', r.stdout)
        self.assertNotIn('SILENT', r.stdout)
        self.assertIn("lacks v0.4.0's pinned commit", r.stderr)

    def test_givenEmailCandidateAndWrongReplyTo_whenRequireEnv_thenRefusedWithoutEchoingTheValue(self):
        cases = {
            'unset': ('', 'required environment variable is unset: HR_EMAIL_REPLY_TO'),
            'not an address': ('reply-fixture', 'HR_EMAIL_REPLY_TO is not an email address'),
            'domain without a dot': ('reply-fixture@mailhost', 'HR_EMAIL_REPLY_TO is not an email address'),
            'shell characters': ('reply$(id)@hook-relay.dev', 'HR_EMAIL_REPLY_TO is not an email address'),
            'two at signs': ('reply@fixture@hook-relay.dev', 'HR_EMAIL_REPLY_TO is not an email address'),
            'example.com placeholder': ('reply-fixture@mail.example.com', 'placeholder domain'),
            'upper-case placeholder': ('Reply-Fixture@Mail.EXAMPLE.org', 'placeholder domain'),
            'invalid placeholder': ('reply-fixture@relay.invalid', 'placeholder domain'),
            'sending domain': ('reply-fixture@notify.staging.hook-relay.dev', 'on the sending domain'),
            'below the sending domain': ('reply-fixture@send.Notify.Staging.hook-relay.dev', 'on the sending domain'),
        }
        for name, (value, reason) in cases.items():
            with self.subTest(case=name):
                # When
                r = self.bash('require_env', success=False,
                              env=self.valid_inputs(RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=value))

                # Then
                self.assertIn(reason, r.stderr)
                if value:
                    self.assertNotIn(value, r.stdout + r.stderr)
                self.assertFalse((self.root / '.hookrelay-staging-deploy.lock').exists())

    def test_givenCandidateWithOrWithoutEmail_whenRequireEnv_thenTheReplyToIsRequiredOnlyWhenItSendsEmail(self):
        # Given: an input checked after the reply-to (the documentation address), so the run stops there
        later = dict(HR_OPERATOR_IP='192.0.2.10')
        cases = {'v0.3.2 without a reply-to': dict(HR_EMAIL_REPLY_TO=''),
                 'v0.4.0 with a valid reply-to': dict(RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)}
        for name, overrides in cases.items():
            with self.subTest(case=name):
                # When
                r = self.bash('require_env', success=False, env=self.valid_inputs(**dict(later, **overrides)))

                # Then: the reply-to passed, the later check refused
                self.assertIn('public IPv4 address allowlisted', r.stderr)
                self.assertNotIn('HR_EMAIL_REPLY_TO', r.stderr)

    def test_givenEmailCandidate_whenValidateStore_thenResendApiKeyIsRequiredAndRefusedBeforeEmail(self):
        email = dict(RC='v0.4.0', N1='v0.3.2')
        # Given / When / Then: twelve entries with the backend's key
        r = self.bash('validate_store', env=dict(self.store(extra_entries=('resend-api-key',)), **email))
        self.assertIn('Twelve ciphertext entries (with resend-api-key)', r.stdout)
        # the eleven of v0.3.x are not enough for v0.4.0
        r = self.bash('validate_store', success=False, env=dict(self.store(), **email))
        self.assertIn('lacks resend-api-key', r.stderr)
        # and v0.3.2's render-secrets.sh would refuse the key
        r = self.bash('validate_store', success=False, env=self.store(extra_entries=('resend-api-key',)))
        self.assertIn('unexpected staging store entry', r.stderr)
        # a plaintext key is refused and never echoed
        env = dict(self.store(), **email)
        path = Path(env['HR_STAGING_STORE_FILE'])
        path.write_text(path.read_text().replace('sops:\n', 'resend-api-key: re_NEVER_PRINT_ME_fixture_000000\nsops:\n', 1))
        r = self.bash('validate_store', success=False, env=env)
        self.assertNotIn('NEVER_PRINT_ME', r.stdout + r.stderr)

    def test_givenEmailCandidate_whenEnvironmentFileBuilt_thenItHasTheReleaseKeysAndStagingsEmailSettings(self):
        # Given
        self.release_digests('v0.4.0', 'b')
        env = self.email_env()

        # When
        r = self.bash('make_env_file', env=env)

        # Then: shape and staging policy; the reply-to is the (synthetic) input, never printed
        self.assertIn('45 keys match release example', r.stdout)
        self.assertIn('email-on', r.stdout)
        settings = self.settings()
        self.assertEqual(sorted(settings), sorted(EMAIL_CANDIDATE_EXAMPLE_KEYS))
        self.assertEqual((settings['HOOKRELAY_CONSOLE_ENABLED'], settings['HOOKRELAY_EMAIL_ENABLED']), ('true', 'true'))
        self.assertRegex(settings['HOOKRELAY_EMAIL_FROM_ADDRESS'], r'^[a-z-]+@notify\.staging\.hook-relay\.dev$')
        self.assertEqual(settings['HOOKRELAY_EMAIL_REPLY_TO'], REPLY_FIXTURE)
        self.assertEqual((settings['HOOKRELAY_EMAIL_BUDGET_DAILY'], settings['HOOKRELAY_EMAIL_BUDGET_MONTHLY']), ('20', '500'))
        self.assertEqual((settings['HOOKRELAY_EMAIL_FROM_NAME'], settings['KEYCLOAK_SMTP_REPLY_TO']), ('', ''))
        self.assertEqual(settings['KEYCLOAK_SMTP_ENABLED'], 'false')
        self.assertNotIn(REPLY_FIXTURE, r.stdout + r.stderr)
        self.assertEqual(oct((self.state / 'staging.env').stat().st_mode & 0o777), '0o600')

    def test_givenEmailSettingOutsideThePolicy_whenEnvironmentValidated_thenRefusedWithoutEchoingTheValue(self):
        self.release_digests('v0.4.0', 'b')
        env = self.email_env()
        self.bash('make_env_file', env=env)
        good = (self.state / 'staging.env').read_text()
        cases = {
            'email off': ('HOOKRELAY_EMAIL_ENABLED=true', 'HOOKRELAY_EMAIL_ENABLED=false', 'HOOKRELAY_EMAIL_ENABLED does not match'),
            "the beta's sender": ('@notify.staging.', '@notify.beta.', 'HOOKRELAY_EMAIL_FROM_ADDRESS does not match'),
            "the beta's share": ('HOOKRELAY_EMAIL_BUDGET_DAILY=20', 'HOOKRELAY_EMAIL_BUDGET_DAILY=40', 'HOOKRELAY_EMAIL_BUDGET_DAILY does not match'),
            'no monthly limit': ('HOOKRELAY_EMAIL_BUDGET_MONTHLY=500', 'HOOKRELAY_EMAIL_BUDGET_MONTHLY=0', 'HOOKRELAY_EMAIL_BUDGET_MONTHLY does not match'),
            'another reply-to': ('HOOKRELAY_EMAIL_REPLY_TO=' + REPLY_FIXTURE, 'HOOKRELAY_EMAIL_REPLY_TO=other-fixture@hook-relay.dev', 'HOOKRELAY_EMAIL_REPLY_TO does not match'),
            'empty reply-to': ('HOOKRELAY_EMAIL_REPLY_TO=' + REPLY_FIXTURE, 'HOOKRELAY_EMAIL_REPLY_TO=', 'HOOKRELAY_EMAIL_REPLY_TO does not match'),
            "Keycloak's reply-to": ('KEYCLOAK_SMTP_REPLY_TO=', 'KEYCLOAK_SMTP_REPLY_TO=other-fixture@hook-relay.dev', 'KEYCLOAK_SMTP_REPLY_TO must remain empty'),
            'a display name': ('HOOKRELAY_EMAIL_FROM_NAME=', 'HOOKRELAY_EMAIL_FROM_NAME=Other', 'HOOKRELAY_EMAIL_FROM_NAME must remain empty'),
            'a missing email setting': ('HOOKRELAY_EMAIL_BUDGET_DAILY=20\n', '', 'environment keys differ from v0.4.0 example (expected 45, got 44)'),
        }
        for name, (old, new, reason) in cases.items():
            with self.subTest(case=name):
                (self.state / 'staging.env').write_text(good.replace(old, new, 1))
                r = self.bash('make_env_file', success=False, env=env)
                self.assertIn(reason, r.stderr)
                self.assertNotIn(REPLY_FIXTURE, r.stdout + r.stderr)
                self.assertNotIn('other-fixture', r.stdout + r.stderr)

    def test_givenExampleWithUnknownSettings_whenEnvironmentValidated_thenTheRunnerRefusesTheRelease(self):
        # Given: a release whose example has a setting this runner does not know (a future release)
        example = self.root / 'candidate-tree' / V040 / 'deploy' / '.env.prod.example'
        example.write_text(example.read_text() + 'HOOKRELAY_FUTURE_SETTING=\n')
        self.release_digests('v0.4.0', 'b')

        # When
        r = self.bash('make_env_file', success=False, env=self.email_env())

        # Then
        self.assertIn("v0.4.0's example has 46 settings; this runner knows the 38 of v0.3.x and the 45 of v0.4.x", r.stderr)

    def test_givenEmailCandidate_whenManifestInitialised_thenTheReplyToIsAnInputOfTheCandidate(self):
        # When
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=self.email_env())

        # Then
        m = self.manifest()
        self.assertEqual((m['rc'], m['rc_commit'], m['n1'], m['n1_commit']), ('v0.4.0', V040, 'v0.3.2', V032))
        self.assertEqual(m['email_reply_to'], REPLY_FIXTURE)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', env=self.email_env())
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', success=False,
                      env=self.email_env(HR_EMAIL_REPLY_TO='other-fixture@hook-relay.dev'))
        self.assertIn('different inputs', r.stderr)
        self.assertNotIn('other-fixture', r.stdout + r.stderr)

    def test_givenGameDay2StateWithoutEmail_whenRecheckedThenUpgradedToV040_thenAcceptedAndTheReplyToRecorded(self):
        # Given: a schema-3 v0.3.2 state recorded before the reply-to existed
        env = self.v032_state()
        self.assertNotIn('email_reply_to', json.loads(self.legacy_manifest))

        # When / Then: the new runner still rechecks it as v0.3.2 (no email settings)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest recheck', env=env)
        # and moves it to v0.4.0, recording the reply-to with the candidate
        email = dict(env, RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', env=email)
        self.assertEqual(r.stdout.strip(), 'begin')
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-begin', env=email)
        m = self.manifest()
        self.assertEqual((m['rc'], m['email_reply_to'], m['upgrade']['from']['rc']), ('v0.4.0', REPLY_FIXTURE, 'v0.3.2'))
        # a resumed upgrade with another reply-to is another deployment
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', success=False,
                      env=dict(email, HR_EMAIL_REPLY_TO='other-fixture@hook-relay.dev'))
        self.assertIn('different inputs', r.stderr)
        self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-complete', env=email)
        self.assertEqual(self.manifest()['history'][0]['rc'], 'v0.3.2')

    def test_givenV032Deployment_whenUpgradedToV040_thenTheEmailPrerequisitesAreConfirmedOnceBeforeAnyChange(self):
        # Given
        env = dict(self.v032_state(), RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)

        # When: the upgrade stops in §11, then resumes
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', success=False, env=dict(env, FAIL_ENV='1'))

        # Then: the confirmation comes after the read-only checks and before the state changes
        self.assertEqual(self.calls(r), self.upgrade_calls('begin', dump=False) + ['confirm v0.4.0', 'dump begin', 'download', 'assert_release_hashes',
                                                                       'build-env', 'checkout', 'env from=v0.3.2'])
        r = self.bash(self.UPGRADE_MOCKS + 'upgrade_deployment', env=env)
        self.assertEqual(self.calls(r), self.upgrade_calls('resume') + ['assert_release_hashes', 'build-env',
                                                                        'env from=v0.3.2', 'receiver', 'deploy'])
        self.assertEqual(self.manifest()['rc'], 'v0.4.0')

    def test_givenRefusedEmailConfirmation_whenUpgradeWouldBegin_thenTheStateIsByteIdentical(self):
        env = dict(self.v032_state(), RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)
        before, manifest = self.checkpoints(), (self.state / 'manifest.json').read_text()
        r = self.bash(self.UPGRADE_MOCKS + 'confirm() { echo "CALL confirm ${1%% *}"; return 1; }\nupgrade_deployment',
                      success=False, env=env)
        self.assertEqual(self.calls(r), self.upgrade_calls('begin', dump=False) + ['confirm v0.4.0'])
        self.assertEqual(before, self.checkpoints())
        self.assertEqual(manifest, (self.state / 'manifest.json').read_text())
        self.assertFalse((self.state / 'superseded').exists())

    def test_givenEmailCandidate_whenPreflightRuns_thenTheEmailPrerequisitesAreConfirmed(self):
        (self.fakes / 'jq').write_text('#!/bin/sh\ncat >/dev/null\nexit 0\n')
        (self.fakes / 'jq').chmod(0o755)
        mocks = self.RELEASE_GATE_MOCKS + r"""
az() {
    case "$*" in
        *"group show"*) echo Succeeded ;;
        *"storage account show"*) echo hookrelay-staging ;;
        *"account show"*) echo '{}' ;;
        *"vm show"*) echo fixture-id ;;
        *) echo "unexpected az: $*" >&2; return 1 ;;
    esac
}
confirm() { echo "CALL confirm ${1%% *}"; }
"""
        r = self.bash(mocks + 'preflight', env=dict(RC='v0.4.0', N1='v0.3.2', FIX_RUNS=self.release_runs('v0.3.2', 'v0.4.0')))
        self.assertEqual(self.calls(r), ['confirm Confirm', 'confirm v0.4.0'])
        r = self.bash(mocks + 'preflight', env=dict(FIX_RUNS=self.release_runs('v0.3.1', 'v0.3.2')))
        self.assertEqual(self.calls(r), ['confirm Confirm'])

    def test_givenRecordedV032Environment_whenUpgradedToV040_thenTheImagesChangeAndTheEmailSettingsAreAppendedOnce(self):
        import hashlib
        # Given: the file the v0.3.2 deployment recorded, and v0.4.0's verified digests
        self.release_digests('v0.3.2', 'a')
        self.release_digests('v0.4.0', 'b')
        self.bash('make_env_file', env=self.manifest_env())
        recorded = (self.state / 'staging.env').read_text()
        env = self.email_env()
        mocks = self.ENV_MOCKS.replace('UPGRADE_FROM=v0.3.0', 'UPGRADE_FROM=v0.3.2')

        # When
        r = self.bash(mocks + 'upgrade_env_file', env=env)

        # Then: the 38 lines with RC's images, then the seven settings; 45 keys reach the host
        upgraded = (self.state / 'staging.env').read_text()
        old_lines, new_lines = recorded.splitlines(), upgraded.splitlines()
        self.assertEqual(len(new_lines), 45)
        changed = {a.split('=')[0] for a, b in zip(old_lines, new_lines) if a != b}
        self.assertEqual(changed, {'HOOKRELAY_IMAGE', 'HOOKRELAY_POSTGRES_IMAGE', 'HOOKRELAY_FRONTEND_IMAGE', 'KEYCLOAK_IMAGE'})
        self.assertEqual([line.split('=')[0] for line in new_lines[38:]], ['KEYCLOAK_SMTP_REPLY_TO'] + list(EMAIL_CANDIDATE_EXAMPLE_KEYS[-6:]))
        self.assertEqual(self.settings()['HOOKRELAY_EMAIL_REPLY_TO'], REPLY_FIXTURE)
        sha = lambda text: hashlib.sha256(text.encode()).hexdigest()
        self.assertEqual((self.root / 'remote.args').read_text().split(), ['hr-staging', sha(recorded), sha(upgraded), '45'])
        self.assertNotIn(REPLY_FIXTURE, r.stdout + r.stderr)
        # A later email candidate keeps the recorded settings: nothing is appended twice
        self.bash(mocks.replace('UPGRADE_FROM=v0.3.2', 'UPGRADE_FROM=v0.4.0') + 'upgrade_env_file', env=env)
        self.assertEqual((self.state / 'staging.env').read_text(), upgraded)

    def test_givenRecordedEnvironment_whenTheUpgradeIsRefused_thenItIsRefusedBeforeTheCheckout(self):
        # The environment file is built and checked before §7, so a refusal leaves the host's checkout alone.
        env = dict(self.v032_state(), RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)
        mocks = self.UPGRADE_MOCKS + 'build_upgrade_env_file() { echo CALL build-env; return 1; }\n'
        r = self.bash(mocks + 'upgrade_deployment', success=False, env=env)
        self.assertEqual(self.calls(r)[-2:], ['assert_release_hashes', 'build-env'])
        self.assertFalse(self.checkpoint('07').exists())

    def test_givenEmailCandidate_whenUpgradeDeploys_thenTheStoreGoesBeforeTheUnlockAndEgressIsVerifiedAfter(self):
        (self.fakes / 'age-keygen').write_text('#!/usr/bin/env bash\n[ "$1" = -y ] && exec cat "$2"\n')
        (self.fakes / 'age-keygen').chmod(0o755)
        env = self.valid_inputs(RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE)
        (self.root / 'host.agekey').write_text(env['HR_STAGING_HOST_RECIPIENT'] + '\n')
        mocks = r"""
UPGRADE_FROM=v0.3.2
confirm() { echo "CALL confirm"; }
remote_script() { cat >/dev/null; echo CALL reload; }
ssh() { echo "CALL ssh $*"; cat >/dev/null; }
install_docker_drop_in() { echo CALL drop-in; }
install_upgrade_store() { echo CALL store; }
apply_caddy_configuration_on_host() { echo CALL caddy; }
verify_egress() { echo "CALL egress $*"; }
verify_section13() { echo CALL section13; }
"""
        r = self.bash(mocks + 'upgrade_unlock_and_deploy', env=env)
        self.assertEqual(self.calls(r), ['confirm', 'reload', 'ssh -n hr-staging true', 'drop-in', 'store',
                                         'ssh hr-staging sudo -n /opt/hookrelay/deploy/bin/unlock.sh', 'caddy',
                                         'egress upgrade-v0.4.0', 'section13'])

    HOST_STORE_MOCKS = HOST_STATE_MOCKS + 'assert_host_store_without_email_key() { echo "CALL store-shape"; }\n'

    def test_givenOtherStoreOnTheHost_whenUpgradePreconditionsChecked_thenOnlyAnUpgradeThatAddsTheKeyChecksItsShape(self):
        import hashlib
        env = self.v032_state()
        self.checkpoint('07').unlink()
        (self.state / 'staging.env').write_text('RECORDED=1\n')
        sha = lambda p: hashlib.sha256(Path(p).read_bytes()).hexdigest()
        base = dict(env, FIX_HEAD=V032, FIX_STORE_SHA='0' * 64, FIX_ENV_SHA=sha(self.state / 'staging.env'))
        check = self.HOST_STORE_MOCKS + f'UPGRADE_FROM_COMMIT={V032}; UPGRADE_FROM=v0.3.2; assert_upgrade_hosts begin'
        # v0.3.2 to v0.4.0 adds resend-api-key: the host's older store is checked by its shape
        r = self.bash(check, env=dict(base, RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE))
        self.assertEqual(self.calls(r), ['store-shape'])
        # an upgrade without email requires the very store
        r = self.bash(check.replace('UPGRADE_FROM=v0.3.2', 'UPGRADE_FROM=v0.3.1'), success=False, env=base)
        self.assertIn("the host's encrypted store is not HR_STAGING_STORE_FILE", r.stderr)
        self.assertEqual(self.calls(r), [])

    def store_shape_script(self, function):
        """The real remote script of a store function, with the host's store path replaced."""
        self.bash('remote_script() { printf "%s\\n" "$@" > "$FAKE_LOG/store.args"; cat > "$FAKE_LOG/store.sh"; }\n'
                  'ssh() { echo 0000000000000000000000000000000000000000000000000000000000000000; }\nscp() { :; }\n'
                  f'{function}', env=dict(self.store(extra_entries=('resend-api-key',)), RC='v0.4.0', N1='v0.3.2'))
        return (self.root / 'store.args').read_text().split(), (self.root / 'store.sh').read_text()

    def host_store(self, text):
        host = Path(tempfile.mkdtemp(dir=self.root))
        (host / 'store.yaml').write_text(text)
        return host / 'store.yaml'

    def test_givenHostStore_whenItsShapeIsChecked_thenOnlyTheLocalStoreWithoutResendApiKeyPasses(self):
        # Given: the local store with the key, and the host's candidates
        local = self.store(extra_entries=('resend-api-key',))
        new = Path(local['HR_STAGING_STORE_FILE']).read_text()
        old = new.replace('resend-api-key: ENC[AES256_GCM,data:YWJj,iv:YWJj,tag:YWJj,type:str]\n', '').replace(
            '2026-12-16T08:00:00Z', '2026-12-14T08:00:00Z')
        self.assertNotEqual(old, new)

        # When: the read-only remote check is built
        args, script = self.store_shape_script('UPGRADE_FROM=v0.3.2; assert_host_store_without_email_key')

        # Then: only a digest and the local store's time go to the host
        self.assertEqual(len(args), 3)
        self.assertRegex(args[1], r'^[0-9a-f]{64}$')
        self.assertEqual(args[2], '2026-12-16T08:00:00Z')
        cases = {'the older store without the key': (old, True),
                 'another entry set': (old.replace('grafana-admin-password:', 'grafana-admin-passwd:'), False),
                 'another recipient': (old.replace('age1' + 'b' * 58, 'age1' + 'c' * 58), False),
                 'already with the key': (new, False),
                 'as new as the local store (not edited after the host)': (old.replace('2026-12-14T08:00:00Z', '2026-12-16T08:00:00Z'), False),
                 'newer than the local store (rotated on the host)': (old.replace('2026-12-14T08:00:00Z', '2026-12-17T08:00:00Z'), False),
                 'without lastmodified': (old.replace('    lastmodified: "2026-12-14T08:00:00Z"\n', ''), False)}
        for name, (text, ok) in cases.items():
            with self.subTest(case=name):
                path = self.host_store(text)
                r = subprocess.run(['bash', '-c', script.replace('/etc/hookrelay/hookrelay.prod.enc.yaml', str(path)),
                                    'remote-script', *args[1:]], capture_output=True, text=True, timeout=30, stdin=subprocess.DEVNULL)
                self.assertEqual(r.returncode == 0, ok, r.stdout + r.stderr)
                self.assertNotIn('ENC[', r.stdout + r.stderr)

    def test_givenHostStore_whenTheUpgradeInstallsTheEmailStore_thenOnlyTheOlderShapeIsReplaced(self):
        if os.geteuid() != 0:
            self.skipTest('the host script installs the store owned by root; run the suite as root in the test container')
        import hashlib
        local = self.store(extra_entries=('resend-api-key',))
        new = Path(local['HR_STAGING_STORE_FILE']).read_text()
        old = new.replace('resend-api-key: ENC[AES256_GCM,data:YWJj,iv:YWJj,tag:YWJj,type:str]\n', '').replace(
            '2026-12-16T08:00:00Z', '2026-12-14T08:00:00Z')
        (self.state / 'manifest.json').write_text(json.dumps({'store_sha256': hashlib.sha256(new.encode()).hexdigest()}))
        args, script = self.store_shape_script('UPGRADE_FROM=v0.3.2; install_upgrade_store')
        self.assertEqual(args[1], hashlib.sha256(new.encode()).hexdigest())
        self.assertEqual(args[3], '2026-12-16T08:00:00Z')
        cases = {'the older store': (old, new, True, new), 'already installed': (new, new, True, new),
                 'another store': (old.replace('age1' + 'b' * 58, 'age1' + 'c' * 58), new, False, None),
                 'a store rotated on the host since': (old.replace('2026-12-14T08:00:00Z', '2026-12-17T08:00:00Z'), new, False, None),
                 'another file copied': (old, old, False, old)}
        for name, (current, staged, ok, final) in cases.items():
            with self.subTest(case=name):
                target = self.host_store(current)
                target.chmod(0o600)
                copied = target.parent / 'staged.yaml'
                copied.write_text(staged)
                body = script.replace('/etc/hookrelay/hookrelay.prod.enc.yaml', str(target)).replace(
                    '/home/deploy/hookrelay.staging.enc.yaml', str(copied))
                r = subprocess.run(['bash', '-c', body, 'remote-script', *args[1:]], capture_output=True, text=True,
                                   timeout=30, stdin=subprocess.DEVNULL)
                self.assertEqual(r.returncode == 0, ok, r.stdout + r.stderr)
                self.assertEqual(target.read_text(), final if final is not None else current)
                self.assertFalse(copied.exists())
                self.assertFalse(list(target.parent.glob('*.upgrade')))

    def test_givenHostStore_whenTheUpgradeInstallsIt_thenOnlyAnUpgradeThatAddsTheKeyCopiesAStore(self):
        import hashlib
        local = self.store(extra_entries=('resend-api-key',))
        digest = hashlib.sha256(Path(local['HR_STAGING_STORE_FILE']).read_bytes()).hexdigest()
        (self.state / 'manifest.json').write_text(json.dumps({'store_sha256': digest}))
        mocks = ('ssh() { echo "$FIX_HOST_STORE"; }\nscp() { echo "CALL scp $*"; }\n'
                 'remote_script() { cat >/dev/null; echo "CALL remote $1"; }\n')
        env = dict(local, RC='v0.4.0', N1='v0.3.2')
        r = self.bash(mocks + 'UPGRADE_FROM=v0.3.2; install_upgrade_store', env=dict(env, FIX_HOST_STORE=digest))
        self.assertEqual(self.calls(r), [])
        self.assertIn('already holds HR_STAGING_STORE_FILE', r.stdout)
        r = self.bash(mocks + 'UPGRADE_FROM=v0.3.2; install_upgrade_store', env=dict(env, FIX_HOST_STORE='0' * 64))
        self.assertEqual(self.calls(r), [f'scp {local["HR_STAGING_STORE_FILE"]} hr-staging:hookrelay.staging.enc.yaml', 'remote hr-staging'])
        r = self.bash(mocks + 'UPGRADE_FROM=v0.4.0; install_upgrade_store', success=False, env=dict(env, FIX_HOST_STORE='0' * 64))
        self.assertEqual(self.calls(r), [])
        self.assertIn("the host's encrypted store is not HR_STAGING_STORE_FILE", r.stderr)
        r = self.bash(mocks + 'UPGRADE_FROM=v0.3.2; install_upgrade_store', success=False,
                      env=dict(env, FIX_HOST_STORE='0' * 64, HR_STAGING_STORE_FILE=self.store()['HR_STAGING_STORE_FILE']))
        self.assertIn('store differs from manifest', r.stderr)

    def test_givenBackendProbe_whenEmailEgressVerified_thenOnlyAConnectionPasses(self):
        self.bash('remote_script() { cat > "$FAKE_LOG/probe.sh"; }; verify_email_egress', env=dict(RC='v0.4.0', N1='v0.3.2'))
        script = (self.root / 'probe.sh').read_text()
        self.assertIn('/dev/tcp/api.resend.com/443', script)
        fake = 'cd() { :; }\ndocker() { [ "$1" = compose ] || return 90; [ -z "$FIX_PROBE_FAILS" ] || return 1; printf "%s\\n" "$FIX_PROBE"; }\n'
        for probe, fails, ok in (('connected', '', True), ('', '', False), ('connected', '1', False)):
            with self.subTest(probe=probe, fails=fails):
                r = subprocess.run(['bash', '-c', fake + script, 'remote-script'], capture_output=True, text=True, timeout=30,
                                   stdin=subprocess.DEVNULL, env=dict(self.env, FIX_PROBE=probe, FIX_PROBE_FAILS=fails))
                self.assertEqual(r.returncode == 0, ok, r.stdout + r.stderr)

    def test_givenEmailCandidate_whenEgressVerified_thenTheBackendProbeFollowsTheVerifier(self):
        mocks = 'remote_script() { cat >/dev/null; echo "CALL remote $*"; }\nverify_email_egress() { echo CALL probe; }\n'
        r = self.bash(mocks + 'verify_egress', env=dict(RC='v0.4.0', N1='v0.3.2'))
        self.assertEqual(self.calls(r), ['remote hr-staging provisioning', 'probe'])
        r = self.bash(mocks + 'verify_egress upgrade-v0.4.0', env=dict(RC='v0.4.0', N1='v0.3.2'))
        self.assertEqual(self.calls(r), ['remote hr-staging upgrade-v0.4.0', 'probe'])
        r = self.bash(mocks + 'verify_egress')
        self.assertEqual(self.calls(r), ['remote hr-staging provisioning'])


    def test_givenEveryAdjacentPairOfTheTable_whenUsedAsCandidateAndRollback_thenInputsStateAndEnvironmentFollowIt(self):
        # Given: every entry with the one right before it, as RC and N1 (a later entry, such as v0.4.1
        # with N-1 v0.4.0, is covered as soon as it is in the table and EXAMPLE_KEYS_AT)
        table = list(self.pinned_table().items())
        for (n1, n1_commit), (rc, rc_commit) in zip(table, table[1:]):
            with self.subTest(rc=rc, n1=n1):
                shutil.rmtree(self.state, ignore_errors=True)
                (self.state / 'checkpoints').mkdir(parents=True)
                self.release_digests(rc, 'b')
                keys = EXAMPLE_KEYS_AT[rc_commit]
                email = 'HOOKRELAY_EMAIL_ENABLED' in keys
                env = self.manifest_env(RC=rc, N1=n1, HR_EMAIL_REPLY_TO=REPLY_FIXTURE if email else '')

                # When
                self.bash('release_index "$RC" >/dev/null; release_index "$N1" >/dev/null', env=env)
                self.bash(self.MANIFEST_MOCKS + 'initialise_manifest', env=env)
                r = self.bash('make_env_file', env=env)

                # Then
                m = self.manifest()
                self.assertEqual((m['rc'], m['rc_commit'], m['n1'], m['n1_commit']), (rc, rc_commit, n1, n1_commit))
                self.assertEqual(m['email_reply_to'], REPLY_FIXTURE if email else '')
                self.assertIn(f'{len(keys)} keys match release example', r.stdout)
                self.assertEqual(sorted(self.settings()), sorted(keys))
                self.assertEqual(self.settings().get('HOOKRELAY_EMAIL_ENABLED'), 'true' if email else None)

    # ==================== REVIEW FOLLOW-UP TESTS (v0.4.x) ====================

    def test_givenUnknownTag_whenEmailReleaseOrReplyToAsked_thenItFailsClosedInsteadOfAnsweringNo(self):
        # Given / When: a tag outside the table, also inside an `if` (errexit off)
        r = self.bash('if email_release v9.9.9; then echo SENDS; else echo SILENT; fi', success=False)

        # Then
        self.assertNotIn('SENDS', r.stdout)
        self.assertNotIn('SILENT', r.stdout)
        self.assertIn('v9.9.9 is not in the runner', r.stderr)
        r = self.bash('reply=$(email_reply_to) && echo "GOT reply"', success=False, env=dict(RC='v9.9.9'))
        self.assertNotIn('GOT', r.stdout)

    def test_givenOriginAndCandidate_whenStoreGainsEmailKeyAsked_thenOnlyAnUpgradeIntoEmailGainsIt(self):
        cases = {('v0.3.2', 'v0.4.0'): 'gains', ('v0.3.0', 'v0.4.0'): 'gains', ('v0.3.1', 'v0.3.2'): 'keeps',
                 ('v0.4.0', 'v0.4.0'): 'keeps'}
        for (origin, rc), expected in cases.items():
            with self.subTest(origin=origin, rc=rc):
                # When
                r = self.bash(f'UPGRADE_FROM={origin}; if store_gains_email_key; then echo gains; else echo keeps; fi',
                              env=dict(RC=rc))

                # Then
                self.assertEqual(r.stdout.strip(), expected)
        r = self.bash('UPGRADE_FROM=; store_gains_email_key', success=False, env=dict(RC='v0.4.0'))
        self.assertIn("the upgrade's origin is unknown", r.stderr)

    def test_givenRecordedReplyTo_whenAnUpgradeWouldUseAnother_thenRefusedBeforeItBegins(self):
        # Given: a state that recorded a (synthetic) reply-to mailbox
        env = dict(self.legacy_state(rc='v0.3.2', rc_commit=V032, n1='v0.3.1', n1_commit=V031, schema='3',
                                     email_reply_to=REPLY_FIXTURE), RC='v0.4.0', N1='v0.3.2')
        before = (self.state / 'manifest.json').read_text()
        for mode in ('upgrade-check', 'upgrade-begin'):
            with self.subTest(mode=mode):
                # When
                r = self.bash(self.MANIFEST_MOCKS + f'initialise_manifest {mode}', success=False,
                              env=dict(env, HR_EMAIL_REPLY_TO='other-fixture@hook-relay.dev'))

                # Then: refused, nothing written, no value printed
                self.assertIn('not the reply-to mailbox the deployment recorded', r.stderr)
                self.assertEqual(before, (self.state / 'manifest.json').read_text())
                self.assertNotIn('fixture@', r.stdout + r.stderr)
        # The recorded mailbox passes
        r = self.bash(self.MANIFEST_MOCKS + 'initialise_manifest upgrade-check', env=dict(env, HR_EMAIL_REPLY_TO=REPLY_FIXTURE))
        self.assertEqual(r.stdout.strip(), 'begin')

    def test_givenEmailCandidateWithAnN1WithoutEmail_whenRequireEnv_thenTheRollbackIsFlagged(self):
        later = dict(HR_OPERATOR_IP='192.0.2.10')
        # When / Then: v0.4.0 with N-1 v0.3.2 is warned about (GD-6 would cross the email boundary)
        r = self.bash('require_env', success=False,
                      env=self.valid_inputs(RC='v0.4.0', N1='v0.3.2', HR_EMAIL_REPLY_TO=REPLY_FIXTURE, **later))
        self.assertIn("GD-6's image rollback to v0.3.2 is not supported", r.stderr)
        r = self.bash('require_env', success=False, env=self.valid_inputs(**later))
        self.assertNotIn('GD-6', r.stderr)

    def test_givenFailingEmailSettings_whenEnvironmentFileBuilt_thenNoPartialRecordIsLeft(self):
        # Given
        self.release_digests('v0.4.0', 'b')

        # When
        self.bash('email_settings_block() { return 1; }; make_env_file', success=False, env=self.email_env())

        # Then: no 38-line record that a rerun would keep
        self.assertFalse((self.state / 'staging.env').exists())
        self.bash('make_env_file', env=self.email_env())
        self.assertEqual(len(self.settings()), 45)

    def test_givenRunnerSource_whenRollbackImageInstalled_thenItIsN1s(self):
        self.assertIn('scp "$GD_LOCAL/release-$N1/image-digest.txt" "$APP_VM:n1-image-digest.txt"', SOURCE)

if __name__ == '__main__': unittest.main(verbosity=2)
