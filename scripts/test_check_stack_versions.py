"""Unit tests for scripts/check-stack-versions.py (audit finding L-22)."""
import contextlib
import importlib.util
import io
import json
import re
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    'stack_versions', Path(__file__).with_name('check-stack-versions.py'))
stack_versions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stack_versions)

ROOT = Path(__file__).resolve().parent.parent

CATALOG = '''[versions]
spring-boot = "4.1.4"
cyclonedx = "3.6.1"
lombok = "1.18.48"
'''
LOCKFILE = '''# Gradle lockfile
org.projectlombok:lombok:1.18.48=compileClasspath
org.springframework:spring-core:7.0.12=compileClasspath
org.springframework.amqp:spring-rabbit:4.1.4=compileClasspath
tools.jackson.core:jackson-databind:3.1.9=compileClasspath
org.flywaydb:flyway-core:12.4.0=compileClasspath
io.micrometer:micrometer-core:1.17.4=compileClasspath
org.springframework.security:spring-security-core:7.1.4=compileClasspath
org.postgresql:postgresql:42.7.15=runtimeClasspath
org.testcontainers:testcontainers:2.0.5=testRuntimeClasspath
com.rabbitmq:amqp-client:5.37.1=compileClasspath
org.apache.httpcomponents.client5:httpclient5:5.6.5=compileClasspath
'''
WORKFLOW = """jobs:
  build:
    steps:
      - with:
          java-version: '25.0.5+8'
      - with:
          node-version: '26.13.0'
      - with:
          key: trivy-${{ runner.os }}-0.76.2-${{ github.run_id }}
"""
NIGHTLY_WORKFLOW = """jobs:
  bench:
    steps:
      - with:
          java-version: '25.0.5+8'
"""
RELEASE_WORKFLOW = """jobs:
  release:
    steps:
      - with:
          java-version: '25.0.5+8'
      - with:
          key: trivy-${{ runner.os }}-0.76.2-${{ github.run_id }}
      - with:
          cosign-release: 'v3.1.6'
"""
STACK_ROWS = {
    'Java': 'Eclipse Temurin 25.0.5+8 (LTS)',
    'Spring Boot': '4.1.4',
    'Spring Framework': '7.0.12+',
    'Gradle': '9.9.1',
    'PostgreSQL': '18.7',
    'PostgreSQL JDBC': '42.7.15',
    'RabbitMQ': '4.4.0',
    'Spring AMQP': '4.1.4 line',
    'Flyway': '12.4.0 line',
    'Jackson': '3.1.9 line',
    'Micrometer': '1.17.4 line',
    'Spring Security': '7.1.4',
    'Next.js': '16.5.0',
    'Node.js': '26.13.0 LTS',
    'npm': '11.20.0',
    'React': '19.3.1',
    'TypeScript': '5.9.3',
    'ESLint': '9.39.5',
    'Playwright': '1.65.2',
    'Gradle DSL': 'Kotlin DSL',
    'CycloneDX Gradle plugin': '3.6.1',
    'Testcontainers': '2.0.5',
    'Lombok': '1.18.48',
    'RabbitMQ AMQP client': '5.37.1',
    'Apache HttpClient 5': '5.6.5',
    'Trivy': '0.76.2',
    'Prometheus': 'v3.16.0',
    'Grafana': '13.3.2',
    'Alertmanager': 'v0.35.1',
    'Python (smoke receiver)': '3.13.18',
    'Newman': '6.2.3',
    'cosign': '3.1.6',
    'Caddy': '2.11.9',
    'Docker Engine': '29.10.1',
    'containerd': '2.4.2',
    'Docker Compose plugin': '5.8.1',
    'Keycloak': '26.8.2',
    'Astro': '7.5.1',
    'Starlight': '0.43.3',
    'Go (docs samples)': '1.27.5',
    'ESLint (docs site)': '10.17.0',
    'Lighthouse': '13.8.0',
    'Wrangler': '4.173.1',
}
DIGEST = 'sha256:' + '0' * 64
FRONTEND_PACKAGE = {
    'name': 'hookrelay-dashboard',
    'engines': {'node': '26.13.0', 'npm': '11.20.0'},
    'packageManager': 'npm@11.20.0',
    'dependencies': {'next': '16.5.0', 'react': '19.3.1', 'react-dom': '19.3.1'},
    'devDependencies': {'@playwright/test': '1.65.2', 'eslint': '9.39.5', 'eslint-config-next': '16.5.0',
                        'typescript': '5.9.3'},
}
FRONTEND_LOCK = {
    'lockfileVersion': 3,
    'packages': {'': {'name': 'hookrelay-dashboard'}} | {
        f'node_modules/{name}': {'version': version}
        for section in ('dependencies', 'devDependencies')
        for name, version in FRONTEND_PACKAGE[section].items()},
}


DOCS_SITE_PACKAGE = {
    'name': 'developer-docs',
    'engines': {'node': '26.13.0', 'npm': '11.20.0'},
    'packageManager': 'npm@11.20.0',
    'dependencies': {'astro': '7.5.1', '@astrojs/starlight': '0.43.3'},
    'devDependencies': {'@playwright/test': '1.65.2', 'playwright-core': '1.65.2', 'typescript': '5.9.3',
                        'eslint': '10.17.0', 'lighthouse': '13.8.0'},
}
DOCS_SITE_LOCK = {
    'lockfileVersion': 3,
    'packages': {'': {'name': 'developer-docs'}} | {
        f'node_modules/{name}': {'version': version}
        for section in ('dependencies', 'devDependencies')
        for name, version in DOCS_SITE_PACKAGE[section].items()},
}
DOCS_DEPLOY_PACKAGE = {
    'name': 'developer-docs-deploy',
    'engines': {'node': '26.13.0', 'npm': '11.20.0'},
    'packageManager': 'npm@11.20.0',
    'dependencies': {'wrangler': '4.173.1'},
}
DOCS_DEPLOY_LOCK = {
    'lockfileVersion': 3,
    'packages': {'': {'name': 'developer-docs-deploy'}, 'node_modules/wrangler': {'version': '4.173.1'}},
}
MARKETING_DEPLOY_PACKAGE = DOCS_DEPLOY_PACKAGE | {'name': 'marketing-site-deploy'}
MARKETING_DEPLOY_LOCK = {
    'lockfileVersion': 3,
    'packages': {'': {'name': 'marketing-site-deploy'}, 'node_modules/wrangler': {'version': '4.173.1'}},
}
MARKETING_SITE_PACKAGE = {
    'name': 'marketing-site',
    'engines': {'node': '26.13.0', 'npm': '11.20.0'},
    'packageManager': 'npm@11.20.0',
    'dependencies': {'astro': '7.5.1'},
    'devDependencies': {'@playwright/test': '1.65.2', 'playwright-core': '1.65.2', 'typescript': '5.9.3',
                        'eslint': '10.17.0', 'lighthouse': '13.8.0'},
}
MARKETING_SITE_LOCK = {
    'lockfileVersion': 3,
    'packages': {'': {'name': 'marketing-site'}} | {
        f'node_modules/{name}': {'version': version}
        for section in ('dependencies', 'devDependencies')
        for name, version in MARKETING_SITE_PACKAGE[section].items()},
}
RUN_SAMPLES = (f"  node: 'node:26.13.0-alpine3.24@{DIGEST}',\n"
               f"  python: 'python:3.13.18-alpine@{DIGEST}',\n"
               f"  go: 'golang:1.27.5-alpine3.24@{DIGEST}',\n"
               f"  java: 'eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST}',\n")


def table(header, rows):
    lines = [f'| {header} | Version | Note |', '|---|---:|---|']
    lines.extend(f'| {label} | {value} | note |' for label, value in rows.items())
    return '\n'.join(lines) + '\n'


class CheckStackVersionsTest(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.files = {
            'backend/gradle/libs.versions.toml': CATALOG,
            'backend/gradle.lockfile': LOCKFILE,
            'backend/gradle/wrapper/gradle-wrapper.properties':
                'distributionUrl=https\\://downloads.gradle.org/distributions/gradle-9.9.1-bin.zip\n',
            'backend/generate-wrapper.sh': 'GRADLE_VERSION="9.9.1"\n',
            'backend/Dockerfile': f'FROM eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST} AS build\n'
                                  'FROM eclipse-temurin:25.0.5_8-jre-noble\n',
            '.github/workflows/verify.yml': WORKFLOW,
            '.github/workflows/nightly.yml': NIGHTLY_WORKFLOW,
            '.github/workflows/nvd-refresh.yml': NIGHTLY_WORKFLOW,
            '.github/workflows/release.yml': RELEASE_WORKFLOW,
            'scripts/scan-containers.sh': "scanner='aquasec/trivy:0.76.2@sha256:abc'\n",
            'scripts/frontend-sbom.sh': "scanner='aquasec/trivy:0.76.2@sha256:abc'\n",
            'frontend/.nvmrc': '26.13.0\n',
            'frontend/package.json': json.dumps(FRONTEND_PACKAGE, indent=2) + '\n',
            'frontend/package-lock.json': json.dumps(FRONTEND_LOCK, indent=2) + '\n',
            'docs-site/.nvmrc': '26.13.0\n',
            'docs-site/package.json': json.dumps(DOCS_SITE_PACKAGE, indent=2) + '\n',
            'docs-site/package-lock.json': json.dumps(DOCS_SITE_LOCK, indent=2) + '\n',
            'docs-site/deploy/.nvmrc': '26.13.0\n',
            'docs-site/deploy/package.json': json.dumps(DOCS_DEPLOY_PACKAGE, indent=2) + '\n',
            'docs-site/deploy/package-lock.json': json.dumps(DOCS_DEPLOY_LOCK, indent=2) + '\n',
            'docs-site/scripts/run-samples.ts': RUN_SAMPLES,
            'docs-site/scripts/e2e-in-container.sh': f"image='mcr.microsoft.com/playwright:v1.65.2-noble@{DIGEST}'\n",
            'scripts/docs-site-sbom.sh': "scanner='aquasec/trivy:0.76.2@sha256:abc'\n",
            'scripts/docs-site-secret-scan.sh': "scanner='aquasec/trivy:0.76.2@sha256:abc'\n",
            'marketing-site/.nvmrc': '26.13.0\n',
            'marketing-site/deploy/.nvmrc': '26.13.0\n',
            'marketing-site/deploy/package.json': json.dumps(MARKETING_DEPLOY_PACKAGE, indent=2) + '\n',
            'marketing-site/deploy/package-lock.json': json.dumps(MARKETING_DEPLOY_LOCK, indent=2) + '\n',
            'marketing-site/package.json': json.dumps(MARKETING_SITE_PACKAGE, indent=2) + '\n',
            'marketing-site/package-lock.json': json.dumps(MARKETING_SITE_LOCK, indent=2) + '\n',
            'marketing-site/scripts/e2e-in-container.sh': f"image='mcr.microsoft.com/playwright:v1.65.2-noble@{DIGEST}'\n",
            'scripts/marketing-site-sbom.sh': "scanner='aquasec/trivy:0.76.2@sha256:abc'\n",
            'scripts/marketing-site-secret-scan.sh': "scanner='aquasec/trivy:0.76.2@sha256:abc'\n",
            'docker-compose.yml': 'services:\n  postgres:\n    image: postgres:18.7-alpine\n'
                                  '  rabbitmq:\n    image: rabbitmq:4.4.0-management\n'
                                  '  backend:\n    url: jdbc:postgresql://postgres:5432/db\n'
                                  f'  prometheus:\n    image: prom/prometheus:v3.16.0@{DIGEST}\n'
                                  f'  grafana:\n    image: grafana/grafana:13.3.2@{DIGEST}\n'
                                  f'  alertmanager:\n    image: prom/alertmanager:v0.35.1@{DIGEST}\n',
            'scripts/verify-compose.py': f"RECEIVER_IMAGE = 'python:3.13.18-alpine@{DIGEST}'\n"
                                         "{'image': 'postgres:18.7-alpine'}\n"
                                         "{'image': 'rabbitmq:4.4.0-management'}\n",
            'postman/newman/Dockerfile': f'FROM node:26.13.0-alpine3.24@{DIGEST}\nUSER node\n',
            'frontend/Dockerfile': f'FROM node:26.13.0-alpine3.24@{DIGEST} AS build\nRUN npm ci\n'
                                   f'FROM node:26.13.0-alpine3.24@{DIGEST}\nUSER node\n',
            'scripts/verify-dashboard-e2e.py': f"PLAYWRIGHT_IMAGE = 'mcr.microsoft.com/playwright:v1.65.2-noble@{DIGEST}'\n",
            'postman/newman/package.json': '{\n  "dependencies": {\n    "newman": "6.2.3"\n  }\n}\n',
            'postman/newman/package-lock.json': '{\n  "packages": {\n    "node_modules/newman": {\n'
                                                '      "version": "6.2.3"\n    }\n  }\n}\n',
            'backend/src/test/java/com/hookrelay/testsupport/containers/SharedContainers.java':
                'String POSTGRES_IMAGE = "postgres:18.7-alpine";\n'
                'String RABBITMQ_IMAGE = "rabbitmq:4.4.0-management";\n',
            'deploy/compose.prod.yml': f'services:\n  caddy:\n    image: caddy:2.11.9-alpine@{DIGEST}\n'
                                       f'  postgres:\n    image: postgres:18.7-alpine@{DIGEST}\n'
                                       f'  rabbitmq:\n    image: rabbitmq:4.4.0-management@{DIGEST}\n'
                                       f'  prometheus:\n    image: prom/prometheus:v3.16.0@{DIGEST}\n'
                                       f'  alertmanager:\n    image: prom/alertmanager:v0.35.1@{DIGEST}\n'
                                       f'  grafana:\n    image: grafana/grafana:13.3.2@{DIGEST}\n',
            'deploy/postgres/Dockerfile': f'FROM postgres:18.7@{DIGEST}\nUSER postgres\n',
            'deploy/keycloak/Dockerfile': f'FROM quay.io/keycloak/keycloak:26.8.2@{DIGEST} AS builder\n'
                                          'RUN /opt/keycloak/bin/kc.sh build\n'
                                          f'FROM quay.io/keycloak/keycloak:26.8.2@{DIGEST}\n',
            'deploy/staging-receiver/compose.yml': f'services:\n  receiver:\n    image: python:3.13.18-alpine@{DIGEST}\n'
                                                   f'  caddy:\n    image: caddy:2.11.9-alpine@{DIGEST}\n',
            'deploy/egress/verify-egress.sh': f"probe_image='python:3.13.18-alpine@{DIGEST}'\n",
            'deploy/azure/cloud-init.yaml': '      DOCKER_PACKAGES=(\n'
                                            '          docker-ce=5:29.10.1-1~ubuntu.24.04~noble\n'
                                            '          docker-ce-cli=5:29.10.1-1~ubuntu.24.04~noble\n'
                                            '          containerd.io=2.4.2-4~ubuntu.24.04~noble\n'
                                            '          docker-compose-plugin=5.8.1-1~ubuntu.24.04~noble\n'
                                            '      )\n',
            'AGENTS.md': '# Rules\n\n## 2. Current technology baseline\n\n'
                         + table('Area', {'Java': '25 LTS (Temurin 25.0.5+8)',
                                          'CycloneDX Gradle plugin': '3.6.1',
                                          'JSON': 'Jackson 3'})
                         + '\n## 3. Imports\n\n' + table('Area', {'Unrelated': '9.9.9'}),
            'docs/stack-versions.md': '# Baseline\n\n' + table('Layer', STACK_ROWS)
                                      + ''.join(f'Sample image `{line.strip()[line.strip().index("\'") + 1:-2]}`.\n'
                                                for line in RUN_SAMPLES.splitlines()),
        }

    def tearDown(self):
        self.directory.cleanup()

    def write(self, replacements=None):
        files = dict(self.files)
        for relative, (old, new) in (replacements or {}).items():
            self.assertIn(old, files[relative])
            files[relative] = files[relative].replace(old, new)
        for relative, text in files.items():
            path = self.root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding='utf-8')

    def failures(self):
        _, failures = stack_versions.check(self.root)
        return failures

    # ==================== MATCHING TESTS ====================

    def test_given_matching_sources_when_compared_then_passes(self):
        # Given
        self.write()

        # When
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = stack_versions.main(['--root', str(self.root)])

        # Then
        self.assertEqual([], self.failures())
        self.assertEqual(0, status)

    def test_given_java_plus_and_underscore_forms_when_normalised_then_equal(self):
        # Given
        spellings = ('25.0.5+8', '25.0.5_8', '25 LTS (Temurin 25.0.5+8)',
                     'Eclipse Temurin 25.0.5+8 (LTS)')

        # When
        normalised = {stack_versions.normalise(spelling) for spelling in spellings}

        # Then
        self.assertEqual({'25.0.5+8'}, normalised)

    # ==================== DRIFT TESTS ====================

    def test_given_doc_row_differs_when_compared_then_reports_label_and_values(self):
        # Given
        self.write({'docs/stack-versions.md': ('| Testcontainers | 2.0.5 |',
                                               '| Testcontainers | 1.20.6 |')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('Testcontainers documented 1.20.6, build uses 2.0.5', failures[0])
        self.assertIn('docs/stack-versions.md:', failures[0])

    def test_given_playwright_image_differs_from_the_test_package_when_compared_then_fails(self):
        cases = {
            'image of another release': (
                'scripts/verify-dashboard-e2e.py', ('playwright:v1.65.2-noble', 'playwright:v1.64.0-noble'),
                'Playwright: machine sources disagree'),
            'image without its digest': (
                'scripts/verify-dashboard-e2e.py', (f'-noble@{DIGEST}', '-noble'),
                'scripts/verify-dashboard-e2e.py: no Playwright version found'),
            'test package range': (
                'frontend/package.json', ('"@playwright/test": "1.65.2"', '"@playwright/test": "^1.65.2"'),
                'frontend/package.json: no Playwright version found'),
        }
        for label, (relative, replacement, expected) in cases.items():
            with self.subTest(label):
                # Given
                self.write({relative: replacement})

                # When
                failures = self.failures()

                # Then
                self.assertTrue(any(failure.startswith(expected) for failure in failures), failures)

    def test_given_dashboard_image_stage_unpinned_or_drifted_when_compared_then_fails(self):
        cases = {
            'runtime stage without digest': (
                f'FROM node:26.13.0-alpine3.24@{DIGEST}\nUSER node\n', 'FROM node:26.13.0-alpine3.24\nUSER node\n',
                'frontend/Dockerfile: no Node.js version found'),
            'build stage of another Node.js': (
                f'FROM node:26.13.0-alpine3.24@{DIGEST} AS build', f'FROM node:26.14.0-alpine3.24@{DIGEST} AS build',
                'Node.js: machine sources disagree'),
        }
        for label, (old, new, expected) in cases.items():
            with self.subTest(label):
                # Given
                self.write({'frontend/Dockerfile': (old, new)})

                # When
                failures = self.failures()

                # Then
                self.assertTrue(any(failure.startswith(expected) for failure in failures), failures)

    def test_given_agents_section_two_row_differs_when_compared_then_reports_agents_row(self):
        # Given
        self.write({'AGENTS.md': ('| CycloneDX Gradle plugin | 3.6.1 |',
                                  '| CycloneDX Gradle plugin | 3.5.1 |')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(['AGENTS.md:8: CycloneDX documented 3.5.1, build uses 3.6.1'], failures)

    def test_given_keycloak_build_stage_unpinned_or_drifted_when_compared_then_fails(self):
        cases = {
            'runtime stage without digest': (
                f'FROM quay.io/keycloak/keycloak:26.8.2@{DIGEST}\n', 'FROM quay.io/keycloak/keycloak:26.8.2\n',
                'deploy/keycloak/Dockerfile: no Keycloak version found'),
            'stages disagree': (
                f'FROM quay.io/keycloak/keycloak:26.8.2@{DIGEST}\n', f'FROM quay.io/keycloak/keycloak:26.8.1@{DIGEST}\n',
                'Keycloak: machine sources disagree'),
        }
        for label, (old, new, expected) in cases.items():
            with self.subTest(label):
                # Given
                self.write({'deploy/keycloak/Dockerfile': (old, new)})

                # When
                failures = self.failures()

                # Then
                self.assertTrue(any(expected in failure for failure in failures), failures)

    def test_given_image_tag_disagreement_between_files_when_compared_then_fails(self):
        # Given
        self.write({'scripts/verify-compose.py': ('postgres:18.7-alpine', 'postgres:18.6-alpine')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('PostgreSQL: machine sources disagree', failures[0])
        self.assertIn('scripts/verify-compose.py:2=18.6', failures[0])

    def test_given_java_source_disagreement_when_compared_then_fails(self):
        # Given
        self.write({'backend/Dockerfile': ('25.0.5_8-jre', '25.0.4_7-jre')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('Java: machine sources disagree', failures[0])

    def test_given_backend_scratch_seed_stage_when_compared_then_not_counted_as_an_unpinned_stage(self):
        # Given: the empty gradle-seed stage of backend/Dockerfile pulls no image
        self.write({'backend/Dockerfile': (f'FROM eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST} AS build\n',
                                           'FROM scratch AS gradle-seed\n\n'
                                           f'FROM eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST} AS build\n')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual([], failures)

    def test_given_backend_stage_of_another_image_when_compared_then_fails(self):
        # Given: only scratch is exempt from the count, not any other base image
        self.write({'backend/Dockerfile': (f'FROM eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST} AS build\n',
                                           'FROM gradle:9.9.3-jdk25 AS gradle-seed\n'
                                           f'FROM eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST} AS build\n')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(['backend/Dockerfile: no Java version found'], failures)

    def test_given_nightly_workflow_java_differs_when_compared_then_fails(self):
        # Given: the benchmark workflow (remediation step R5.4) pins an older JDK than the build
        self.write({'.github/workflows/nightly.yml': ("'25.0.5+8'", "'25.0.4+7'")})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('Java: machine sources disagree', failures[0])
        self.assertIn('.github/workflows/nightly.yml', failures[0])

    def test_given_release_workflow_pin_differs_when_compared_then_fails(self):
        cases = (
            ('java', ("'25.0.5+8'", "'25.0.4+7'"), 'Java: machine sources disagree'),
            ('trivy cache key', ('-0.76.2-', '-0.76.1-'), 'Trivy: machine sources disagree'),
            ('cosign', ("'v3.1.6'", "'v3.1.5'"), 'cosign documented 3.1.6, build uses 3.1.5'),
        )
        for label, replacement, expected in cases:
            with self.subTest(label):
                # Given: the release workflow (remediation step R8.2) drifts from the documented pin
                self.write({'.github/workflows/release.yml': replacement})

                # When
                failures = self.failures()

                # Then
                self.assertEqual(1, len(failures), failures)
                self.assertIn(expected, failures[0])

    # ==================== COMPLETENESS TESTS ====================

    def test_given_machine_pin_without_doc_row_when_compared_then_fails(self):
        # Given
        self.write({'docs/stack-versions.md': ('| Trivy | 0.76.2 | note |\n', '')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(
            ['Trivy 0.76.2 is pinned by .github/workflows/verify.yml:9 but has no row in '
             'docs/stack-versions.md'], failures)

    def test_given_unmapped_catalog_version_when_compared_then_fails(self):
        # Given
        self.write({'backend/gradle/libs.versions.toml': (
            'lombok = "1.18.48"\n', 'lombok = "1.18.48"\nokhttp = "5.1.0"\n')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('catalog version "okhttp" = "5.1.0" has no documented label', failures[0])

    def test_given_documented_version_without_machine_source_when_compared_then_fails(self):
        # Given
        self.write({'docs/stack-versions.md': (
            '| Trivy | 0.76.2 | note |\n', '| Trivy | 0.76.2 | note |\n| Kafka | 4.1.0 | note |\n')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('documented "Kafka" 4.1.0 has no machine source', failures[0])

    def test_given_observability_image_without_digest_when_compared_then_fails(self):
        # Given
        self.write({'docker-compose.yml': (f'grafana/grafana:13.3.2@{DIGEST}', 'grafana/grafana:13.3.2')})

        # When
        failures = self.failures()

        # Then
        self.assertIn('docker-compose.yml: no Grafana version found', failures)

    def test_given_receiver_image_without_digest_when_compared_then_fails(self):
        # Given
        self.write({'scripts/verify-compose.py': (f'python:3.13.18-alpine@{DIGEST}', 'python:3.13.18-alpine')})

        # When
        failures = self.failures()

        # Then
        self.assertIn('scripts/verify-compose.py: no Python (smoke receiver) version found', failures)

    def test_given_deploy_image_drift_when_compared_then_fails(self):
        cases = (
            ('deploy/postgres/Dockerfile', ('FROM postgres:18.7@', 'FROM postgres:18.6@'),
             'PostgreSQL: machine sources disagree'),
            ('deploy/compose.prod.yml', ('rabbitmq:4.4.0-management@', 'rabbitmq:4.4.1-management@'),
             'RabbitMQ: machine sources disagree'),
            ('deploy/staging-receiver/compose.yml', ('caddy:2.11.9-alpine', 'caddy:2.11.8-alpine'),
             'Caddy: machine sources disagree'),
            ('deploy/egress/verify-egress.sh', ('python:3.13.18-alpine', 'python:3.13.17-alpine'),
             'Python (smoke receiver): machine sources disagree'),
        )
        for relative, replacement, expected in cases:
            with self.subTest(relative):
                # Given: a beta deployment image (remediation step R8.3) drifts from the others
                self.write({relative: replacement})

                # When
                failures = self.failures()

                # Then
                self.assertEqual(1, len(failures), failures)
                self.assertIn(expected, failures[0])

    def test_given_azure_host_docker_pin_drift_when_compared_then_fails(self):
        cases = (
            (('docker-ce-cli=5:29.10.1-1', 'docker-ce-cli=5:29.10.0-1'),
             'Docker Engine: machine sources disagree'),
            (('containerd.io=2.4.2-4', 'containerd.io=2.4.1-1'), 'containerd'),
            (('docker-compose-plugin=5.8.1-1', 'docker-compose-plugin=5.8.0-1'),
             'Docker Compose plugin'),
        )
        for replacement, expected in cases:
            with self.subTest(expected):
                # Given: a Docker package pin of the Azure host (remediation step R8.3a) changes
                self.write({'deploy/azure/cloud-init.yaml': replacement})

                # When
                failures = self.failures()

                # Then
                self.assertEqual(1, len(failures), failures)
                self.assertIn(expected, failures[0])

    def test_given_azure_host_docker_package_unpinned_when_compared_then_fails(self):
        # Given: the engine is installed without a version
        self.write({'deploy/azure/cloud-init.yaml': (
            'docker-ce=5:29.10.1-1~ubuntu.24.04~noble\n', 'docker-ce\n')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(['deploy/azure/cloud-init.yaml: no Docker Engine version found'], failures)

    def test_given_deploy_caddy_image_without_digest_when_compared_then_fails(self):
        # Given
        self.write({'deploy/compose.prod.yml': (f'caddy:2.11.9-alpine@{DIGEST}', 'caddy:2.11.9-alpine')})

        # When
        failures = self.failures()

        # Then
        self.assertIn('deploy/compose.prod.yml: no Caddy version found', failures)

    def test_given_newman_version_range_when_compared_then_fails(self):
        # Given
        self.write({'postman/newman/package.json': ('"newman": "6.2.3"', '"newman": "^6.2.3"')})

        # When
        failures = self.failures()

        # Then
        self.assertIn('postman/newman/package.json: no Newman version found', failures)

    def test_given_single_line_newman_json_when_compared_then_passes(self):
        # Given: CodeRabbit PR #35 M19; the same pins saved without line breaks
        self.files['postman/newman/package.json'] = '{"dependencies":{"newman":"6.2.3"}}'
        self.files['postman/newman/package-lock.json'] = '{"packages":{"node_modules/newman":{"version":"6.2.3"}}}'
        self.write()

        # When
        failures = self.failures()

        # Then
        self.assertEqual([], failures)

    def test_given_newman_key_outside_dependencies_when_compared_then_only_the_pin_counts(self):
        # Given: a devDependencies or overrides entry named newman is not the pin
        self.files['postman/newman/package.json'] = (
            '{\n  "devDependencies": {\n    "newman": "9.9.9"\n  },\n  "overrides": {"newman": "8.8.8"},\n'
            '  "dependencies": {\n    "newman": "6.2.3"\n  }\n}\n')
        self.write()

        # When
        observations, errors = stack_versions.machine_observations(self.root)

        # Then
        self.assertEqual([], errors)
        self.assertEqual(['6.2.3', '6.2.3'], [o.value for o in observations if o.label == 'Newman'])

    def test_given_newman_pin_missing_or_malformed_when_compared_then_fails(self):
        cases = {'no dependencies key': ('postman/newman/package.json', '{"devDependencies": {"newman": "6.2.3"}}',
                                         'postman/newman/package.json: no Newman version found'),
                 'lock without the package': ('postman/newman/package-lock.json', '{"packages": {}}',
                                              'postman/newman/package-lock.json: no Newman version found'),
                 'tag instead of version': ('postman/newman/package.json', '{"dependencies": {"newman": "latest"}}',
                                            'postman/newman/package.json: no Newman version found'),
                 'not JSON': ('postman/newman/package-lock.json', '"newman": "6.2.3"\n}',
                              'postman/newman/package-lock.json: not valid JSON')}
        for label, (relative, text, expected) in cases.items():
            with self.subTest(label):
                # Given
                original = self.files[relative]
                self.files[relative] = text
                self.write()

                # When
                failures = self.failures()

                # Then
                self.files[relative] = original
                self.assertIn(expected, failures)

    def test_given_newman_image_node_differs_from_ci_node_when_compared_then_fails(self):
        # Given
        self.write({'postman/newman/Dockerfile': ('node:26.13.0-alpine3.24', 'node:24.12.0-alpine3.24')})

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('Node.js: machine sources disagree', failures[0])
        self.assertIn('postman/newman/Dockerfile:1=24.12.0', failures[0])

    def test_given_newman_build_stage_node_differs_when_compared_then_fails(self):
        # Given: a two-stage Newman image whose install stage drifts from the runtime stage
        self.files['postman/newman/Dockerfile'] = (
            f'FROM node:24.12.0-alpine3.24@{DIGEST} AS install\n'
            f'FROM node:26.13.0-alpine3.24@{DIGEST}\nUSER node\n')
        self.write()

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('Node.js: machine sources disagree', failures[0])
        self.assertIn('postman/newman/Dockerfile:1=24.12.0', failures[0])

    def test_given_newman_build_stage_without_digest_when_compared_then_fails(self):
        # Given: CodeRabbit PR #35; one stage omits the sha256 digest while another stage carries it
        self.files['postman/newman/Dockerfile'] = (
            'FROM node:26.13.0-alpine3.24 AS install\n'
            f'FROM node:26.13.0-alpine3.24@{DIGEST}\nUSER node\n')
        self.write()

        # When
        failures = self.failures()

        # Then
        self.assertEqual(1, len(failures))
        self.assertIn('postman/newman/Dockerfile: no Node.js version found', failures[0])

    def test_given_eslint_config_next_differs_from_next_when_compared_then_fails(self):
        # Given
        self.write({'frontend/package.json': ('"eslint-config-next": "16.5.0"', '"eslint-config-next": "16.4.6"')})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any(failure.startswith('Next.js: machine sources disagree')
                            and 'devDependencies.eslint-config-next=16.4.6' in failure
                            for failure in failures), failures)

    def test_given_frontend_pin_drift_when_compared_then_fails(self):
        cases = {
            'nvmrc': ('frontend/.nvmrc', '26.13.0\n', '26.12.1\n', 'Node.js', 'frontend/.nvmrc:1=26.12.1'),
            'packageManager': ('frontend/package.json', '"npm@11.20.0"', '"npm@11.21.3"', 'npm',
                               'packageManager=11.21.3'),
            'locked react-dom': ('frontend/package-lock.json',
                                 '"node_modules/react-dom": {\n      "version": "19.3.1"',
                                 '"node_modules/react-dom": {\n      "version": "19.3.0"', 'React',
                                 'node_modules/react-dom.version=19.3.0'),
            'locked typescript': ('frontend/package-lock.json',
                                  '"node_modules/typescript": {\n      "version": "5.9.3"',
                                  '"node_modules/typescript": {\n      "version": "5.9.2"', 'TypeScript',
                                  'node_modules/typescript.version=5.9.2'),
        }
        for case, (relative, old, new, label, detail) in cases.items():
            with self.subTest(case):
                # Given
                self.write({relative: (old, new)})

                # When
                failures = self.failures()

                # Then
                self.assertTrue(any(failure.startswith(f'{label}: machine sources disagree') and detail in failure
                                    for failure in failures), failures)

    def test_given_frontend_range_or_missing_pin_when_compared_then_fails(self):
        cases = {
            'caret range': ('"eslint": "9.39.5"', '"eslint": "^9.39.5"',
                            'frontend/package.json: no ESLint version found'),
            'packageManager without npm@': ('"npm@11.20.0"', '"11.20.0"',
                                            'frontend/package.json: no npm version found'),
            'engines.node removed': ('"node": "26.13.0",', '',
                                     'frontend/package.json: no Node.js version found'),
        }
        for case, (old, new, expected) in cases.items():
            with self.subTest(case):
                # Given
                self.write({'frontend/package.json': (old, new)})

                # When
                failures = self.failures()

                # Then
                self.assertIn(expected, failures)

    def test_given_documented_react_differs_when_compared_then_fails(self):
        # Given
        self.write({'docs/stack-versions.md': ('| React | 19.3.1 |', '| React | 19.2.0 |')})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any('React documented 19.2.0, build uses 19.3.1' in failure for failure in failures),
                        failures)

    def test_givenTrivyReferences_whenCompared_thenScanAndSbomScriptsUseTheSameDigest(self):
        # Given: the repository's six literals of the pinned Trivy image
        reference = re.compile(r'aquasec/trivy:[0-9][0-9.]*@sha256:[0-9a-f]{64}')
        references = {
            relative: reference.findall((ROOT / relative).read_text(encoding='utf-8'))
            for relative in ('scripts/scan-containers.sh', 'scripts/frontend-sbom.sh', 'scripts/docs-site-sbom.sh',
                             'scripts/docs-site-secret-scan.sh', 'scripts/marketing-site-sbom.sh',
                             'scripts/marketing-site-secret-scan.sh')
        }

        # When
        distinct = {found for found in references.values() for found in found}

        # Then
        self.assertTrue(all(len(found) == 1 for found in references.values()), references)
        self.assertEqual(1, len(distinct), references)

    def test_givenPlaywrightReferences_whenCompared_thenDashboardAndDocsSiteUseTheSameImage(self):
        # Given: the dashboard's, the documentation site's and the marketing site's literals of the pinned
        # Playwright image
        reference = re.compile(r'mcr\.microsoft\.com/playwright:v[0-9][0-9.]*-noble@sha256:[0-9a-f]{64}')
        references = {
            relative: reference.findall((ROOT / relative).read_text(encoding='utf-8'))
            for relative in ('scripts/verify-dashboard-e2e.py', 'docs-site/scripts/e2e-in-container.sh',
                             'marketing-site/scripts/e2e-in-container.sh')
        }

        # When
        distinct = {found for found in references.values() for found in found}

        # Then
        self.assertTrue(all(len(found) == 1 for found in references.values()), references)
        self.assertEqual(1, len(distinct), references)

    def test_givenDocsSiteSampleImageDrifts_whenCompared_thenFails(self):
        # Given: the Go sample image moves without its documentation row
        self.write({'docs-site/scripts/run-samples.ts': ("golang:1.27.5", "golang:1.27.6")})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any('Go documented 1.27.5, build uses 1.27.6' in failure for failure in failures), failures)

    def test_givenSampleImageDigestChangedWithoutItsDocumentation_whenCompared_thenFails(self):
        # Given: the Go sample image moves to another digest of the same tag
        other = 'sha256:' + '1' * 64
        self.write({'docs-site/scripts/run-samples.ts': (f"golang:1.27.5-alpine3.24@{DIGEST}", f"golang:1.27.5-alpine3.24@{other}")})

        # When
        failures = self.failures()

        # Then
        self.assertIn(f'docs-site/scripts/run-samples.ts: the go sample image golang:1.27.5-alpine3.24@{other} is not '
                      'documented by full reference in docs/stack-versions.md', failures)

    def test_givenReusedSampleImageDiffersFromItsRepositoryPin_whenCompared_thenFails(self):
        for key, relative, old, new in (
                ('python', 'scripts/verify-compose.py', f"RECEIVER_IMAGE = 'python:3.13.18-alpine@{DIGEST}'",
                 f"RECEIVER_IMAGE = 'python:3.13.18-alpine@sha256:{'2' * 64}'"),
                ('java', 'backend/Dockerfile', f'FROM eclipse-temurin:25.0.5_8-jdk-noble@{DIGEST} AS build',
                 f"FROM eclipse-temurin:25.0.5_8-jdk-noble@sha256:{'3' * 64} AS build")):
            with self.subTest(key=key):
                # Given: the repository pin moves (its digest only), the sample image does not
                self.write({relative: (old, new)})

                # When
                failures = self.failures()

                # Then
                self.assertTrue(any(f'the {key} sample image' in failure and f'differs from {relative}' in failure
                                    for failure in failures), failures)

    def test_givenRepositorySampleImages_whenCompared_thenDocumentedAndEqualToReusedPins(self):
        # Then: the repository itself passes the full-reference rule
        self.assertEqual([], stack_versions.sample_image_failures(ROOT))

    def test_givenDocsSitePlaywrightDiffersFromDashboard_whenCompared_thenMachineSourcesDisagree(self):
        # Given
        self.write({'docs-site/package.json': ('"@playwright/test": "1.65.2"', '"@playwright/test": "1.66.0"')})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any('Playwright: machine sources disagree' in failure for failure in failures), failures)

    def test_givenDocsSiteLighthouseDiffersFromItsLockOrRow_whenCompared_thenFails(self):
        # Given: the manifest moves to another Lighthouse, the lock file and docs/stack-versions.md do not
        self.write({'docs-site/package.json': ('"lighthouse": "13.8.0"', '"lighthouse": "13.9.0"')})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any('Lighthouse: machine sources disagree' in failure for failure in failures), failures)

    def test_givenDeployWranglerOrNodeDiffersFromItsLockRowOrTheSite_whenCompared_thenFails(self):
        # Given: Wrangler moves in a deploy manifest only, and separately a deploy .nvmrc moves alone;
        # the documentation deploy (DD.5) and the waitlist Worker's deploy project (MW.4) alike
        cases = [
            ('Wrangler: machine sources disagree', {'docs-site/deploy/package.json': ('"wrangler": "4.173.1"', '"wrangler": "4.174.0"')}),
            ('Node.js: machine sources disagree', {'docs-site/deploy/.nvmrc': ('26.13.0', '26.14.0')}),
            ('Wrangler: machine sources disagree', {'marketing-site/deploy/package.json': ('"wrangler": "4.173.1"', '"wrangler": "4.174.0"')}),
            ('Node.js: machine sources disagree', {'marketing-site/deploy/.nvmrc': ('26.13.0', '26.14.0')}),
        ]
        for expected, change in cases:
            with self.subTest(next(iter(change))):
                self.write(change)

                # When
                failures = self.failures()

                # Then
                self.assertTrue(any(expected in failure for failure in failures), failures)

    def test_givenDocsSiteEslintOnItsOwnLine_whenCompared_thenNotMixedWithTheDashboards(self):
        # Then: ESLint 10 of the site and ESLint 9 of the dashboard are two labels, both documented
        self.assertEqual([], [failure for failure in self.failures() if 'ESLint' in failure])

    def test_given_deployed_monitoring_image_drift_when_compared_then_fails(self):
        # Given: the deployment's Grafana is another version than the local profile's (ADR-040)
        self.write({'deploy/compose.prod.yml': (f'grafana/grafana:13.3.2@{DIGEST}', f'grafana/grafana:13.3.1@{DIGEST}')})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any('Grafana' in failure for failure in failures), failures)

    def test_givenMonitoringImages_whenCompared_thenTheDeploymentAndTheLocalProfilePinTheSameDigests(self):
        # Given: Prometheus, Alertmanager and Grafana of deploy/compose.prod.yml and docker-compose.yml
        pattern = re.compile(r'^\s*image:\s*((?:prom/prometheus|prom/alertmanager|grafana/grafana):\S+@sha256:[0-9a-f]{64})\s*$',
                             re.MULTILINE)

        # When
        deployed = sorted(pattern.findall((ROOT / 'deploy' / 'compose.prod.yml').read_text(encoding='utf-8')))
        local = sorted(pattern.findall((ROOT / 'docker-compose.yml').read_text(encoding='utf-8')))

        # Then
        self.assertEqual(3, len(deployed), deployed)
        self.assertEqual(local, deployed)

    def test_given_observability_doc_row_differs_when_compared_then_fails(self):
        # Given
        self.write({'docs/stack-versions.md': ('| Prometheus | v3.16.0 |', '| Prometheus | v3.15.1 |')})

        # When
        failures = self.failures()

        # Then
        self.assertTrue(any('Prometheus documented 3.15.1, build uses 3.16.0' in failure
                            for failure in failures), failures)

    def test_given_missing_machine_source_when_compared_then_fails(self):
        # Given
        self.write()
        (self.root / 'scripts' / 'scan-containers.sh').unlink()

        # When
        failures = self.failures()

        # Then
        self.assertEqual(['machine source missing: scripts/scan-containers.sh'], failures)


if __name__ == '__main__':
    unittest.main()
