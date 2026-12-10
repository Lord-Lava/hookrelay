#!/usr/bin/env python3
"""Hand the images of the Verify workflow's images job to the jobs that test and scan them.

  python3 scripts/ci-images.py save --dir DIR --output "$GITHUB_OUTPUT" IMAGE...
  python3 scripts/ci-images.py load --dir DIR --expect "$IMAGE_IDS" --count N

save: records the local image ID of every IMAGE (it must be sha256:<64 hex>), writes each image with
  `docker save IMAGE | gzip -1` to its own archive in DIR, all of them at the same time, and writes
  DIR/images.json (image -> archive and ID). With --output it appends one line
  image_ids=<image>=<id> <image>=<id> ... (the job output that the other jobs check against).
load: loads every archive of DIR/images.json with `gunzip -c ARCHIVE | docker load`, all of them at
  the same time, and fails unless --expect names exactly N images, exactly the images of
  DIR/images.json, each with the ID the manifest records, and every loaded image has that ID. So a
  job that loads the artifact runs and scans exactly the images the images job built.

Image IDs are not secret; nothing else is printed. Standard library only. Exit status 0 when every
check passes, 1 on a failed check or command, 2 on a usage error.
"""
import argparse
import json
import re
import subprocess
import sys
import threading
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


def pipeline(first, second, stdin=None, stdout=None):
    """Runs `first | second` and returns (first's exit status, second's exit status, second's stdout)."""
    with subprocess.Popen(first, stdin=stdin, stdout=subprocess.PIPE) as producer:
        with subprocess.Popen(second, stdin=producer.stdout, stdout=stdout or subprocess.PIPE,
                              text=stdout is None) as consumer:
            producer.stdout.close()
            output = consumer.stdout.read() if stdout is None else ''
            consumer.wait()
        producer.wait()
    return producer.returncode, consumer.returncode, output


def run_concurrently(tasks):
    """Runs every callable of `tasks` ({label: callable}) in a thread of its own; returns {label: result
    or the exception it raised}."""
    results = {}

    def call(label, task):
        try:
            results[label] = task()
        except (ImageError, OSError, subprocess.SubprocessError) as error:
            results[label] = error

    threads = [threading.Thread(target=call, args=item) for item in tasks.items()]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    return results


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
        with open(directory / archive_name(image), 'wb') as archive:
            saved, zipped, _ = pipeline(['docker', 'save', image], ['gzip', '-1'], stdout=archive)
        if saved or zipped:
            raise ImageError(f'{image}: docker save exited {saved}, gzip exited {zipped}')

    failures = [f'{label}: {error}' if not isinstance(error, ImageError) else str(error)
                for label, error in run_concurrently({image: (lambda i=image: save_one(i)) for image in images}).items()
                if error is not None]
    if failures:
        raise ImageError('; '.join(sorted(failures)))
    manifest = {image: {'archive': archive_name(image), 'id': ids[image]} for image in images}
    (directory / MANIFEST).write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n', encoding='utf-8')
    for image in images:
        print(f'{image} {ids[image]} -> {archive_name(image)}', flush=True)
    if output is not None:
        with open(output, 'a', encoding='utf-8') as handle:
            handle.write('image_ids=' + ' '.join(f'{image}={ids[image]}' for image in images) + '\n')
    return ids


def load(directory, expected_text, count):
    """Loads the archives of `directory` and checks them against the expected IDs; returns {image: id}."""
    expected = parse_expected(expected_text)
    if len(expected) != count:
        raise ImageError(f'the images job recorded {len(expected)} image IDs, expected {count}')
    try:
        manifest = json.loads((directory / MANIFEST).read_text(encoding='utf-8'))
    except (OSError, ValueError) as error:
        raise ImageError(f'{directory / MANIFEST}: unreadable ({error})') from error
    if not isinstance(manifest, dict) or sorted(manifest) != sorted(expected):
        raise ImageError(f'the artifact holds {sorted(manifest) if isinstance(manifest, dict) else "no images"}, '
                         f'the images job recorded {sorted(expected)}')
    for image, entry in sorted(manifest.items()):
        if not isinstance(entry, dict) or entry.get('id') != expected[image] or entry.get('archive') != archive_name(image):
            raise ImageError(f'{image}: the artifact manifest does not match the recorded ID')

    def load_one(image):
        with open(directory / archive_name(image), 'rb') as archive:
            unzipped, loaded, output = pipeline(['gunzip', '-c'], ['docker', 'load'], stdin=archive)
        if unzipped or loaded:
            raise ImageError(f'{image}: gunzip exited {unzipped}, docker load exited {loaded}')
        return output.strip()

    results = run_concurrently({image: (lambda i=image: load_one(i)) for image in sorted(expected)})
    failures = [str(result) for result in results.values() if isinstance(result, Exception)]
    if failures:
        raise ImageError('; '.join(sorted(failures)))
    for image in sorted(expected):
        print(results[image], flush=True)
    for image, wanted in sorted(expected.items()):
        found = image_id(image)
        if found != wanted:
            raise ImageError(f'{image} is {found}, but the images job built {wanted}')
        print(f'{image} {found}', flush=True)
    return expected


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest='command', required=True)
    save_parser = commands.add_parser('save', help='save images into a directory and record their IDs')
    save_parser.add_argument('--dir', required=True, type=Path)
    save_parser.add_argument('--output', help='file to append the image_ids=... line to ($GITHUB_OUTPUT)')
    save_parser.add_argument('images', nargs='+')
    load_parser = commands.add_parser('load', help='load the saved images and check their IDs')
    load_parser.add_argument('--dir', required=True, type=Path)
    load_parser.add_argument('--expect', required=True, help='the images job output image_ids')
    load_parser.add_argument('--count', required=True, type=int, help='the number of images expected')
    args = parser.parse_args(argv)
    try:
        if args.command == 'save':
            save(args.dir, args.images, args.output)
        else:
            load(args.dir, args.expect, args.count)
    except ImageError as error:
        print(f'::error::{error}', flush=True)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
