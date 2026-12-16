"""The brand registry's shared library (brand/README.md): loading and validating brand/brand.json,
brand/frozen-identifiers.json and brand/check-scope.json, the design-token model of brand/tokens/,
and the brand matcher of the repository-wide brand check.

Used by scripts/build-brand.py (every generated output, the token gates and the rebrand rehearsal),
scripts/check-brand.py (the repository-wide check), deploy/keycloak/bin/render-realm.py and
scripts/check-keycloak-realm.py. The matcher is a port of docs-site/scripts/check-brand.ts (decision
D-DD29); both read the cases of brand/test-fixtures/brand-matcher.json in their tests, so the two
cannot drift apart. Standard library only.
"""
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BRAND_DIR = ROOT / 'brand'
BRAND_FILE = BRAND_DIR / 'brand.json'
SCHEMA_FILE = BRAND_DIR / 'brand.schema.json'
FROZEN_FILE = BRAND_DIR / 'frozen-identifiers.json'
SCOPE_FILE = BRAND_DIR / 'check-scope.json'
TOKENS_DIR = BRAND_DIR / 'tokens'
PRIMITIVES_FILE = TOKENS_DIR / 'primitives.tokens.json'
THEME_FILES = {'dark': TOKENS_DIR / 'theme.dark.tokens.json', 'light': TOKENS_DIR / 'theme.light.tokens.json'}
CONTRAST_FILE = TOKENS_DIR / 'contrast-pairs.json'
ALIASES_FILE = TOKENS_DIR / 'legacy-aliases.json'
DOCS_FILE = TOKENS_DIR / 'docs-starlight.json'
MATCHER_FIXTURE = BRAND_DIR / 'test-fixtures' / 'brand-matcher.json'
FONTS_DIR = BRAND_DIR / 'assets' / 'fonts'
# Files of FONTS_DIR besides the recorded ones: the checksum list itself and the code points each
# subset maps (written by brand/tools/fonts/build-fonts.sh, read by the dashboard's coverage test).
FONT_UNRECORDED = frozenset({'SHA256SUMS', 'coverage.txt'})


class BrandError(Exception):
    """The registry or one of its files is invalid."""


def read_json(path):
    try:
        return json.loads(Path(path).read_text(encoding='utf-8'))
    except (OSError, ValueError) as error:
        raise BrandError(f'{path}: cannot read: {error}') from error


# ---------------------------------------------------------------------------------------------------
# A JSON Schema 2020-12 validator for exactly the keywords brand/brand.schema.json uses.

ANNOTATIONS = frozenset({'$schema', '$id', '$comment', 'title', 'description'})
KEYWORDS = ANNOTATIONS | frozenset({'type', 'properties', 'required', 'additionalProperties', '$ref', '$defs',
                                    'const', 'pattern', 'minLength', 'maxLength'})
TYPES = {'object': dict, 'string': str, 'boolean': bool, 'array': list}


def validate(instance, schema, root=None, where='$'):
    """The list of violations of instance against schema. A keyword the validator does not know is
    an error of the schema itself, never silently ignored."""
    root = schema if root is None else root
    unknown = sorted(set(schema) - KEYWORDS)
    if unknown:
        raise BrandError(f'schema keyword(s) not supported by brand_registry.validate: {", ".join(unknown)}')
    if '$ref' in schema:
        reference = schema['$ref']
        if not reference.startswith('#/$defs/'):
            raise BrandError(f'unsupported $ref {reference}')
        return validate(instance, root['$defs'][reference[len('#/$defs/'):]], root, where)
    problems = []
    if 'const' in schema and instance != schema['const']:
        return [f'{where}: must be {schema["const"]!r}']
    expected = schema.get('type')
    if expected is not None:
        python_type = TYPES[expected]
        if not isinstance(instance, python_type) or (expected != 'boolean' and isinstance(instance, bool)):
            return [f'{where}: must be of type {expected}']
    if isinstance(instance, str):
        if 'minLength' in schema and len(instance) < schema['minLength']:
            problems.append(f'{where}: shorter than {schema["minLength"]} characters')
        if 'maxLength' in schema and len(instance) > schema['maxLength']:
            problems.append(f'{where}: longer than {schema["maxLength"]} characters')
        # Every pattern of brand.schema.json is anchored (^...$). fullmatch gives $ its JSON Schema
        # (ECMA-262) meaning, the end of the value; re.search would also accept a final newline.
        if 'pattern' in schema and not re.fullmatch(schema['pattern'], instance):
            problems.append(f'{where}: does not match {schema["pattern"]}')
    if isinstance(instance, dict):
        properties = schema.get('properties', {})
        for name in schema.get('required', []):
            if name not in instance:
                problems.append(f'{where}: missing required property {name}')
        if schema.get('additionalProperties', True) is False:
            problems += [f'{where}: unknown property {name}' for name in instance if name not in properties]
        for name, subschema in properties.items():
            if name in instance:
                problems += validate(instance[name], subschema, root, f'{where}.{name}')
    return problems


def registry_problems(brand):
    """The rules a JSON Schema cannot state: the marketing site's origin is neither the product's domain
    nor a subdomain of it (plan SEC-15), so the site never shares the product's cookies or origin."""
    host = brand['marketing']['origin'].split('://', 1)[-1].lower()
    domain = brand['domain'].lower()
    if host == domain or host.endswith('.' + domain):
        return [f'$.marketing.origin: {host} lies on the product domain {domain}; the marketing site needs its own']
    return []


def load_brand(path=BRAND_FILE, schema_path=SCHEMA_FILE):
    """brand/brand.json, validated against brand/brand.schema.json and registry_problems()."""
    brand = read_json(path)
    problems = validate(brand, read_json(schema_path))
    problems = problems or registry_problems(brand)
    if problems:
        raise BrandError(f'{path}: ' + '; '.join(problems))
    return brand


# ---------------------------------------------------------------------------------------------------
# Frozen and migrating identifiers.

STATUSES = frozenset({'frozen', 'migrating', 'internal'})
CATEGORIES = frozenset({'internal', 'public-api', 'auth-issuer', 'persisted-binding'})
IDENTIFIER_KEYS = frozenset({'id', 'value', 'status', 'category', 'definedIn', 'reason', 'renamePlan', 'decision',
                             'spellings', 'pending', 'derivedFrom'})


def load_frozen(path=FROZEN_FILE):
    """brand/frozen-identifiers.json, checked for shape: unique ids, known statuses and categories."""
    document = read_json(path)
    if set(document) != {'$comment', 'identifiers', 'internalPatterns'}:
        raise BrandError(f'{path}: top-level keys must be $comment, identifiers and internalPatterns')
    seen = set()
    for entry in document['identifiers']:
        missing = {'id', 'value', 'status', 'category', 'definedIn', 'reason', 'renamePlan'} - set(entry)
        unknown = set(entry) - IDENTIFIER_KEYS
        if missing or unknown:
            raise BrandError(f'{path}: identifier {entry.get("id")!r}: missing {sorted(missing)}, unknown {sorted(unknown)}')
        if entry['id'] in seen:
            raise BrandError(f'{path}: duplicate identifier id {entry["id"]}')
        seen.add(entry['id'])
        if entry['status'] not in STATUSES or entry['category'] not in CATEGORIES:
            raise BrandError(f'{path}: identifier {entry["id"]}: unknown status or category')
        if not all(isinstance(value, str) and value for value in [entry['value'], *entry.get('spellings', [])]):
            raise BrandError(f'{path}: identifier {entry["id"]}: value and spellings must be non-empty strings')
    for entry in document['internalPatterns']:
        if set(entry) != {'id', 'pattern', 'reason'}:
            raise BrandError(f'{path}: internal pattern entries need exactly id, pattern and reason')
        re.compile(entry['pattern'])
    return document


def frozen_value(frozen, identifier):
    """The value of one identifier by id."""
    for entry in frozen['identifiers']:
        if entry['id'] == identifier:
            return entry['value']
    raise BrandError(f'frozen-identifiers.json has no identifier {identifier}')


def allowed_spellings(frozen):
    """Every exact spelling the brand check accepts, longest first, so a longer token is cut out whole:
    an entry's spellings when it lists them (the realm id is accepted as /realms/hookrelay, never bare),
    else its value."""
    spellings = set()
    for entry in frozen['identifiers']:
        spellings.update(entry.get('spellings') or [entry['value']])
    return sorted(spellings, key=lambda spelling: (-len(spelling), spelling))


def allowed_patterns(frozen):
    return [re.compile(entry['pattern']) for entry in frozen['internalPatterns']]


def load_scope(path=SCOPE_FILE):
    document = read_json(path)
    if set(document) != {'$comment', 'roots', 'generated', 'skip'}:
        raise BrandError(f'{path}: top-level keys must be $comment, roots, generated and skip')
    for entry in document['skip']:
        if set(entry) != {'path', 'reason'} or not entry['reason'].strip():
            raise BrandError(f'{path}: every skip entry needs a path and a reason')
    return document


# ---------------------------------------------------------------------------------------------------
# The brand matcher (docs-site/scripts/check-brand.ts, ported).

# Between two words of a name: separators (with the Unicode hyphens and dashes U+2010 to U+2015),
# opening and closing tags, HTML and JSX comments, and named entities. A comment ends at its first
# terminator, so text between two comments never joins.
JOINER = (r'(?:[-_.*\s\u00a0\u00ad\u200b-\u200d\u2010-\u2015\u2060]|</?[a-z][a-z0-9.]*\b[^<>]*>'
          r'|<!--(?:(?!-->)[\s\S])*-->|\{\s*/\*(?:(?!\*/)[\s\S])*\*/\s*\}|&[A-Za-z][A-Za-z0-9]*;)*')
NOT_ALNUM_BEFORE = r'(?<![^\W_])'
NOT_ALNUM_AFTER = r'(?![^\W_])'
NOT_LETTER_BEFORE = r'(?<![^\W\d_])'
NOT_LOWER_AFTER = r'(?![a-z\u00df-\u00f6\u00f8-\u00ff])'
ENTITIES = {'nbsp': '\u00a0', 'shy': '\u00ad', 'amp': '&', 'zwsp': '\u200b', 'zwj': '\u200d', 'zwnj': '\u200c'}
# Replaces a cut-out token: neither a letter, a digit nor a joiner, so the text around it cannot join.
CUT = '\x00'


def brand_names(brand):
    """The names and domains the check looks for: the current brand and the contract sources' spelling."""
    names = [brand['productName'], brand['shortName'], brand['wordmark']['text'], brand['contractSources']['productName']]
    domains = [brand['domain'], brand['contractSources']['domain']]
    return {'names': list(dict.fromkeys(names)), 'domains': list(dict.fromkeys(domains))}


def words(name):
    return [part for part in re.split(r'[\s-]+|(?<=[a-z0-9])(?=[A-Z])', name) if part]


def canonical_forms(name):
    """PascalCase, camelCase, lower case and upper case of a name."""
    pascal = ''.join(part[0].upper() + part[1:] for part in words(name))
    camel = pascal[0].lower() + pascal[1:]
    return list(dict.fromkeys([pascal, camel, pascal.lower(), pascal.upper()]))


def brand_patterns(names):
    """The two passes: every spelling of every name and domain at word boundaries in any case, and the
    canonical forms inside identifiers, case-sensitively, at a camelCase boundary."""
    alternatives = [r'\s*\.\s*'.join(JOINER.join(re.escape(word) for word in words(label)) for label in domain.split('.'))
                    for domain in names['domains']]
    alternatives += [JOINER.join(re.escape(word) for word in words(name)) for name in names['names']]
    forms = [('' if form[0].isupper() else NOT_LETTER_BEFORE) + re.escape(form)
             for name in names['names'] for form in canonical_forms(name)]
    return [re.compile(f'{NOT_ALNUM_BEFORE}(?:{"|".join(alternatives)}){NOT_ALNUM_AFTER}', re.IGNORECASE),
            re.compile(f'(?:{"|".join(forms)}){NOT_LOWER_AFTER}')]


def _character(code_point, reference):
    return chr(code_point) if 0 < code_point <= 0x10FFFF else reference


def _escape(match):
    """A Java or JavaScript source escape (\\u200b, \\u{57}) decoded; a control character stays as
    written, so line numbers stay right."""
    code_point = int(match[1] or match[2], 16)
    return _character(code_point, match[0]) if code_point >= 0x20 else match[0]


def normalise(text):
    """Source escapes and entities decoded, JSX string spacers unwrapped and invisible characters
    removed; newlines kept."""
    text = re.sub(r'\\u\{([0-9a-f]{1,6})\}|\\u([0-9a-f]{4})', _escape, text, flags=re.IGNORECASE)
    text = re.sub(r'&#x([0-9a-f]+);?', lambda match: _character(int(match[1], 16), match[0]), text, flags=re.IGNORECASE)
    text = re.sub(r'&#(\d+);?', lambda match: _character(int(match[1]), match[0]), text)
    text = re.sub(r'&([a-z]+);', lambda match: ENTITIES.get(match[1].lower(), match[0]), text, flags=re.IGNORECASE)
    text = re.sub(r'\{\s*([\'"`])([^\'"`\n]*)\1\s*\}', r'\2', text)
    return re.sub('[\u00ad\u200b-\u200d\u2060\ufeff]', '', text)


# Around an accepted spelling that starts or ends with a letter or digit: no letter, digit, underscore
# or hyphen, and no dot that continues into a word (a sentence's full stop is fine).
TOKEN_BEFORE = r'(?<![\w-])(?<!\w\.)'
TOKEN_AFTER = r'(?![\w-])(?!\.\w)'


def spelling_pattern(spelling):
    """An exact spelling as a whole token: where it starts or ends with a letter or digit, it may not
    run on into a longer identifier (hookrelay-dashboard is accepted, hookrelay-dashboardsuite,
    hookrelay-dashboard.example and, for the spelling name: hookrelay, name: hookrelay-other are not)."""
    before = TOKEN_BEFORE if spelling[0].isalnum() else ''
    after = TOKEN_AFTER if spelling[-1].isalnum() else ''
    return re.compile(before + re.escape(spelling) + after)


def cut_allowed(text, spellings=(), patterns=()):
    """The text with every allowed spelling and internal-pattern match blanked out, positions kept."""
    def blank(match):
        return CUT * len(match[0])
    for pattern in [*patterns, *(spelling_pattern(spelling) for spelling in spellings)]:
        text = pattern.sub(blank, text)
    return text


def findings(text, patterns, spellings=(), allowed=()):
    """Every brand match in text as (line, match); overlapping matches count once, the longer first."""
    normalised = cut_allowed(normalise(text), spellings, allowed)
    matches = sorted((match for pattern in patterns for match in pattern.finditer(normalised)),
                     key=lambda match: (match.start(), -len(match[0])))
    kept = []
    for match in matches:
        if not kept or match.start() >= kept[-1].end():
            kept.append(match)
    return [(normalised.count('\n', 0, match.start()) + 1, re.sub(r'\s+', ' ', match[0])) for match in kept]


# ---------------------------------------------------------------------------------------------------
# Design tokens: a minimal subset of the Design Tokens Community Group format ($value, $type,
# $description, {alias} references; group-level $description).

TOKEN_TYPES = frozenset({'color', 'fontFamily', 'dimension', 'number', 'fontWeight', 'duration', 'cubicBezier'})
ALIAS = re.compile(r'^\{([a-z0-9-]+(?:\.[a-z0-9-]+)*)\}$')
HEX = re.compile(r'^#[0-9a-f]{6}$')
SEGMENT = re.compile(r'^[a-z0-9]+(?:-[a-z0-9]+)*$')


def flatten(tree, prefix=(), where='tokens'):
    """{path tuple: token} of one token file, in file order; refuses unknown $ keys and bad names."""
    tokens = {}
    for key, node in tree.items():
        if key == '$description':
            continue
        if key.startswith('$') or not SEGMENT.match(key) or not isinstance(node, dict):
            raise BrandError(f'{where}: invalid token or group name {".".join(prefix + (key,))}')
        path = prefix + (key,)
        if '$value' in node:
            extra = set(node) - {'$value', '$type', '$description'}
            if extra or node.get('$type') not in TOKEN_TYPES:
                raise BrandError(f'{where}: token {".".join(path)} needs a known $type and no other keys ({sorted(extra)})')
            tokens[path] = node
        else:
            tokens.update(flatten(node, path, where))
    return tokens


def load_tokens():
    """{'primitives': {...}, 'dark': {...}, 'light': {...}, 'pairs': [...], 'aliases': {...}, 'docs': {...}}:
    the parsed token files; 'aliases' maps a dashboard custom-property name (without --hr-) to the role it
    reads, and 'docs' is the documentation site's Starlight mapping (themes, derived, pairs)."""
    return {'primitives': flatten(read_json(PRIMITIVES_FILE), where=PRIMITIVES_FILE.name),
            **{theme: flatten(read_json(path), where=path.name) for theme, path in THEME_FILES.items()},
            'pairs': read_json(CONTRAST_FILE)['pairs'],
            'aliases': read_json(ALIASES_FILE)['aliases'],
            'docs': {key: value for key, value in read_json(DOCS_FILE).items() if key in ('themes', 'derived', 'pairs')}}


def resolve(path, primitives, theme=None):
    """The literal value of a token path, following {alias} references (at most 8 deep)."""
    for _ in range(8):
        token = (theme or {}).get(path) or primitives.get(path)
        if token is None:
            raise BrandError(f'unresolved token {".".join(path)}')
        value = token['$value']
        reference = ALIAS.match(value) if isinstance(value, str) else None
        if not reference:
            return value
        path = tuple(reference[1].split('.'))
    raise BrandError(f'alias chain too deep at {".".join(path)}')


def luminance(hex_colour):
    channels = [int(hex_colour[index:index + 2], 16) / 255 for index in (1, 3, 5)]
    linear = [channel / 12.92 if channel <= 0.04045 else ((channel + 0.055) / 1.055) ** 2.4 for channel in channels]
    return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]


def contrast(first, second):
    """The WCAG 2.x contrast ratio of two #rrggbb colours."""
    high, low = sorted((luminance(first), luminance(second)), reverse=True)
    return (high + 0.05) / (low + 0.05)


# ---------------------------------------------------------------------------------------------------
# The shared typefaces (brand/assets/fonts/, written by brand/tools/fonts/build-fonts.sh).

def font_sums(directory=FONTS_DIR):
    """{file name: SHA-256} of the directory's SHA256SUMS ('#' lines are comments)."""
    sums = {}
    for line in (Path(directory) / 'SHA256SUMS').read_text(encoding='utf-8').splitlines():
        if not line.strip() or line.startswith('#'):
            continue
        match = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9._-]+)', line)
        if not match:
            raise BrandError(f'{directory}/SHA256SUMS: malformed line {line!r}')
        sums[match[2]] = match[1]
    return sums


def font_problems(directory=FONTS_DIR):
    """The typefaces' integrity problems: a recorded file that is missing or has another SHA-256, and a
    file that SHA256SUMS does not record (another weight or subset would ship unchecked)."""
    directory = Path(directory)
    sums = font_sums(directory)
    problems = []
    for name, recorded in sums.items():
        path = directory / name
        if not path.is_file():
            problems.append(f'brand/assets/fonts/{name}: recorded in SHA256SUMS but missing')
        elif hashlib.sha256(path.read_bytes()).hexdigest() != recorded:
            problems.append(f'brand/assets/fonts/{name}: SHA-256 differs from SHA256SUMS (rebuild with'
                            ' brand/tools/fonts/build-fonts.sh and review)')
    for path in sorted(directory.iterdir()):
        if path.name not in sums and path.name not in FONT_UNRECORDED:
            problems.append(f'brand/assets/fonts/{path.name}: not recorded in SHA256SUMS')
    return problems
