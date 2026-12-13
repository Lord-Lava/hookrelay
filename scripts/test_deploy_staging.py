#!/usr/bin/env python3
"""Offline regression tests. No Azure, network, Docker or SSH operations are executed."""
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name('deploy-staging.sh')
SOURCE = SCRIPT.read_text()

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
if [ -n "${FAKE_SSH_TRUNCATE:-}" ]; then
    input=$(cat)
    printf '%s\n' "$input" | head -n -1 | FAKE_UNAME=$host bash -c "$command"
    exit
fi
FAKE_UNAME=$host exec bash -c "$command"
''',
    'sudo': '#!/usr/bin/env bash\n[ "$1" = -n ] || exit 64\nshift\nexec "$@"\n',
    'uname': '#!/usr/bin/env bash\nif [ "${1:-}" = -n ] && [ -n "${FAKE_UNAME:-}" ]; then echo "$FAKE_UNAME"; else exec /usr/bin/uname "$@"; fi\n',
    # Reads all of its standard input, as `docker compose exec -T` forwards it to the container.
    'drain': '#!/usr/bin/env bash\ncat >/dev/null\necho drained\n',
}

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
                        PATH=str(self.fakes) + os.pathsep + os.environ['PATH'])
    def bash(self, body, *, success=True, env=None):
        r = subprocess.run(['bash','-c','source "$1"\n'+body,'test',str(SCRIPT)],env=dict(self.env,**(env or {})),capture_output=True,text=True,timeout=15)
        self.assertEqual(r.returncode == 0, success, r.stdout+r.stderr)
        return r
    def checkpoint(self, id):
        return self.state / 'checkpoints' / (id+'.done')
    def test_every_stage_intermediate_failure_never_checkpoints(self):
        for i in range(3,22):
            id=f'{i:02d}'
            with self.subTest(stage=id):
                r=self.bash(f'bad() {{ true; false; echo CONTINUED; }}; run_step {id} test bad',success=False)
                self.assertNotIn('CONTINUED',r.stdout)
                self.assertFalse(self.checkpoint(id).exists())
                self.assertIn(f'step={id} status=FAILED',(self.state/'deploy.log').read_text())
    def test_die_exits_and_never_checkpoints(self):
        r=self.bash('bad() { die "injected"; echo CONTINUED; }; run_step 13 test bad',success=False)
        self.assertNotIn('CONTINUED',r.stdout)
        self.assertFalse(self.checkpoint('13').exists())
    def test_pipeline_failure(self):
        self.bash('bad() { false | cat; echo CONTINUED; }; run_step 16 test bad',success=False)
        self.assertFalse(self.checkpoint('16').exists())
    def test_substitution_failure(self):
        self.bash('bad() { result=$(false; echo hidden); echo CONTINUED; }; run_step 16 test bad',success=False)
        self.assertFalse(self.checkpoint('16').exists())
    def test_success_and_resume(self):
        r=self.bash('ok() { echo EXECUTED; }; run_step 13 test ok; run_step 13 test ok')
        self.assertEqual(r.stdout.count('EXECUTED'),1)
        self.assertTrue(self.checkpoint('13').read_text().strip().endswith(' PASS'))
    def test_attestation_not_automated_pass(self):
        self.bash('ok() { :; }; run_step 15 test ok; run_step 20 test ok')
        for id in ('15','20'):
            self.assertTrue(self.checkpoint(id).read_text().strip().endswith(' ATTESTED'))
    def test_legacy_checkpoint_rejected(self):
        self.checkpoint('13').write_text('2026-12-13T08:00:00Z\n')
        self.bash('ok() { :; }; run_step 13 test ok',success=False)
    def test_boot_change_blocks_resume(self):
        (self.state/'boot-ids').write_text('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb\n')
        r=self.bash('ssh() { echo cccccccc-cccc-cccc-cccc-cccccccccccc; }; check_boots',success=False)
        self.assertIn('VM reboot detected',r.stderr)
        self.assertTrue((self.state/'boot-ids').read_text().startswith('aaaaaaaa'))
    def test_release_hash_mutation_blocks_resume(self):
        rc=self.root/'release-v0.3.0'; n1=self.root/'release-v0.2.1'; rc.mkdir(); n1.mkdir()
        for f in ('image-digest.txt','postgres-image-digest.txt','keycloak-image-digest.txt','frontend-image-digest.txt','rc-commit.txt'):
            (rc/f).write_text('synthetic\n')
        (n1/'image-digest.txt').write_text('synthetic n1\n')
        self.bash('release_hashes > "$STATE_DIR/release-hashes"; assert_release_hashes')
        (rc/'image-digest.txt').write_text('changed\n')
        self.bash('assert_release_hashes',success=False)
    def test_missing_release_asset_fails(self):
        self.bash('release_hashes',success=False)
    def store(self, *, plaintext=False, extra_recipient=False):
        host='age1'+'a'*58; maintainer='age1'+'b'*58
        names='grafana-admin-password hookrelay.console.keycloak-admin.client-secret hookrelay.signing.encryption-key keycloak-dashboard-client-secret keycloak-db-password keycloak-smtp-password pgbackrest-repo1-azure-key pgbackrest-repo1-cipher-pass postgres-superuser-password spring.datasource.password spring.rabbitmq.password'.split()
        cipher='ENC[AES256_GCM,data:YWJj,iv:YWJj,tag:YWJj,type:str]'
        lines=[f'{n}: '+('NEVER_PRINT_ME' if plaintext and i==0 else cipher) for i,n in enumerate(names)]
        lines+=['sops:','    age:',f'        - recipient: {host}',f'        - recipient: {maintainer}']
        if extra_recipient: lines+=[f'        - recipient: age1'+ 'c'*58]
        lines+=['    mac: '+cipher]
        f=self.root/'store.yaml'; f.write_text('\n'.join(lines)+'\n')
        return dict(HR_STAGING_STORE_FILE=str(f),HR_STAGING_HOST_RECIPIENT=host,HR_STAGING_MAINTAINER_RECIPIENT=maintainer)
    def test_store_plaintext_is_rejected_without_echo(self):
        r=self.bash('validate_store',success=False,env=self.store(plaintext=True))
        self.assertNotIn('NEVER_PRINT_ME',r.stdout+r.stderr)
    def test_store_extra_recipient_rejected(self):
        self.bash('validate_store',success=False,env=self.store(extra_recipient=True))
    def test_store_expected_ciphertext_accepted(self):
        self.bash('validate_store',env=self.store())
    def test_interrupted_drill_never_reuses_marker(self):
        (self.state/'drill-policy-name').write_text('drill-existing\n')
        r=self.bash('new_drill_policy',success=False)
        self.assertIn('interrupted drill',r.stderr)
        self.assertEqual((self.state/'drill-policy-name').read_text(),'drill-existing\n')
    def test_cleanup_unreachable_host_never_revokes_policy(self):
        (self.state/'drill-policy-name').write_text('drill-test\n')
        r=self.bash('assert_storage_scope(){ :; }; ssh(){ return 255; }; az(){ echo REVOKED; }; DRILL_POLICY_ACTIVE=1; DRILL_POLICY=drill-test; cleanup_drill_on_exit',success=False)
        self.assertNotIn('REVOKED',r.stdout)
        self.assertTrue((self.state/'drill-policy-name').exists())
    def test_failed_azure_revocation_keeps_marker(self):
        (self.state/'drill-policy-name').write_text('drill-test\n')
        self.bash('assert_storage_scope(){ :; }; remote_script(){ cat >/dev/null; }; policy_entries(){ printf "drill-test|rl|x\\nstore|rwdl|x\\n"; }; az(){ return 1; }; DRILL_POLICY_ACTIVE=1; DRILL_POLICY=drill-test; cleanup_drill_on_exit',success=False)
        self.assertTrue((self.state/'drill-policy-name').exists())
    def test_exact_cosign_identity(self):
        r=self.bash('cosign(){ printf "%s\\n" "$@" >&2; }; verify_signature fake yes v0.3.0')
        self.assertIn('@refs/tags/v0.3.0',r.stderr)
        self.assertNotIn('identity-regexp',r.stderr)
    def test_wrong_ssh_target_refused(self):
        self.bash('ssh hr-beta true',success=False)
    def test_plan_and_status_are_read_only(self):
        for arg in ('--plan','--status','--help'):
            r=subprocess.run(['bash',str(SCRIPT),arg],env=self.env,capture_output=True,text=True,timeout=10)
            self.assertEqual(r.returncode,0,r.stderr)
        self.assertFalse(any((self.state/'checkpoints').iterdir()))
    def test_all_embedded_shell_and_python_compile(self):
        subprocess.run(['bash','-n',str(SCRIPT)],check=True)
        # Heredoc blocks in the script: remote shell blocks may contain nested Python heredocs.
        for match in re.finditer(r"<<'REMOTE'\n(.*?)\nREMOTE(?:\n|$)",SOURCE,re.S):
            r=subprocess.run(['bash','-n'],input=match[1]+'\n',capture_output=True,text=True)
            self.assertEqual(r.returncode,0,r.stderr)
        for match in re.finditer(r"<<'(PY|PYCODE)'\n(.*?)\n\1(?:\n|$)",SOURCE,re.S):
            compile(match[2],'<embedded-python>','exec')


    def test_store_accepts_exact_hybrid_maintainer_recipient(self):
        env=self.store()
        p=Path(env['HR_STAGING_STORE_FILE'])
        hybrid='age1pq1'+'q'*1952
        p.write_text(p.read_text().replace(env['HR_STAGING_MAINTAINER_RECIPIENT'],hybrid))
        self.bash('validate_store',env=dict(env,HR_STAGING_MAINTAINER_RECIPIENT=hybrid))
        self.bash('validate_store',success=False,env=dict(env,HR_STAGING_MAINTAINER_RECIPIENT='age1pq1'+'r'*1952))
        p.write_text(p.read_text().replace('    mac:', '        - recipient: malformed\n    mac:'))
        self.bash('validate_store',success=False,env=dict(env,HR_STAGING_MAINTAINER_RECIPIENT=hybrid))

    def test_large_backup_listing_exact_membership(self):
        self.bash('blobs=$(printf "%s\\n" logical/wanted; seq 1 100000); backup_object_exists logical/wanted "$blobs"')
        self.bash('blobs=$(printf "%s\\n" logical/wanted; seq 1 100000); backup_object_exists logical/want "$blobs"',success=False)

    def test_caddy_without_healthcheck_must_still_be_running(self):
        for receiver in (True, False):
            section='deploy_receiver()' if receiver else 'unlock_and_deploy()'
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

    def test_discovery_needs_s256_but_can_advertise_plain(self):
        mock = r"""curl() { printf '{"issuer":"https://%s/realms/hookrelay","code_challenge_methods_supported":%s}' "$ISSUER_HOST" "$METHODS"; }"""
        env = dict(ISSUER_HOST='auth.staging.hook-relay.dev', METHODS='["plain","S256"]')
        self.bash(mock+'\nverify_oidc_discovery', env=env)
        self.bash(mock+'\nverify_oidc_discovery', env=dict(env,METHODS='["plain"]'), success=False)
        self.bash(mock+'\nverify_oidc_discovery', env=dict(env,ISSUER_HOST='wrong.invalid'), success=False)

    def test_dashboard_client_must_require_s256(self):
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

    def test_givenTruncatedTransfer_whenRemoteScriptRuns_thenFailsClosedWithoutToken(self):
        r = self.bash("remote_script hr-staging <<'REMOTE'\necho STARTED\nREMOTE\n", success=False,
                      env=dict(FAKE_SSH_TRUNCATE='1'))
        self.assertIn('STARTED', r.stdout)
        self.assertIn('ended without its completion token', r.stderr)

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

    def test_logical_backup_checksums_accept_lf_but_reject_unsafe_names(self):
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

    def test_initial_tls_wait_is_read_only_and_retries_handshake(self):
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

    def test_initial_tls_wait_does_not_retry_untrusted_certificate(self):
        mock = r"""
curl() { echo PROBE; return 60; }
sleep() { echo UNEXPECTED_RETRY; }
wait_for_verified_https receiver.staging.hook-relay.dev
"""
        r = self.bash(mock, success=False)
        self.assertEqual(r.stdout.count('PROBE'), 1)
        self.assertNotIn('UNEXPECTED_RETRY', r.stdout)
        self.assertIn('curl 60', r.stderr)

    def test_auto_shutdown_kept_unless_explicitly_disabled(self):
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

if __name__ == '__main__': unittest.main(verbosity=2)
