#!/usr/bin/env python3
"""Fail when the documented stack versions drift from the versions the build actually pins.

Audit finding L-22: docs/stack-versions.md and AGENTS.md section 2 stated versions the build no
longer used. This check reads every machine-readable pin, requires all occurrences of one pin to
agree, and compares each documented row of the AGENTS.md section 2 table and the
docs/stack-versions.md tables with it. A documented version without a machine source fails, and
a machine pin without a docs/stack-versions.md row fails, so new pins must be documented.
The dashboard's toolchain (step F.1 of docs/FRONTEND_PLAN.md) is read from frontend/.nvmrc,
frontend/package.json and frontend/package-lock.json; eslint-config-next counts as a Next.js pin,
so it must equal the Next.js version. Since step F.3 the dashboard image's Node.js base
(frontend/Dockerfile) and the Playwright image of scripts/verify-dashboard-e2e.py, whose version must
equal @playwright/test's, are pins as well. The developer documentation site (step DD.1 of
docs/DEVELOPER_DOCS_PLAN.md) is read like the dashboard: docs-site/.nvmrc, package.json and
package-lock.json (Astro, Starlight, TypeScript, Playwright, and since step DD.2 its own ESLint line
and Lighthouse), its Playwright image
(docs-site/scripts/e2e-in-container.sh), its sample toolchain images (docs-site/scripts/run-samples.ts:
Node.js, Python, Java and Go) and the Trivy reference of scripts/docs-site-sbom.sh; each must agree
with the repository's other pins of the same label.

Prints a table; exit status 1 on any mismatch. Standard library only (Python 3.11+).
"""
import argparse
import json
import re
import sys
import tomllib
from dataclasses import dataclass
from pathlib import Path

DEFAULT_ROOT = Path(__file__).resolve().parent.parent
AGENTS = 'AGENTS.md'
STACK_VERSIONS = 'docs/stack-versions.md'

# Documented row label (lowercase, without "(planned)") -> canonical label.
LABEL_ALIASES = {
    'java': 'Java',
    'spring boot': 'Spring Boot',
    'gradle': 'Gradle',
    'gradle wrapper': 'Gradle',
    'spring framework': 'Spring Framework',
    'spring amqp': 'Spring AMQP',
    'jackson': 'Jackson',
    'flyway': 'Flyway',
    'micrometer': 'Micrometer',
    'spring security': 'Spring Security',
    'postgresql jdbc': 'PostgreSQL JDBC',
    'spotless': 'Spotless',
    'spotless gradle plugin': 'Spotless',
    'google-java-format': 'google-java-format',
    'owasp dependency-check': 'OWASP Dependency-Check',
    'owasp dependency-check gradle plugin': 'OWASP Dependency-Check',
    'cyclonedx': 'CycloneDX',
    'cyclonedx gradle plugin': 'CycloneDX',
    'postgresql': 'PostgreSQL',
    'rabbitmq': 'RabbitMQ',
    'node.js': 'Node.js',
    'testcontainers': 'Testcontainers',
    'lombok': 'Lombok',
    'rabbitmq amqp client': 'RabbitMQ AMQP client',
    'apache httpclient 5': 'Apache HttpClient 5',
    'trivy': 'Trivy',
    'prometheus': 'Prometheus',
    'grafana': 'Grafana',
    'alertmanager': 'Alertmanager',
    'python (smoke receiver)': 'Python (smoke receiver)',
    'newman': 'Newman',
    'cosign': 'cosign',
    'caddy': 'Caddy',
    'docker engine': 'Docker Engine',
    'containerd': 'containerd',
    'docker compose plugin': 'Docker Compose plugin',
    'keycloak': 'Keycloak',
    'next.js': 'Next.js',
    'npm': 'npm',
    'react': 'React',
    'typescript': 'TypeScript',
    'eslint': 'ESLint',
    'playwright': 'Playwright',
    'astro': 'Astro',
    'starlight': 'Starlight',
    'eslint (docs site)': 'ESLint (docs site)',
    'lighthouse': 'Lighthouse',
    'wrangler': 'Wrangler',
    'go (docs samples)': 'Go',
}
SKIPPED_LABELS = frozenset()

# libs.versions.toml [versions] key -> canonical label. An unmapped key is a failure.
CATALOG_VERSIONS = {
    'spring-boot': 'Spring Boot',
    'spotless': 'Spotless',
    'google-java-format': 'google-java-format',
    'owasp-dependency-check': 'OWASP Dependency-Check',
    'cyclonedx': 'CycloneDX',
    'lombok': 'Lombok',
    'rabbitmqAmqpClient': 'RabbitMQ AMQP client',
    'apacheHttpClient5': 'Apache HttpClient 5',
}
LOCKFILE_COORDINATES = {
    'org.springframework:spring-core': 'Spring Framework',
    'org.springframework.amqp:spring-rabbit': 'Spring AMQP',
    'tools.jackson.core:jackson-databind': 'Jackson',
    'org.flywaydb:flyway-core': 'Flyway',
    'io.micrometer:micrometer-core': 'Micrometer',
    'org.springframework.security:spring-security-core': 'Spring Security',
    'org.postgresql:postgresql': 'PostgreSQL JDBC',
    'org.testcontainers:testcontainers': 'Testcontainers',
    'org.projectlombok:lombok': 'Lombok',
    'com.rabbitmq:amqp-client': 'RabbitMQ AMQP client',
    'org.apache.httpcomponents.client5:httpclient5': 'Apache HttpClient 5',
}
IMAGE_SOURCES = (
    'docker-compose.yml',
    'scripts/verify-compose.py',
    'backend/src/test/java/com/hookrelay/testsupport/containers/SharedContainers.java',
)
# (relative file, label, regex with one group). Every pattern must match at least once.
TEXT_SOURCES = (
    ('backend/gradle/wrapper/gradle-wrapper.properties', 'Gradle',
     r'^distributionUrl=.*/gradle-([0-9][^-/]*)-(?:bin|all)\.zip$'),
    ('backend/generate-wrapper.sh', 'Gradle', r'^GRADLE_VERSION="([^"]+)"'),
    ('backend/Dockerfile', 'Java', r'eclipse-temurin:([0-9][0-9._+]*)-(?:jdk|jre)'),
    ('.github/workflows/verify.yml', 'Java', r"java-version:\s*'([^']+)'"),
    ('.github/workflows/nightly.yml', 'Java', r"java-version:\s*'([^']+)'"),
    ('.github/workflows/nvd-refresh.yml', 'Java', r"java-version:\s*'([^']+)'"),
    ('.github/workflows/verify.yml', 'Node.js', r"node-version:\s*'([^']+)'"),
    ('.github/workflows/verify.yml', 'Trivy', r'trivy-\$\{\{ runner\.os \}\}-([0-9][0-9.]*)-'),
    ('scripts/scan-containers.sh', 'Trivy', r'aquasec/trivy:([0-9][0-9.]*)@'),
    # The dashboard's lock-file inventory (step F.1, D-F14) uses a second literal of the same pin;
    # scripts/test_check_stack_versions.py also requires the digests to be equal.
    ('scripts/frontend-sbom.sh', 'Trivy', r'aquasec/trivy:([0-9][0-9.]*)@'),
    # The dashboard's Node.js pin (step F.1): .nvmrc, read by actions/setup-node in the frontend job.
    ('frontend/.nvmrc', 'Node.js', r'\A([0-9]+\.[0-9]+\.[0-9]+)\n?\Z'),
    # The documentation site (step DD.1 of docs/DEVELOPER_DOCS_PLAN.md): its Node.js pin, the
    # Playwright image of its end-to-end run (equal to the dashboard's), the sample toolchain images
    # and the Trivy reference of its lock-file inventory.
    ('docs-site/.nvmrc', 'Node.js', r'\A([0-9]+\.[0-9]+\.[0-9]+)\n?\Z'),
    ('docs-site/scripts/e2e-in-container.sh', 'Playwright',
     r"^image='mcr\.microsoft\.com/playwright:v([0-9][0-9.]*)-noble@sha256:[0-9a-f]{64}'$"),
    ('docs-site/scripts/run-samples.ts', 'Node.js', r"^\s*node: 'node:([0-9][0-9.]*)-alpine[0-9.]*@sha256:[0-9a-f]{64}',$"),
    ('docs-site/scripts/run-samples.ts', 'Python (smoke receiver)',
     r"^\s*python: 'python:([0-9][0-9.]*)-alpine@sha256:[0-9a-f]{64}',$"),
    ('docs-site/scripts/run-samples.ts', 'Java', r"^\s*java: 'eclipse-temurin:([0-9][0-9._+]*)-jdk-noble@sha256:[0-9a-f]{64}',$"),
    ('docs-site/scripts/run-samples.ts', 'Go', r"^\s*go: 'golang:([0-9][0-9.]*)-alpine[0-9.]*@sha256:[0-9a-f]{64}',$"),
    ('docs-site/deploy/.nvmrc', 'Node.js', r'\A([0-9]+\.[0-9]+\.[0-9]+)\n?\Z'),
    ('scripts/docs-site-sbom.sh', 'Trivy', r'aquasec/trivy:([0-9][0-9.]*)@'),
    # The secret scan of the uploaded documentation tree (step DD.5): the same pinned Trivy image.
    ('scripts/docs-site-secret-scan.sh', 'Trivy', r'aquasec/trivy:([0-9][0-9.]*)@'),
    # The marketing site (step MW.2 of the marketing website plan): its Node.js pin, the Playwright
    # image of its end-to-end, Lighthouse and render runs (equal to the dashboard's) and the Trivy
    # references of its lock-file inventory and built-output secret scan.
    ('marketing-site/.nvmrc', 'Node.js', r'\A([0-9]+\.[0-9]+\.[0-9]+)\n?\Z'),
    ('marketing-site/deploy/.nvmrc', 'Node.js', r'\A([0-9]+\.[0-9]+\.[0-9]+)\n?\Z'),
    ('marketing-site/scripts/e2e-in-container.sh', 'Playwright',
     r"^image='mcr\.microsoft\.com/playwright:v([0-9][0-9.]*)-noble@sha256:[0-9a-f]{64}'$"),
    ('scripts/marketing-site-sbom.sh', 'Trivy', r'aquasec/trivy:([0-9][0-9.]*)@'),
    ('scripts/marketing-site-secret-scan.sh', 'Trivy', r'aquasec/trivy:([0-9][0-9.]*)@'),
    # Release workflow (remediation step R8.2): its JDK, Trivy cache key and the cosign release the
    # SHA-pinned installer installs must match the documented versions.
    ('.github/workflows/release.yml', 'Java', r"java-version:\s*'([^']+)'"),
    ('.github/workflows/release.yml', 'Trivy', r'trivy-\$\{\{ runner\.os \}\}-([0-9][0-9.]*)-'),
    ('.github/workflows/release.yml', 'cosign', r"^\s*cosign-release:\s*'v([0-9][0-9.]*)'\s*$"),
    # Operator tooling of the Compose observability profile (remediation step R6.3). A reference
    # without its sha256 digest does not match, so an unpinned image fails as "no version found".
    ('docker-compose.yml', 'Prometheus',
     r'^\s*image:\s*prom/prometheus:v([0-9][0-9.]*)@sha256:[0-9a-f]{64}\s*$'),
    ('docker-compose.yml', 'Grafana',
     r'^\s*image:\s*grafana/grafana:([0-9][0-9.]*)@sha256:[0-9a-f]{64}\s*$'),
    ('docker-compose.yml', 'Alertmanager',
     r'^\s*image:\s*prom/alertmanager:v([0-9][0-9.]*)@sha256:[0-9a-f]{64}\s*$'),
    # The same three run on every deployment host (ADR-040); test_check_stack_versions.py also requires
    # the deployment's digests to equal the local profile's.
    ('deploy/compose.prod.yml', 'Prometheus',
     r'^\s*image:\s*prom/prometheus:v([0-9][0-9.]*)@sha256:[0-9a-f]{64}\s*$'),
    ('deploy/compose.prod.yml', 'Grafana',
     r'^\s*image:\s*grafana/grafana:([0-9][0-9.]*)@sha256:[0-9a-f]{64}\s*$'),
    ('deploy/compose.prod.yml', 'Alertmanager',
     r'^\s*image:\s*prom/alertmanager:v([0-9][0-9.]*)@sha256:[0-9a-f]{64}\s*$'),
    # CI test harness of the Compose end-to-end smoke (remediation step R7.3): the receiver image
    # and the Newman tool image's Node.js base must carry a digest, in every build stage.
    # (Newman: JSON_SOURCES.)
    ('scripts/verify-compose.py', 'Python (smoke receiver)',
     r"^RECEIVER_IMAGE = 'python:([0-9][0-9.]*)-alpine@sha256:[0-9a-f]{64}'$"),
    ('postman/newman/Dockerfile', 'Node.js',
     r'^FROM node:([0-9][0-9.]*)-alpine[0-9.]*@sha256:[0-9a-f]{64}(?: AS [a-z]+)?$'),
    # The dashboard image (step F.3 of docs/FRONTEND_PLAN.md): both stages build from the same pinned
    # Node.js base, and the end-to-end tests run in the Playwright image of @playwright/test's version.
    ('frontend/Dockerfile', 'Node.js',
     r'^FROM node:([0-9][0-9.]*)-alpine[0-9.]*@sha256:[0-9a-f]{64}(?: AS [a-z]+)?$'),
    ('scripts/verify-dashboard-e2e.py', 'Playwright',
     r"^PLAYWRIGHT_IMAGE = 'mcr\.microsoft\.com/playwright:v([0-9][0-9.]*)-noble@sha256:[0-9a-f]{64}'$"),
    # Beta deployment and staging receiver (remediation step R8.3): every image is pinned by digest,
    # and the probe of verify-egress.sh uses the smoke receiver's image.
    ('deploy/compose.prod.yml', 'Caddy',
     r'^\s*image:\s*caddy:([0-9][0-9.]*)-alpine@sha256:[0-9a-f]{64}\s*$'),
    ('deploy/staging-receiver/compose.yml', 'Caddy',
     r'^\s*image:\s*caddy:([0-9][0-9.]*)-alpine@sha256:[0-9a-f]{64}\s*$'),
    ('deploy/staging-receiver/compose.yml', 'Python (smoke receiver)',
     r'^\s*image:\s*python:([0-9][0-9.]*)-alpine@sha256:[0-9a-f]{64}\s*$'),
    ('deploy/egress/verify-egress.sh', 'Python (smoke receiver)',
     r'python:([0-9][0-9.]*)-alpine@sha256:[0-9a-f]{64}'),
    # Dashboard identity (step A.1 of docs/AUTH_PLAN.md): both stages of the Keycloak image (builder,
    # runtime) build the same pinned official image.
    ('deploy/keycloak/Dockerfile', 'Keycloak',
     r'^FROM quay\.io/keycloak/keycloak:([0-9][0-9.]*)@sha256:[0-9a-f]{64}(?: AS [a-z]+)?$'),
    # Azure host (remediation step R8.3a): the exact Docker packages that cloud-init installs from
    # Docker's apt repository. The engine and the CLI must agree; check-azure-host.py also requires
    # the full Debian versions in docs/stack-versions.md.
    ('deploy/azure/cloud-init.yaml', 'Docker Engine', r'^\s*docker-ce=(?:[0-9]+:)?([0-9][0-9.]*)-'),
    ('deploy/azure/cloud-init.yaml', 'Docker Engine', r'^\s*docker-ce-cli=(?:[0-9]+:)?([0-9][0-9.]*)-'),
    ('deploy/azure/cloud-init.yaml', 'containerd', r'^\s*containerd\.io=(?:[0-9]+:)?([0-9][0-9.]*)-'),
    ('deploy/azure/cloud-init.yaml', 'Docker Compose plugin',
     r'^\s*docker-compose-plugin=(?:[0-9]+:)?([0-9][0-9.]*)-'),
) + tuple(
    (path, label, r'(?<![\w/.-])' + image + (r':([0-9]+\.[0-9]+)(?:-alpine)?' if image == 'postgres'
                                              else r':([0-9]+\.[0-9][\w.-]*)'))
    for path in IMAGE_SOURCES
    for label, image in (('PostgreSQL', 'postgres'), ('RabbitMQ', 'rabbitmq'))
) + (
    # The beta deployment (remediation steps R8.3 and R8.5) runs the same RabbitMQ and PostgreSQL
    # versions: the broker from compose.prod.yml, the database from the image deploy/postgres builds.
    ('deploy/compose.prod.yml', 'RabbitMQ', r'(?<![\w/.-])rabbitmq:([0-9]+\.[0-9][\w.-]*)'),
    # The Debian image has no -alpine suffix; compare the version only.
    ('deploy/postgres/Dockerfile', 'PostgreSQL', r'^FROM postgres:([0-9]+\.[0-9]+)@'),
)

# (relative file, label, key path, prefix) of JSON pins, read by key rather than by line, so
# formatting does not matter and a key of the same name elsewhere is not mistaken for the pin. The
# value must be the prefix followed by an exact x.y.z version: a range, a tag or a missing key is
# "no version found" (CodeRabbit PR #35 M19). Newman and the dashboard's packages are pinned in
# package.json and resolved in the lock file; the dashboard pins Node.js and npm in "engines" and
# npm again in "packageManager".
FRONTEND_PACKAGE = 'frontend/package.json'
FRONTEND_LOCK = 'frontend/package-lock.json'
DOCS_SITE_PACKAGE = 'docs-site/package.json'
DOCS_SITE_LOCK = 'docs-site/package-lock.json'
# Wrangler only, for docs-deploy.yml's deploy jobs (step DD.5).
DOCS_DEPLOY_PACKAGE = 'docs-site/deploy/package.json'
DOCS_DEPLOY_LOCK = 'docs-site/deploy/package-lock.json'
MARKETING_SITE_PACKAGE = 'marketing-site/package.json'
MARKETING_SITE_LOCK = 'marketing-site/package-lock.json'
# Wrangler only, for the waitlist Worker's local runtime and later its deploy jobs (step MW.4, MW-D32).
MARKETING_DEPLOY_PACKAGE = 'marketing-site/deploy/package.json'
MARKETING_DEPLOY_LOCK = 'marketing-site/deploy/package-lock.json'
JSON_SOURCES = (
    ('postman/newman/package.json', 'Newman', ('dependencies', 'newman'), ''),
    ('postman/newman/package-lock.json', 'Newman', ('packages', 'node_modules/newman', 'version'), ''),
    (FRONTEND_PACKAGE, 'Node.js', ('engines', 'node'), ''),
    (FRONTEND_PACKAGE, 'npm', ('engines', 'npm'), ''),
    (FRONTEND_PACKAGE, 'npm', ('packageManager',), 'npm@'),
) + tuple(
    source
    for label, section, packages in (
        ('Next.js', 'dependencies', ('next',)),
        ('Next.js', 'devDependencies', ('eslint-config-next',)),
        ('React', 'dependencies', ('react', 'react-dom')),
        ('TypeScript', 'devDependencies', ('typescript',)),
        ('ESLint', 'devDependencies', ('eslint',)),
        ('Playwright', 'devDependencies', ('@playwright/test',)),
    )
    for name in packages
    for source in ((FRONTEND_PACKAGE, label, (section, name), ''),
                   (FRONTEND_LOCK, label, ('packages', f'node_modules/{name}', 'version'), ''))
) + (
    (DOCS_SITE_PACKAGE, 'Node.js', ('engines', 'node'), ''),
    (DOCS_SITE_PACKAGE, 'npm', ('engines', 'npm'), ''),
    (DOCS_SITE_PACKAGE, 'npm', ('packageManager',), 'npm@'),
) + tuple(
    source
    for label, section, name in (
        ('Astro', 'dependencies', 'astro'),
        ('Starlight', 'dependencies', '@astrojs/starlight'),
        ('TypeScript', 'devDependencies', 'typescript'),
        ('Playwright', 'devDependencies', '@playwright/test'),
        ('Playwright', 'devDependencies', 'playwright-core'),
        # The site has its own ESLint line: the dashboard's stays on 9.x for eslint-config-next's
        # plugins, while the site uses the supported 10.x (docs/dependency-review.md, step DD.2).
        ('ESLint (docs site)', 'devDependencies', 'eslint'),
        ('Lighthouse', 'devDependencies', 'lighthouse'),
    )
    for source in ((DOCS_SITE_PACKAGE, label, (section, name), ''),
                   (DOCS_SITE_LOCK, label, ('packages', f'node_modules/{name}', 'version'), ''))
) + (
    # The deploy jobs' Wrangler and their Node.js and npm (step DD.5, docs-site/deploy/).
    (DOCS_DEPLOY_PACKAGE, 'Node.js', ('engines', 'node'), ''),
    (DOCS_DEPLOY_PACKAGE, 'npm', ('engines', 'npm'), ''),
    (DOCS_DEPLOY_PACKAGE, 'npm', ('packageManager',), 'npm@'),
    (DOCS_DEPLOY_PACKAGE, 'Wrangler', ('dependencies', 'wrangler'), ''),
    (DOCS_DEPLOY_LOCK, 'Wrangler', ('packages', 'node_modules/wrangler', 'version'), ''),
    # The waitlist Worker's Wrangler (step MW.4, marketing-site/deploy/): the same pins as DD.5's.
    (MARKETING_DEPLOY_PACKAGE, 'Node.js', ('engines', 'node'), ''),
    (MARKETING_DEPLOY_PACKAGE, 'npm', ('engines', 'npm'), ''),
    (MARKETING_DEPLOY_PACKAGE, 'npm', ('packageManager',), 'npm@'),
    (MARKETING_DEPLOY_PACKAGE, 'Wrangler', ('dependencies', 'wrangler'), ''),
    (MARKETING_DEPLOY_LOCK, 'Wrangler', ('packages', 'node_modules/wrangler', 'version'), ''),
    # The marketing site (step MW.2): every entry of its lock file equals one docs-site admitted
    # (marketing-site/scripts/check-lock.ts), and its tools must equal the documented rows.
    (MARKETING_SITE_PACKAGE, 'Node.js', ('engines', 'node'), ''),
    (MARKETING_SITE_PACKAGE, 'npm', ('engines', 'npm'), ''),
    (MARKETING_SITE_PACKAGE, 'npm', ('packageManager',), 'npm@'),
) + tuple(
    source
    for label, section, name in (
        ('Astro', 'dependencies', 'astro'),
        ('TypeScript', 'devDependencies', 'typescript'),
        ('Playwright', 'devDependencies', '@playwright/test'),
        ('Playwright', 'devDependencies', 'playwright-core'),
        ('ESLint (docs site)', 'devDependencies', 'eslint'),
        ('Lighthouse', 'devDependencies', 'lighthouse'),
    )
    for source in ((MARKETING_SITE_PACKAGE, label, (section, name), ''),
                   (MARKETING_SITE_LOCK, label, ('packages', f'node_modules/{name}', 'version'), ''))
)
EXACT_VERSION = re.compile(r'[0-9]+\.[0-9]+\.[0-9]+')

VERSION = re.compile(r'[0-9]+(?:\.[0-9]+)+(?:\+[0-9]+)?')


@dataclass(frozen=True)
class Observation:
    label: str
    value: str
    source: str


@dataclass(frozen=True)
class DocumentedRow:
    label: str
    value: str
    source: str


def normalise(text):
    """Return the first dotted version in text; Temurin's 25.0.5_8 equals 25.0.5+8."""
    match = VERSION.search(text.replace('_', '+'))
    return match.group(0) if match else None


def machine_observations(root):
    """Return (observations, errors) read from the build's machine-readable sources."""
    observations, errors = [], []

    def read(relative):
        path = root / relative
        if not path.is_file():
            errors.append(f'machine source missing: {relative}')
            return None
        return path.read_text(encoding='utf-8')

    catalog = read('backend/gradle/libs.versions.toml')
    if catalog is not None:
        for key, value in tomllib.loads(catalog).get('versions', {}).items():
            label = CATALOG_VERSIONS.get(key)
            if label is None:
                errors.append(f'catalog version "{key}" = "{value}" has no documented label; '
                              f'add it to {STACK_VERSIONS} and to this check')
            else:
                observations.append(Observation(label, str(value), f'libs.versions.toml:{key}'))

    lockfile = read('backend/gradle.lockfile')
    if lockfile is not None:
        found = set()
        for number, line in enumerate(lockfile.splitlines(), start=1):
            coordinate, _, version = line.partition('=')[0].rpartition(':')
            label = LOCKFILE_COORDINATES.get(coordinate)
            if label:
                found.add(coordinate)
                observations.append(Observation(label, version, f'gradle.lockfile:{number}'))
        errors.extend(f'gradle.lockfile has no entry for {coordinate}'
                      for coordinate in LOCKFILE_COORDINATES if coordinate not in found)

    for relative, label, pattern in TEXT_SOURCES:
        text = read(relative)
        if text is None:
            continue
        matches = [(text.count('\n', 0, m.start()) + 1, m.group(1))
                   for m in re.finditer(pattern, text, re.MULTILINE)]
        # Every FROM stage in a checked Dockerfile must match its pinned base-image pattern. FROM
        # scratch pulls no image (backend/Dockerfile's empty gradle-seed stage), so it is not counted.
        stage_mismatch = (
            relative.endswith('Dockerfile')
            and len(matches) != len(re.findall(r'^\s*FROM\s+(?!scratch\b)', text, re.MULTILINE | re.IGNORECASE))
        )
        if not matches or stage_mismatch:
            errors.append(f'{relative}: no {label} version found')
        observations.extend(Observation(label, value, f'{relative}:{line}')
                            for line, value in matches)
    for relative, label, keys, prefix in JSON_SOURCES:
        text = read(relative)
        if text is None:
            continue
        try:
            value = json.loads(text)
        except json.JSONDecodeError:
            errors.append(f'{relative}: not valid JSON')
            continue
        for key in keys:
            value = value.get(key) if isinstance(value, dict) else None
        if (not isinstance(value, str) or not value.startswith(prefix)
                or not EXACT_VERSION.fullmatch(value.removeprefix(prefix))):
            errors.append(f'{relative}: no {label} version found')
            continue
        observations.append(Observation(label, value.removeprefix(prefix), f'{relative}:{".".join(keys)}'))
    # Missing files are reported once even when several patterns read them.
    return observations, list(dict.fromkeys(errors))


def table_rows(lines):
    """Yield (line_number, cells) for markdown table body rows (header and separator skipped)."""
    previous = None
    for number, line in lines:
        stripped = line.strip()
        if not (stripped.startswith('|') and stripped.endswith('|')):
            if previous is not None:
                yield previous
            previous = None
            continue
        cells = [cell.strip() for cell in stripped.strip('|').split('|')]
        if all(set(cell) <= set(':- ') for cell in cells):
            previous = None  # the pending row was the header
            continue
        if previous is not None:
            yield previous
        previous = (number, cells)
    if previous is not None:
        yield previous


def documented_rows(root, relative, section=None):
    """Return (rows, errors) for the tables of a document, or of one '## <section>' section."""
    path = root / relative
    if not path.is_file():
        return [], [f'documentation missing: {relative}']
    lines = list(enumerate(path.read_text(encoding='utf-8').splitlines(), start=1))
    if section is not None:
        start = next((i for i, (_, line) in enumerate(lines)
                      if re.match(rf'^##\s+{re.escape(section)}(?:\s|$)', line)), None)
        if start is None:
            return [], [f'{relative}: section "## {section}" not found']
        end = next((i for i in range(start + 1, len(lines))
                    if re.match(r'^##\s', lines[i][1])), len(lines))
        lines = lines[start + 1:end]
    rows, errors = [], []
    for number, cells in table_rows(lines):
        if len(cells) < 2:
            continue
        label_text = re.sub(r'[`*]', '', cells[0]).strip()
        key = re.sub(r'\s*\(planned\)\s*', ' ', label_text).strip().lower()
        if key in SKIPPED_LABELS:
            continue
        value = normalise(cells[1])
        label = LABEL_ALIASES.get(key)
        source = f'{relative}:{number}'
        if label is None:
            if value is not None:
                errors.append(f'{source}: documented "{label_text}" {value} has no machine source')
            continue
        if value is None:
            errors.append(f'{source}: row "{label_text}" states no version')
            continue
        rows.append(DocumentedRow(label, value, source))
    return rows, errors


SAMPLE_RUNNER = 'docs-site/scripts/run-samples.ts'
SAMPLE_IMAGE = re.compile(r"^\s*(?P<key>[a-z]+): '(?P<ref>[^']+@sha256:[0-9a-f]{64})',$", re.MULTILINE)
# Sample images that reuse a repository pin must stay identical to it, digest included.
SAMPLE_IMAGE_TWINS = {
    'python': ('scripts/verify-compose.py', re.compile(r"^RECEIVER_IMAGE = '([^']+)'$", re.MULTILINE)),
    'java': ('backend/Dockerfile', re.compile(r'^FROM (eclipse-temurin:\S+-jdk-noble\S*) AS build$', re.MULTILINE)),
}


def sample_image_failures(root):
    """The docs-site sample images by full reference, as the Playwright image is compared: each
    TOOLCHAIN_IMAGES reference (tag and digest) must appear verbatim in docs/stack-versions.md, and
    the Python and Temurin images must equal the repository pins they reuse."""
    runner = root / SAMPLE_RUNNER
    if not runner.is_file():
        return []
    images = {match['key']: match['ref'] for match in SAMPLE_IMAGE.finditer(runner.read_text(encoding='utf-8'))}
    documentation = (root / STACK_VERSIONS).read_text(encoding='utf-8') if (root / STACK_VERSIONS).is_file() else ''
    failures = []
    for key, reference in sorted(images.items()):
        if reference not in documentation:
            failures.append(f'{SAMPLE_RUNNER}: the {key} sample image {reference} is not documented by full '
                            f'reference in {STACK_VERSIONS}')
    for key, (relative, pattern) in SAMPLE_IMAGE_TWINS.items():
        twin_file = root / relative
        twin = pattern.search(twin_file.read_text(encoding='utf-8')) if twin_file.is_file() else None
        if key in images and twin and twin.group(1) != images[key]:
            failures.append(f'{SAMPLE_RUNNER}: the {key} sample image {images[key]} differs from {relative} '
                            f'({twin.group(1)}), the pin it reuses')
    return failures


def check(root):
    """Return (report_lines, failures) for the repository at root."""
    root = Path(root)
    observations, failures = machine_observations(root)
    machine = {}
    for observation in observations:
        machine.setdefault(observation.label, []).append(observation)
    expected = {}
    for label, items in sorted(machine.items()):
        # Occurrences must agree exactly, except Temurin's '_' spelling of the '+' build separator.
        values = sorted({item.value.replace('_', '+') for item in items})
        if len(values) > 1:
            detail = ', '.join(f'{item.source}={item.value}' for item in items)
            failures.append(f'{label}: machine sources disagree: {detail}')
        versions = {normalise(value) for value in values}
        if len(versions) == 1 and None not in versions:
            expected[label] = versions.pop()

    rows, errors = documented_rows(root, AGENTS, section='2.')
    failures.extend(errors)
    stack_rows, errors = documented_rows(root, STACK_VERSIONS)
    failures.extend(errors)
    rows.extend(stack_rows)

    report = ['Machine pins:']
    report.extend(f'  {label:<24} {", ".join(sorted({item.value for item in items}))} '
                  f'({", ".join(item.source for item in items)})'
                  for label, items in sorted(machine.items()))
    report.append('')
    report.append(f'{"Label":<24} {"Documented":<12} {"Machine":<12} {"Status":<8} Row')
    for row in rows:
        actual = expected.get(row.label)
        if row.label not in machine:
            status = 'NO-PIN'
            failures.append(f'{row.source}: {row.label} {row.value} has no machine source')
        elif actual is None:
            status = 'CONFLICT'
        elif actual != row.value:
            status = 'DRIFT'
            failures.append(f'{row.source}: {row.label} documented {row.value}, build uses {actual}')
        else:
            status = 'OK'
        report.append(f'{row.label:<24} {row.value:<12} {actual or "-":<12} {status:<8} {row.source}')

    failures.extend(sample_image_failures(root))
    documented_in_stack = {row.label for row in stack_rows}
    for label in sorted(set(machine) - documented_in_stack):
        failures.append(f'{label} {expected.get(label, "?")} is pinned by '
                        f'{machine[label][0].source} but has no row in {STACK_VERSIONS}')
    return report, failures


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--root', type=Path, default=DEFAULT_ROOT,
                        help='repository root to check (default: the parent of scripts/)')
    args = parser.parse_args(argv)
    report, failures = check(args.root)
    print('\n'.join(report))
    for failure in failures:
        print(f'FAIL: {failure}')
    print(f'{"FAIL" if failures else "OK"}: {len(failures)} stack-version problems', file=sys.stderr)
    return 1 if failures else 0


if __name__ == '__main__':
    sys.exit(main())
