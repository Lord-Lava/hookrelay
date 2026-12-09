#!/usr/bin/env python3
"""Stamp and fail-closed verification for HookRelay's cached OWASP Dependency-Check database.

Two subcommands operate on a Dependency-Check ``data.directory`` containing ``odc.mv.db``:

- ``stamp --data-dir DIR`` validates that ``odc.mv.db`` is a non-empty regular file with no
  active H2 lock files present, computes its SHA-256 digest and byte size, and atomically writes
  ``hookrelay-nvd-meta.json`` with a UTC timestamp.
- ``verify --data-dir DIR --max-age-hours HOURS`` enforces that ``odc.mv.db`` and
  ``hookrelay-nvd-meta.json`` exist, no H2 lock files exist, the schema version is supported,
  the SHA-256 digest and byte size match ``odc.mv.db``, the timestamp is timezone-aware and not
  excessively in the future, and ``age <= HOURS``. Any failure exits non-zero (fail closed).

Standard library only.
"""
import argparse
import hashlib
import json
import math
import os
import re
import sys
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

SCHEMA_VERSION = 1
DB_FILENAME = 'odc.mv.db'
METADATA_FILENAME = 'hookrelay-nvd-meta.json'
SHA256_HEX_RE = re.compile(r'^[0-9a-f]{64}$')
MAX_FUTURE_SKEW_SECONDS = 300
HASH_CHUNK_BYTES = 1024 * 1024


class NvdCacheError(RuntimeError):
    """Raised when an NVD cache directory fails integrity or freshness validation."""


def _sha256_file(path):
    digest = hashlib.sha256()
    with path.open('rb') as handle:
        while True:
            chunk = handle.read(HASH_CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _parse_utc_timestamp(raw_value, field_name):
    if not isinstance(raw_value, str) or not raw_value.strip():
        raise NvdCacheError(f'{field_name} must be a non-empty ISO-8601 timestamp string')
    text = raw_value.strip()
    if text.endswith('Z'):
        text = text[:-1] + '+00:00'
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError as exc:
        raise NvdCacheError(f'{field_name} is not a valid ISO-8601 timestamp: {raw_value!r}') from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise NvdCacheError(f'{field_name} must include a timezone offset: {raw_value!r}')
    return parsed.astimezone(timezone.utc)


def _validate_db_file(data_dir):
    if not data_dir.is_dir():
        raise NvdCacheError(f'NVD data directory does not exist: {data_dir}')
    lock_files = sorted(path.name for path in data_dir.glob('*.lock*'))
    if lock_files:
        raise NvdCacheError(
            f'NVD data directory contains active or stale lock files: {", ".join(lock_files)}')
    db_path = data_dir / DB_FILENAME
    if not db_path.is_file():
        raise NvdCacheError(f'Missing Dependency-Check database file: {db_path}')
    size_bytes = db_path.stat().st_size
    if size_bytes <= 0:
        raise NvdCacheError(f'Dependency-Check database file is empty: {db_path}')
    return db_path, size_bytes


def stamp_cache(data_dir, now=None, source_workflow=None, source_run_id=None):
    """Validate an updated NVD data directory and atomically write ``hookrelay-nvd-meta.json``."""
    data_dir = Path(data_dir)
    db_path, size_bytes = _validate_db_file(data_dir)
    sha256_hex = _sha256_file(db_path)
    timestamp = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    payload = {
        'schema_version': SCHEMA_VERSION,
        'db_file': DB_FILENAME,
        'db_size_bytes': size_bytes,
        'db_sha256': sha256_hex,
        'updated_at': timestamp.isoformat(),
    }
    if source_workflow:
        payload['source_workflow'] = source_workflow
    if source_run_id:
        payload['source_run_id'] = source_run_id

    meta_path = data_dir / METADATA_FILENAME
    fd, tmp_name = tempfile.mkstemp(prefix='.hookrelay-nvd-meta-', suffix='.tmp', dir=data_dir)
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as handle:
            json.dump(payload, handle, indent=2, sort_keys=True)
            handle.write('\n')
        os.replace(tmp_path, meta_path)
    except Exception:
        if tmp_path.exists():
            tmp_path.unlink()
        raise
    return payload


def verify_cache(data_dir, max_age_hours=24.0, now=None):
    """Fail closed unless ``data_dir`` holds an intact, stamped NVD DB within ``max_age_hours``."""
    if isinstance(max_age_hours, bool) or not math.isfinite(max_age_hours) or max_age_hours <= 0:
        raise NvdCacheError(f'--max-age-hours must be a finite number > 0, got {max_age_hours!r}')

    data_dir = Path(data_dir)
    db_path, actual_size = _validate_db_file(data_dir)

    meta_path = data_dir / METADATA_FILENAME
    if not meta_path.is_file():
        raise NvdCacheError(f'Missing NVD cache stamp metadata: {meta_path}')
    try:
        metadata = json.loads(meta_path.read_text(encoding='utf-8'))
    except (OSError, json.JSONDecodeError) as exc:
        raise NvdCacheError(f'Unreadable NVD cache stamp metadata {meta_path}: {exc}') from exc

    if not isinstance(metadata, dict):
        raise NvdCacheError('NVD cache metadata must be a JSON object')

    schema_version = metadata.get('schema_version')
    if isinstance(schema_version, bool) or schema_version != SCHEMA_VERSION:
        raise NvdCacheError(
            f'Unsupported NVD cache metadata schema_version: {schema_version!r}')

    if metadata.get('db_file') != DB_FILENAME:
        raise NvdCacheError(
            f'Unexpected db_file in NVD cache metadata: {metadata.get("db_file")!r}')

    recorded_size = metadata.get('db_size_bytes')
    if isinstance(recorded_size, bool) or not isinstance(recorded_size, int) or recorded_size <= 0:
        raise NvdCacheError(f'Invalid db_size_bytes in NVD cache metadata: {recorded_size!r}')
    if recorded_size != actual_size:
        raise NvdCacheError(
            f'NVD database size mismatch: metadata={recorded_size}, actual={actual_size}')

    recorded_sha256 = metadata.get('db_sha256')
    if not isinstance(recorded_sha256, str) or not SHA256_HEX_RE.match(recorded_sha256):
        raise NvdCacheError(f'Invalid db_sha256 in NVD cache metadata: {recorded_sha256!r}')
    actual_sha256 = _sha256_file(db_path)
    if recorded_sha256 != actual_sha256:
        raise NvdCacheError(
            f'NVD database SHA-256 mismatch: metadata={recorded_sha256}, actual={actual_sha256}')

    updated_at = _parse_utc_timestamp(metadata.get('updated_at'), 'updated_at')
    current_time = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    if updated_at > current_time + timedelta(seconds=MAX_FUTURE_SKEW_SECONDS):
        raise NvdCacheError(
            f'NVD cache updated_at {updated_at.isoformat()} is too far ahead of '
            f'current time {current_time.isoformat()}')

    age = max(timedelta(0), current_time - updated_at)
    max_age = timedelta(hours=max_age_hours)
    if age > max_age:
        age_hours = age.total_seconds() / 3600.0
        raise NvdCacheError(
            f'NVD database cache is stale: age {age_hours:.2f}h exceeds maximum {max_age_hours}h '
            f'(updated_at={updated_at.isoformat()})')

    return {
        'db_size_bytes': actual_size,
        'db_sha256': actual_sha256,
        'updated_at': updated_at.isoformat(),
        'age_seconds': round(age.total_seconds(), 2),
        'max_age_hours': max_age_hours,
    }


def _build_parser():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    subparsers = parser.add_subparsers(dest='command', required=True)

    stamp_parser = subparsers.add_parser(
        'stamp', help='Validate odc.mv.db and write hookrelay-nvd-meta.json.')
    stamp_parser.add_argument('--data-dir', type=Path, required=True, help='NVD cache directory')
    stamp_parser.add_argument(
        '--source-workflow', default=os.environ.get('GITHUB_WORKFLOW', ''),
        help='Workflow name recorded in metadata')
    stamp_parser.add_argument(
        '--source-run-id', default=os.environ.get('GITHUB_RUN_ID', ''),
        help='Workflow run ID recorded in metadata')

    verify_parser = subparsers.add_parser(
        'verify', help='Verify NVD DB integrity and freshness; exits non-zero on any failure.')
    verify_parser.add_argument('--data-dir', type=Path, required=True, help='NVD cache directory')
    verify_parser.add_argument(
        '--max-age-hours', type=float, default=24.0,
        help='Maximum permitted age of the stamped NVD DB in hours (default: 24)')

    return parser


def main(argv=None):
    parser = _build_parser()
    args = parser.parse_args(argv)
    try:
        if args.command == 'stamp':
            metadata = stamp_cache(
                args.data_dir,
                source_workflow=args.source_workflow or None,
                source_run_id=args.source_run_id or None,
            )
            print(
                f'Stamped NVD cache ({metadata["db_size_bytes"]} bytes, '
                f'sha256={metadata["db_sha256"][:12]}..., updated_at={metadata["updated_at"]}).')
            return 0
        summary = verify_cache(args.data_dir, max_age_hours=args.max_age_hours)
        age_hours = summary['age_seconds'] / 3600.0
        print(
            f'Verified NVD cache: age={age_hours:.2f}h (<= {summary["max_age_hours"]}h), '
            f'size={summary["db_size_bytes"]} bytes, sha256={summary["db_sha256"][:12]}..., '
            f'updated_at={summary["updated_at"]}.')
        return 0
    except NvdCacheError as exc:
        print(f'ERROR: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
