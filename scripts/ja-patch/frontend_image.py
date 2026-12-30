#!/usr/bin/env python3
"""Prepare a locale-tagged frontend and select its exact upstream backend."""
import argparse
import json
from pathlib import Path
import re
import shutil

from ja_catalog import LOCALES, ROOT

UPSTREAM = 'ghcr.io/tdferreira/inboxbridge-backend'
NUMBER = r'(?:0|[1-9][0-9]*)'
TAG = re.compile(rf'([a-z]{{2}})-v({NUMBER}\.{NUMBER}\.{NUMBER})-r([1-9][0-9]*)')


def metadata(repository, tag, version, revision):
    match = TAG.fullmatch(tag)
    if not match or len(tag) > 128 or match[1] not in LOCALES:
        raise ValueError('Expected a supported locale and a tag such as ja-v1.2.3-r1')
    if match[2] != version:
        raise ValueError('Patch tag does not match admin-ui/package.json')
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*', repository):
        raise ValueError('Expected an owner/repository suitable for GHCR')
    if not re.fullmatch(r'[0-9a-f]{40}', revision):
        raise ValueError('Expected the checked-out commit SHA')
    image = f'ghcr.io/{repository.lower()}-frontend-{match[1]}'
    return {
        'revision': revision,        'backend': f'{UPSTREAM}:v{version}',
        'frontend': f'{image}:{tag}',
        'versioned': f'{image}:v{version}-{match[1]}.{match[3]}',
        'by_commit': f'{image}:sha-{revision}',
    }


def prepare(destination, root=ROOT):
    destination = Path(destination)
    ui = root / 'admin-ui'
    dist = ui / 'dist'
    files = {
        'LICENSE': root / 'LICENSE',
        'nginx.conf': ui / 'nginx.conf',
        'nginx-main.conf': ui / 'nginx-main.conf',
        'ingress/default.conf.template': root / 'docker/release/ingress/default.conf.template',
        'ingress/entrypoint.sh': root / 'docker/release/ingress/entrypoint.sh',
    }
    if destination.exists() or destination.resolve().is_relative_to(dist.resolve()):
        raise ValueError('Use a new context directory outside dist')
    if not (dist / 'index.html').is_file():
        raise ValueError('Build admin-ui before packaging')
    for source in [dist, *dist.rglob('*'), *files.values()]:
        if source.is_symlink() or source.name.startswith('.env'):
            raise ValueError(f'Unexpected frontend input: {source.name}')
    destination.mkdir(parents=True)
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
    commands.add_parser('prepare').add_argument('destination', type=Path)
    args = parser.parse_args()
    if args.command == 'prepare':
        prepare(args.destination)
    else:
        version = json.loads((ROOT / 'admin-ui/package.json').read_text(encoding='utf-8'))['version']
        for key, value in metadata(args.repository, args.tag, version, args.revision).items():
            print(f'{key}={value}')
