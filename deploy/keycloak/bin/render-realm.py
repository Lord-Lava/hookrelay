#!/usr/bin/env python3
"""Render the Keycloak realm import file of the beta deployment (step A.1 of docs/AUTH_PLAN.md).

Reads deploy/keycloak/realm/hookrelay-realm.json and the deployment variables of deploy/.env.prod,
replaces the environment tokens, and writes ${HOOKRELAY_RUNTIME_DIR}/keycloak-import/hookrelay-realm.json
(directory 0755, file 0644), which deploy/compose.prod.yml mounts read-only at
/opt/keycloak/data/import. deploy/bin/deploy.sh runs it before every `up`; Keycloak reads the file
only when the realm does not exist yet (--import-realm skips an existing realm), so later realm
changes are change scripts (deploy/keycloak/changes/README.md).

Tokens (the only ones accepted; any other @NAME@ token refuses the render):
  @HOOKRELAY_DASHBOARD_ORIGIN@   https://<HOOKRELAY_DASHBOARD_HOST>
  @HOOKRELAY_AUTH_ORIGIN@        https://<HOOKRELAY_AUTH_HOST>
  @BRAND_PRODUCT_NAME@           productName of the brand registry, brand/brand.json (validated
                                 against brand/brand.schema.json): the realm's displayName and the
                                 client names on Keycloak's sign-in, account and email pages

scripts/build-brand.py writes the local realm (config/keycloak/hookrelay-realm.local.json) from the
same template with render(), so the two cannot drift.

The realm file holds no secret (scripts/check-keycloak-realm.py refuses one), so neither does the
output. Standard library only. Usage:

  deploy/keycloak/bin/render-realm.py [--env-file deploy/.env.prod] [--template FILE] [--brand FILE]
                                      [--output-dir DIR]

--output-dir replaces ${HOOKRELAY_RUNTIME_DIR}/keycloak-import (scripts/verify-compose-prod.py --live
uses it). Exit status 1 on any refusal, 2 on a usage error.
"""
import argparse
import json
import os
import re
import sys
import tempfile
from pathlib import Path

DEPLOY = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(DEPLOY.parent / 'scripts'))
import brand_registry  # noqa: E402

TEMPLATE = DEPLOY / 'keycloak' / 'realm' / 'hookrelay-realm.json'
ENV_FILE = DEPLOY / '.env.prod'
OUTPUT_NAME = 'hookrelay-realm.json'
TOKEN = re.compile(r'@([A-Z][A-Z0-9_]*)@')
# Token -> the host variable of deploy/.env.prod whose https origin replaces it.
TOKENS = {'HOOKRELAY_DASHBOARD_ORIGIN': 'HOOKRELAY_DASHBOARD_HOST', 'HOOKRELAY_AUTH_ORIGIN': 'HOOKRELAY_AUTH_HOST'}
# Token -> the brand registry field that replaces it.
BRAND_TOKENS = {'BRAND_PRODUCT_NAME': 'productName'}
HOST = re.compile(r'^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$')
SETTING = re.compile(r'^([A-Z][A-Z0-9_]*)=(.*)$')


class RenderError(Exception):
    pass


def read_settings(text):
    """KEY=VALUE lines of a deployment environment file; comments and blank lines are skipped. The
    file format is the one deploy/bin/deploy.sh checks (no quotes, no export, no inline comments)."""
    settings = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.startswith('#'):
            continue
        match = SETTING.match(line)
        if not match:
            raise RenderError(f'line {number} of the environment file is not a plain KEY=VALUE line')
        settings[match.group(1)] = match.group(2)
    return settings


def origins(settings):
    values = {}
    for token, variable in TOKENS.items():
        host = settings.get(variable, '')
        if not HOST.match(host):
            raise RenderError(f'{variable} must be a lower-case DNS name, found {host!r}')
        values[token] = f'https://{host}'
    return values


def brand_values(brand):
    """The brand tokens' replacements, escaped for a JSON string (the schema already refuses quotes)."""
    return {token: json.dumps(brand[field])[1:-1] for token, field in BRAND_TOKENS.items()}


def render(template, values):
    """The template with every token replaced; refuses unknown tokens and invalid JSON."""
    unknown = sorted(set(TOKEN.findall(template)) - set(values))
    if unknown:
        raise RenderError(f'unknown token(s) in the realm template: {", ".join("@" + name + "@" for name in unknown)}')
    rendered = TOKEN.sub(lambda match: values[match.group(1)], template)
    try:
        realm = json.loads(rendered)
    except ValueError as error:
        raise RenderError(f'the rendered realm is not valid JSON: {error}') from error
    if realm.get('realm') != 'hookrelay':
        raise RenderError('the rendered file does not define realm hookrelay')
    return rendered


def write(directory, text):
    """Writes directory/hookrelay-realm.json atomically: directory 0755, file 0644."""
    directory.mkdir(mode=0o755, parents=True, exist_ok=True)
    directory.chmod(0o755)
    handle, temporary = tempfile.mkstemp(prefix='.hookrelay-realm.', dir=directory)
    try:
        with os.fdopen(handle, 'w', encoding='utf-8') as file:
            file.write(text)
        os.chmod(temporary, 0o644)
        os.replace(temporary, directory / OUTPUT_NAME)
    except BaseException:
        Path(temporary).unlink(missing_ok=True)
        raise
    return directory / OUTPUT_NAME


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--env-file', type=Path, default=Path(os.environ.get('HOOKRELAY_ENV_FILE', ENV_FILE)))
    parser.add_argument('--template', type=Path, default=TEMPLATE)
    parser.add_argument('--brand', type=Path, default=brand_registry.BRAND_FILE)
    parser.add_argument('--output-dir', type=Path)
    args = parser.parse_args(argv)
    try:
        settings = read_settings(args.env_file.read_text(encoding='utf-8'))
        if args.output_dir is None:
            runtime = settings.get('HOOKRELAY_RUNTIME_DIR', '')
            if not runtime.startswith('/'):
                raise RenderError('HOOKRELAY_RUNTIME_DIR must be an absolute directory in the environment file')
            args.output_dir = Path(runtime) / 'keycloak-import'
        values = origins(settings) | brand_values(brand_registry.load_brand(args.brand))
        rendered = render(args.template.read_text(encoding='utf-8'), values)
        path = write(args.output_dir, rendered)
    except (RenderError, brand_registry.BrandError, OSError) as error:
        print(f'render-realm: {error}', file=sys.stderr)
        return 1
    print(f'render-realm: wrote {path} (realm hookrelay, imported by Keycloak only when the realm does not exist)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
