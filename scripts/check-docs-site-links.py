#!/usr/bin/env python3
"""Fail when a page of the built documentation site links to a route, file or fragment that does not exist.

Step DD.1 of docs/DEVELOPER_DOCS_PLAN.md (Section 6.6). Reads every HTML file under the build
directory (default docs-site/dist) and checks each href and src that points into the site: a path
(/quickstart/, /_astro/x.css), a relative path, a #fragment on the same page, or an absolute URL on
the site's own origin (the origin of the page's canonical link). A page's canonical link must name
the page itself, or, for a page of an archived copy of an earlier release under /vX.Y/ (step DD.4),
the same path of the latest documentation without the prefix. A path must resolve to a built
file (a directory route to its index.html), and a fragment to an element id of the target page.
External links (another origin, mailto:) are not fetched here: the allowlist check limits their hosts
and the nightly external link check of Section 6.6 requests them. Output: one line per broken link;
exit status 1 when any is found. Standard library only (Python 3.11+).
"""
import argparse
import re
import sys
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote, urljoin, urlsplit

DEFAULT_DIST = Path(__file__).resolve().parent.parent / 'docs-site' / 'dist'
LINK_ATTRIBUTES = {'a': 'href', 'link': 'href', 'script': 'src', 'img': 'src', 'source': 'src'}


class PageParser(HTMLParser):
    """Collects the links, the element ids and the canonical URL of one page."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.links = []
        self.ids = set()
        self.canonical = None

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if attributes.get('id'):
            self.ids.add(attributes['id'])
        if tag == 'link' and attributes.get('rel') == 'canonical':
            self.canonical = attributes.get('href')
            # The canonical link names the page itself; it is checked separately (an error page's
            # canonical URL, /404/, is Starlight's and is never a built route).
            return
        name = LINK_ATTRIBUTES.get(tag)
        if name and attributes.get(name):
            self.links.append(attributes[name])


def page_path(dist, html_file):
    """The URL path of a built page: index.html -> /, a/index.html -> /a/, 404.html -> /404.html."""
    relative = html_file.relative_to(dist).as_posix()
    if relative == 'index.html':
        return '/'
    return '/' + (relative[:-len('index.html')] if relative.endswith('/index.html') else relative)


ARCHIVE_PREFIX = re.compile(r'^/v\d+\.\d+(?=/)')


def archived_canonical(page, canonical):
    """Whether a page of an archived copy (under /vX.Y/, step DD.4) names the same page of the latest documentation."""
    prefix = ARCHIVE_PREFIX.match(page)
    return prefix is not None and page[prefix.end():] == canonical


def resolve(dist, path):
    """The built file a URL path names, or None."""
    target = dist / unquote(path).lstrip('/')
    if path.endswith('/') or target.is_dir():
        target = target / 'index.html'
    return target if target.is_file() else None


def check(dist):
    dist = Path(dist)
    pages = {}
    for html_file in sorted(dist.rglob('*.html')):
        parser = PageParser()
        parser.feed(html_file.read_text(encoding='utf-8'))
        pages[html_file] = parser
    problems = []
    for html_file, parser in pages.items():
        base = page_path(dist, html_file)
        site = urlsplit(parser.canonical) if parser.canonical else None
        if site and html_file.name == 'index.html' and site.path != base and not archived_canonical(base, site.path):
            problems.append(f'{html_file.relative_to(dist).as_posix()}: canonical link {parser.canonical} does not name the page {base}')
        for link in parser.links:
            parts = urlsplit(link)
            if parts.scheme or parts.netloc:
                if not site or (parts.scheme, parts.netloc) != (site.scheme, site.netloc):
                    continue
                path = parts.path or '/'
            else:
                path = urlsplit(urljoin(base, link)).path
            target = resolve(dist, path)
            label = f'{html_file.relative_to(dist).as_posix()}: {link}'
            if target is None:
                problems.append(f'{label}: no built file for {path}')
                continue
            if parts.fragment and target.suffix == '.html':
                ids = pages[target].ids if target in pages else set()
                if unquote(parts.fragment) not in ids and parts.fragment != '_top':
                    problems.append(f'{label}: {target.relative_to(dist).as_posix()} has no element with id "{parts.fragment}"')
    return problems, len(pages)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--dist', type=Path, default=DEFAULT_DIST, help='the built site (default: docs-site/dist)')
    args = parser.parse_args(argv)
    if not args.dist.is_dir():
        print(f'FAIL {args.dist} does not exist; build the site first')
        return 1
    problems, count = check(args.dist)
    for problem in problems:
        print(f'FAIL {problem}')
    print(f'{"FAIL" if problems else "OK"}: {len(problems)} broken internal links in {count} pages', file=sys.stderr)
    return 1 if problems else 0


if __name__ == '__main__':
    sys.exit(main())
