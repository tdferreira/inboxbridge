#!/usr/bin/env python3
"""Prepare a locale-tagged frontend and select its exact upstream backend."""
import argparse
import json
import re
import shutil

from ja_catalog import LOCALES, ROOT

UPSTREAM = 'ghcr.io/tdferreira/inboxbridge-backend'
NUMBER = r'(?:0|[1-9][0-9]*)'
TAG = re.compile(rf'([a-z]{{2}})-v({NUMBER}\.{NUMBER}\.{NUMBER})-r([1-9][0-9]*)')


def metadata(repository, tag, version, revision):
    match = TAG.fullmatch(tag) if len(tag) <= 128 else None
    if not match or match[1] not in LOCALES:
        raise ValueError('Expected a supported locale and a tag such as ja-v1.2.3-r1')
    if match[2] != version:
        raise ValueError('Patch tag does not match admin-ui/package.json')
    owner, _, name = repository.partition('/')
    # Empty components reject missing names and leading, trailing or repeated separators.
    if (not repository.isascii()
            or not all(part.isalnum() for part in owner.split('-'))
            or not all(part.isalnum() for part in re.split(r'[._-]', name))):
        raise ValueError('Expected an owner/repository suitable for GHCR')
    if not re.fullmatch(r'[0-9a-f]{40}', revision):
        raise ValueError('Expected the checked-out commit SHA')
    image = f'ghcr.io/{repository.lower()}-frontend-{match[1]}'
    return {
        'revision': revision,
        'backend': f'{UPSTREAM}:v{version}',
        'frontend': f'{image}:{tag}',
        'versioned': f'{image}:v{version}-{match[1]}.{match[3]}',
        'by_commit': f'{image}:sha-{revision}',
    }


def prepare():
    destination = ROOT / '.locale-frontend-context'
    ui = ROOT / 'admin-ui'
    dist = ui / 'dist'
    files = {
        'LICENSE': ROOT / 'LICENSE',
        'nginx.conf': ui / 'nginx.conf',
        'nginx-main.conf': ui / 'nginx-main.conf',
        'ingress/default.conf.template': ROOT / 'docker/release/ingress/default.conf.template',
        'ingress/entrypoint.sh': ROOT / 'docker/release/ingress/entrypoint.sh',
    }
    if not (dist / 'index.html').is_file():
        raise ValueError('Build admin-ui before packaging')
    for source in [dist, *dist.rglob('*'), *files.values()]:
        if source.is_symlink() or source.name.startswith('.env'):
            raise ValueError(f'Unexpected frontend input: {source.name}')
    # Create one direct child exclusively, refusing even dangling symlinks.
    try:
        destination.mkdir(mode=0o700)
    except FileExistsError as error:
        raise ValueError(f'Context already exists: {destination.name}') from error
    shutil.copytree(dist, destination / 'frontend')
    for name, source in files.items():
        target = destination / name
        target.parent.mkdir(exist_ok=True)
        shutil.copyfile(source, target)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    meta = commands.add_parser('metadata')
    meta.add_argument('--repository', required=True)
    meta.add_argument('--tag', required=True)
    meta.add_argument('--revision', required=True)
    commands.add_parser('prepare')
    args = parser.parse_args()
    if args.command == 'prepare':
        prepare()
    else:
        version = json.loads((ROOT / 'admin-ui/package.json').read_text(encoding='utf-8'))['version']
        for key, value in metadata(args.repository, args.tag, version, args.revision).items():
            print(f'{key}={value}')
