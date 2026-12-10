#!/usr/bin/env python3
"""Deletes superseded GitHub Actions cache entries of one key prefix on one ref, after a save.

Run by the cache-prune job of .github/workflows/verify.yml and the prune job of
.github/workflows/nvd-refresh.yml after a push or refresh on main has saved SAVED_KEY:

    ci-cache-prune.py --prefix nvd-db-v1-Linux- --saved-key nvd-db-v1-Linux-123-1

Rules (plan_deletions):

- Only entries on REF (default refs/heads/main) whose key is PREFIX followed by
  ``<run id>-<run attempt>`` are candidates; every other prefix, key shape and ref is left alone.
- The just-saved entry must be listed among them; otherwise nothing is deleted (a failed or
  not yet visible save never costs the previous entry).
- The newest KEEP entries (default 2, by created_at) and the saved entry are kept, and an entry
  created after the saved one is never deleted (a concurrent run may have saved it).

Pruning is hygiene, not a gate: a failed list or delete request prints a GitHub ``::warning::``
and the script still exits 0. Only invalid arguments or a missing GITHUB_TOKEN / GITHUB_REPOSITORY
exit 2. The token is sent to GITHUB_API_URL only, never along a redirect, and never printed.
Standard library only.
"""
import argparse
import http.client
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime

DEFAULT_REF = 'refs/heads/main'
DEFAULT_KEEP = 2
PAGE_SIZE = 100
REQUEST_TIMEOUT_SECONDS = 30
RUN_SUFFIX = re.compile(r'[0-9]+-[0-9]+')
PREFIX_PATTERN = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]*-')
REPOSITORY_PATTERN = re.compile(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+')
LOOPBACK_HOSTS = ('127.0.0.1', 'localhost', '::1')


class PruneError(RuntimeError):
    """A cache listing that cannot be planned safely, or a failed GitHub API request."""


class _RefuseRedirects(urllib.request.HTTPRedirectHandler):
    """Turns every 3xx into an HTTPError: urllib's default handler would resend the Authorization
    header to the redirect target, which may be another host."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _created_at(entry):
    raw_value = entry.get('created_at')
    if not isinstance(raw_value, str):
        raise PruneError(f'cache entry {entry.get("id")!r} has no created_at timestamp')
    try:
        parsed = datetime.fromisoformat(raw_value.replace('Z', '+00:00'))
    except ValueError as exc:
        raise PruneError(f'cache entry {entry.get("id")!r} has an invalid created_at: {raw_value!r}') from exc
    if parsed.tzinfo is None:
        raise PruneError(f'cache entry {entry.get("id")!r} has a created_at without a timezone')
    return parsed


def _cache_id(entry):
    cache_id = entry.get('id')
    if isinstance(cache_id, bool) or not isinstance(cache_id, int) or cache_id <= 0:
        raise PruneError(f'cache entry has an invalid id: {cache_id!r}')
    return cache_id


def plan_deletions(caches, prefix, ref, saved_key, keep):
    """Returns the entries of ``caches`` (the API's actions_caches) to delete, oldest first."""
    candidates = []
    for entry in caches:
        key = entry.get('key')
        if (entry.get('ref') == ref and isinstance(key, str) and key.startswith(prefix)
                and RUN_SUFFIX.fullmatch(key[len(prefix):])):
            candidates.append((_created_at(entry), _cache_id(entry), entry))
    saved = [created for created, _, entry in candidates if entry['key'] == saved_key]
    if not saved:
        raise PruneError(f'the just-saved entry {saved_key} is not listed on {ref}; nothing pruned')
    saved_created = min(saved)
    candidates.sort(key=lambda item: (item[0], item[1]), reverse=True)
    deletions = [entry for position, (created, _, entry) in enumerate(candidates)
                 if position >= keep and entry['key'] != saved_key and created < saved_created]
    return list(reversed(deletions))


class GitHubCacheApi:
    """The two REST calls of https://docs.github.com/en/rest/actions/cache this script makes."""

    def __init__(self, api_url, repository, token):
        self._base = f'{api_url.rstrip("/")}/repos/{repository}/actions/caches'
        self._token = token
        self._opener = urllib.request.build_opener(_RefuseRedirects)

    def _request(self, method, url):
        request = urllib.request.Request(url, method=method, headers={
            'Accept': 'application/vnd.github+json',
            'Authorization': f'Bearer {self._token}',
            'X-GitHub-Api-Version': '2022-11-28',
        })
        try:
            with self._opener.open(request, timeout=REQUEST_TIMEOUT_SECONDS) as response:
                return response.read()
        except urllib.error.HTTPError as exc:
            exc.close()
            raise PruneError(f'{method} {url} answered HTTP {exc.code}') from exc
        except (urllib.error.URLError, http.client.HTTPException, OSError) as exc:
            # HTTPException covers a truncated body (IncompleteRead) and a malformed status line.
            raise PruneError(f'{method} {url} failed: {type(exc).__name__}: {exc}') from exc

    def list_caches(self, prefix, ref):
        """Returns (entries, total_count): the newest PAGE_SIZE entries of the prefix on ref."""
        query = urllib.parse.urlencode({'key': prefix, 'ref': ref, 'sort': 'created_at',
                                        'direction': 'desc', 'per_page': PAGE_SIZE})
        body = self._request('GET', f'{self._base}?{query}')
        try:
            listing = json.loads(body)
        except ValueError as exc:
            raise PruneError('the cache listing is not JSON') from exc
        entries = listing.get('actions_caches') if isinstance(listing, dict) else None
        if not isinstance(entries, list) or not all(isinstance(entry, dict) for entry in entries):
            raise PruneError('the cache listing has no actions_caches array')
        total = listing.get('total_count')
        return entries, total if isinstance(total, int) else len(entries)

    def delete_cache(self, cache_id):
        self._request('DELETE', f'{self._base}/{cache_id}')


def _warn(message):
    print(f'::warning::cache prune: {message}')


def prune(api, prefix, ref, saved_key, keep):
    """Deletes the planned entries; returns how many were deleted. Never raises PruneError."""
    try:
        entries, total = api.list_caches(prefix, ref)
        if total > len(entries):
            _warn(f'{total} entries match {prefix} on {ref}; only the newest {len(entries)} were considered')
        deletions = plan_deletions(entries, prefix, ref, saved_key, keep)
    except PruneError as exc:
        _warn(str(exc))
        return 0
    deleted = 0
    for entry in deletions:
        try:
            api.delete_cache(entry['id'])
        except PruneError as exc:
            _warn(f'could not delete {entry["key"]} (id {entry["id"]}): {exc}')
            continue
        deleted += 1
        print(f'Deleted superseded cache {entry["key"]} (id {entry["id"]}, ref {ref}).')
    print(f'Kept the newest {keep} {prefix} entries on {ref}, {saved_key} included; deleted {deleted}.')
    return deleted


def _api_url(raw_value):
    parsed = urllib.parse.urlsplit(raw_value)
    if parsed.scheme == 'https' or (parsed.scheme == 'http' and parsed.hostname in LOOPBACK_HOSTS):
        return raw_value
    raise ValueError('GITHUB_API_URL must be an https URL')


def _build_parser():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--prefix', required=True, help='cache key prefix, ending in "-"')
    parser.add_argument('--saved-key', required=True, help='the key this run has just saved')
    parser.add_argument('--ref', default=DEFAULT_REF, help=f'cache ref (default {DEFAULT_REF})')
    parser.add_argument('--keep', type=int, default=DEFAULT_KEEP,
                        help=f'entries to keep, the saved one included (default {DEFAULT_KEEP})')
    return parser


def main(argv=None, environ=None):
    environ = os.environ if environ is None else environ
    parser = _build_parser()
    args = parser.parse_args(argv)
    if not PREFIX_PATTERN.fullmatch(args.prefix):
        parser.error('--prefix must be a cache key prefix ending in "-"')
    if not (args.saved_key.startswith(args.prefix) and RUN_SUFFIX.fullmatch(args.saved_key[len(args.prefix):])):
        parser.error('--saved-key must be --prefix followed by <run id>-<run attempt>')
    if not args.ref.startswith('refs/'):
        parser.error('--ref must be a full Git reference such as refs/heads/main')
    if args.keep < 1:
        parser.error('--keep must be at least 1')
    token = environ.get('GITHUB_TOKEN', '')
    repository = environ.get('GITHUB_REPOSITORY', '')
    if not token:
        parser.error('GITHUB_TOKEN is required')
    if not REPOSITORY_PATTERN.fullmatch(repository):
        parser.error('GITHUB_REPOSITORY must be OWNER/REPO')
    try:
        api_url = _api_url(environ.get('GITHUB_API_URL') or 'https://api.github.com')
    except ValueError as exc:
        parser.error(str(exc))
    prune(GitHubCacheApi(api_url, repository, token), args.prefix, args.ref, args.saved_key, args.keep)
    return 0


if __name__ == '__main__':
    sys.exit(main())
