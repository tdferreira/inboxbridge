"""Resolve a published stable InboxBridge release and freeze its image pair."""
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
from urllib.request import Request, urlopen

REPO = 'tdferreira/inboxbridge'
ROOT = Path(__file__).resolve().parents[2]


def stable(tag):
    if not isinstance(tag, str) or len(tag) > 128 or not re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+', tag):
        raise ValueError('Expected a stable vX.Y.Z release')
    return tag


def select(release):
    tag = stable(release['tag_name'])
    assets = {asset['name'] for asset in release['assets'] if asset['state'] == 'uploaded'}
    if release['draft'] or release['prerelease'] or f'inboxbridge-{tag}.zip' not in assets:
        raise ValueError('Expected a published stable release with a complete bundle')
    return tag


def manifest(name, ref, token):
    request = Request(f'https://ghcr.io/v2/{name}/manifests/{ref}', headers={
        'Authorization': 'Bearer ' + token,
        'Accept': 'application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json'
    })
    with urlopen(request, timeout=30) as response:
        raw = response.read()
        digest = 'sha256:' + hashlib.sha256(raw).hexdigest()
        if response.headers['Docker-Content-Digest'] != digest:
            raise ValueError('Registry digest mismatch')
    platforms = {item['platform']['architecture'] for item in json.loads(raw)['manifests']
                 if item.get('platform', {}).get('os') == 'linux'}
    if not {'arm64', 'amd64'} <= platforms:
        raise ValueError('Both supported Linux architectures are required')
    return digest


def image_digest(component, tag, revision):
    name = f'{REPO}-{component}'
    # Use anonymous pulls, just like a new user. The release workflow publishes
    # both tags in one build. Reject an image from a different source tree.
    with urlopen(f'https://ghcr.io/token?service=ghcr.io&scope=repository:{name}:pull', timeout=30) as response:
        token = json.load(response)['token']
    digest = manifest(name, tag, token)
    if digest != manifest(name, 'sha-' + revision, token):
        raise ValueError(f'{component} release and commit tags disagree')
    return digest


def render(tag, revision, html, compose):
    stable(tag)
    if not re.fullmatch('[a-f0-9]{40}', revision):
        raise ValueError('Expected the checked-out release commit')
    for component in ('frontend', 'backend'):
        image = f'ghcr.io/{REPO}-{component}:vX.Y.Z'
        if html.count(image) != 1 or compose.count(image) != 1:
            raise ValueError(f'Expected the {component} image in both installation paths')
        compose = compose.replace(image, image + '@' + image_digest(component, tag, revision))
    return html.replace('vX.Y.Z', tag), compose.replace('vX.Y.Z', tag)


if __name__ == '__main__':
    if sys.argv[1:] == ['--select']:
        print(select(json.load(sys.stdin)))
    else:
        tag = stable(sys.argv[1])
        revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT / 'quickstart-release', text=True).strip()
        html, compose = render(tag, revision, (ROOT / 'site/index.html').read_text(),
                               (ROOT / 'scripts/quick-start/compose.local.yaml').read_text())
        # Only write generated files in the temporary packaging directory.
        Path('index.html').write_text(html)
        Path('compose.local.yaml').write_text(compose)
