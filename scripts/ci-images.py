#!/usr/bin/env python3
"""Hand the images of the Verify workflow's images job to the jobs that test and scan them.

  python3 scripts/ci-images.py save --dir DIR --output "$GITHUB_OUTPUT" IMAGE...
  python3 scripts/ci-images.py load --dir DIR --expect "$IMAGE_IDS" --count N --image IMAGE...

save: records the local image ID of every IMAGE (it must be sha256:<64 hex>), writes each image with
  `docker save IMAGE | gzip -1` to its own archive in DIR, all of them at the same time, refuses an
  archive that holds no data, and writes DIR/images.json (image -> archive and ID). With --output it
  appends one line image_ids=<image>=<id> <image>=<id> ... (the job output that the other jobs check
  against). Any failure of any image, a crashed worker included, fails the command and writes
  neither the manifest nor the output.
load: fails unless --expect names exactly N images and exactly the images of DIR/images.json, each
  with the archive name, the ID the manifest records and a readable archive that holds data, and
  every --image (the images this job needs, at least one) is one of them. It then loads the
  archives of those images only, with `gunzip -c ARCHIVE | docker load`, all of them at the same time,
  and fails unless every one of them has its recorded ID afterwards. So a job runs and scans
  exactly the images the images job built.

Image IDs are not secret; nothing else is printed. Standard library only. Exit status 0 when every
check passes, 1 on a failed check or command, 2 on a usage error.
"""
import argparse
import gzip
import json
import re
import subprocess
import sys
import threading
import zlib
from pathlib import Path

MANIFEST = 'images.json'
IMAGE_ID = re.compile(r'^sha256:[0-9a-f]{64}$')
IMAGE_REFERENCE = re.compile(r'^[a-z0-9][a-z0-9._/-]*:[A-Za-z0-9._-]+$')


class ImageError(Exception):
    """A check or a command failed."""


def archive_name(image):
    """The archive file name of a local image reference, for example hookrelay-review_local.tar.gz."""
    return re.sub(r'[^A-Za-z0-9._-]', '_', image) + '.tar.gz'


def image_id(image):
    """The local ID of `image`, which must be a sha256 digest."""
    result = subprocess.run(['docker', 'image', 'inspect', '--format', '{{.Id}}', image], text=True,
                            capture_output=True, check=False)
    found = result.stdout.strip()
    if result.returncode != 0 or not IMAGE_ID.fullmatch(found):
        raise ImageError(f'{image}: no sha256 image ID (docker image inspect exited {result.returncode})')
    return found


def require_data(image, archive):
    """Refuses an archive that is missing, empty or decompresses to nothing (reads one byte only)."""
    try:
        with gzip.open(archive, 'rb') as handle:
            empty = not handle.read(1)
    except (OSError, EOFError, zlib.error) as error:
        raise ImageError(f'{image}: {archive.name} is not a readable gzip archive ({error})') from error
    if empty:
        raise ImageError(f'{image}: {archive.name} holds no image data')


def pipeline(first, second, stdin=None, stdout=None):
    """Runs `first | second` and returns (first's exit status, second's exit status, second's stdout)."""
    consumer_text = {'text': True, 'encoding': 'utf-8', 'errors': 'replace'} if stdout is None else {}
    with subprocess.Popen(first, stdin=stdin, stdout=subprocess.PIPE) as producer:
        with subprocess.Popen(second, stdin=producer.stdout, stdout=stdout or subprocess.PIPE,
                              **consumer_text) as consumer:
            producer.stdout.close()
            output = consumer.stdout.read() if stdout is None else ''
            consumer.wait()
        producer.wait()
    return producer.returncode, consumer.returncode, output


def run_concurrently(tasks):
    """Runs every callable of `tasks` ({label: callable}) in a thread of its own. Returns ({label:
    result}, [failure messages]): a task that raised, or that left no result at all (a thread that
    ended without returning), is a failure, so no task counts as done unless it returned."""
    results, errors = {}, {}

    def call(label, task):
        try:
            results[label] = task()
        except ImageError as error:
            errors[label] = str(error)
        except Exception as error:  # noqa: BLE001 - a worker's crash must fail the command, never vanish
            errors[label] = f'{label}: {type(error).__name__}: {error}'

    threads = [threading.Thread(target=call, args=item) for item in tasks.items()]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    failures = [errors[label] if label in errors else f'{label}: the worker ended without a result'
                for label in tasks if label not in results]
    return results, sorted(failures)


def parse_expected(text):
    """{image: id} of a job output image_ids=<image>=<id> ...; malformed pairs raise ImageError."""
    expected = {}
    for pair in text.split():
        image, separator, found = pair.partition('=')
        if not separator or not IMAGE_REFERENCE.fullmatch(image) or not IMAGE_ID.fullmatch(found):
            raise ImageError(f'malformed image ID pair "{pair}" in the expected IDs')
        if image in expected:
            raise ImageError(f'{image} appears twice in the expected IDs')
        expected[image] = found
    return expected


def save(directory, images, output=None):
    """Saves `images` into `directory` and returns {image: id}."""
    if len(set(images)) != len(images):
        raise ImageError('an image is named twice')
    directory.mkdir(parents=True, exist_ok=True)
    ids = {image: image_id(image) for image in images}

    def save_one(image):
        archive = directory / archive_name(image)
        with open(archive, 'wb') as handle:
            saved, zipped, _ = pipeline(['docker', 'save', image], ['gzip', '-1'], stdout=handle)
        if saved or zipped:
            raise ImageError(f'{image}: docker save exited {saved}, gzip exited {zipped}')
        require_data(image, archive)
        return archive

    _, failures = run_concurrently({image: (lambda i=image: save_one(i)) for image in images})
    if failures:
        raise ImageError('; '.join(failures))
    manifest = {image: {'archive': archive_name(image), 'id': ids[image]} for image in images}
    (directory / MANIFEST).write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n', encoding='utf-8')
    for image in images:
        print(f'{image} {ids[image]} -> {archive_name(image)}', flush=True)
    if output is not None:
        with open(output, 'a', encoding='utf-8') as handle:
            handle.write('image_ids=' + ' '.join(f'{image}={ids[image]}' for image in images) + '\n')
    return ids


def load(directory, expected_text, count, required):
    """Checks the artifact in `directory` against the expected IDs, loads the `required` images and
    checks their IDs; returns {image: id} of the loaded images."""
    expected = parse_expected(expected_text)
    if len(expected) != count:
        raise ImageError(f'the images job recorded {len(expected)} image IDs, expected {count}')
    if not required:
        raise ImageError('no image to load (name each image the job needs with --image)')
    if len(set(required)) != len(required):
        raise ImageError('an image is named twice in --image')
    unknown = sorted(set(required) - set(expected))
    if unknown:
        raise ImageError(f'--image names {unknown}, which the images job did not record')
    try:
        manifest = json.loads((directory / MANIFEST).read_text(encoding='utf-8'))
    except (OSError, ValueError) as error:
        raise ImageError(f'{directory / MANIFEST}: unreadable ({error})') from error
    if not isinstance(manifest, dict) or sorted(manifest) != sorted(expected):
        raise ImageError(f'the artifact holds {sorted(manifest) if isinstance(manifest, dict) else "no images"}, '
                         f'the images job recorded {sorted(expected)}')
    for image, entry in sorted(manifest.items()):
        if not isinstance(entry, dict) or entry.get('id') != expected[image]:
            raise ImageError(f'{image}: the artifact manifest does not match the recorded ID')
        if entry.get('archive') != archive_name(image):
            raise ImageError(f'{image}: the artifact manifest names archive {entry.get("archive")!r}, '
                             f'expected {archive_name(image)!r}')
    for image in sorted(expected):
        require_data(image, directory / archive_name(image))

    def load_one(image):
        archive = directory / archive_name(image)
        with open(archive, 'rb') as handle:
            unzipped, loaded, output = pipeline(['gunzip', '-c'], ['docker', 'load'], stdin=handle)
        if unzipped or loaded:
            raise ImageError(f'{image}: gunzip exited {unzipped}, docker load exited {loaded}')
        return output.strip()

    results, failures = run_concurrently({image: (lambda i=image: load_one(i)) for image in sorted(required)})
    if failures:
        raise ImageError('; '.join(failures))
    for image in sorted(required):
        print(results[image], flush=True)
    loaded = {}
    for image in sorted(required):
        found = image_id(image)
        if found != expected[image]:
            raise ImageError(f'{image} is {found}, but the images job built {expected[image]}')
        print(f'{image} {found}', flush=True)
        loaded[image] = found
    return loaded


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest='command', required=True)
    save_parser = commands.add_parser('save', help='save images into a directory and record their IDs')
    save_parser.add_argument('--dir', required=True, type=Path)
    save_parser.add_argument('--output', help='file to append the image_ids=... line to ($GITHUB_OUTPUT)')
    save_parser.add_argument('images', nargs='+')
    load_parser = commands.add_parser('load', help='load the saved images this job needs and check their IDs')
    load_parser.add_argument('--dir', required=True, type=Path)
    load_parser.add_argument('--expect', required=True, help='the images job output image_ids')
    load_parser.add_argument('--count', required=True, type=int, help='the number of images the images job recorded')
    load_parser.add_argument('--image', dest='images', action='append', required=True,
                             help='an image this job needs; repeat it for each')
    args = parser.parse_args(argv)
    try:
        if args.command == 'save':
            save(args.dir, args.images, args.output)
        else:
            load(args.dir, args.expect, args.count, args.images)
    except ImageError as error:
        print(f'::error::{error}', flush=True)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
