"""Offline checks for the GitHub Pages packaging contract."""
import hashlib
from io import BytesIO
import json
import unittest
from unittest.mock import patch

import release


def published(tag):
    return {'tag_name': tag, 'draft': False, 'prerelease': False,
            'assets': [{'name': f'inboxbridge-{tag}.zip', 'state': 'uploaded'}]}


class QuickStartReleaseTests(unittest.TestCase):
    def test_only_stable_versions_with_matching_bundle(self):
        item = published('v12.34.56')
        self.assertEqual(release.select(item), 'v12.34.56')
        for override in [{'draft': True}, {'prerelease': True}, {'assets': []},
                         {'tag_name': 'v12.34.57'}, {'assets': [{'name': 'inboxbridge-v12.34.56.zip',
                                                               'state': 'starter'}]}]:
            with self.assertRaises(ValueError):
                release.select({**item, **override})
        for tag in ['latest', 'v1.2.3-beta', 'v1.2.3\nKEY=bad', '../v1.2.3', 'v1.2.3;exit', 'ja-v1.2.3-r1']:
            with self.assertRaises(ValueError):
                release.select(published(tag))

    def test_new_release_replaces_all_version_references(self):
        html = (release.ROOT / 'site/index.html').read_text()
        compose = (release.ROOT / 'scripts/quick-start/compose.local.yaml').read_text()
        for tag in ['v1.2.3', 'v4.5.6']:
            with patch.object(release, 'image_digest', side_effect=['sha256:' + c * 64 for c in 'ab']):
                page, override = release.render(tag, '0' * 40, html, compose)
            self.assertNotIn('vX.Y.Z', page + override)
            self.assertIn(f'/releases/download/{tag}/inboxbridge-{tag}.zip', page)
            self.assertIn(f'/blob/{tag}/docs/CONTAINERS.md', page)
            self.assertIn(f'{tag} · Linux', page)
            for service, c in [('frontend', 'a'), ('backend', 'b')]:
                ref = f'ghcr.io/tdferreira/inboxbridge-{service}:{tag}'
                self.assertIn(ref, page)
                self.assertIn(f'{ref}@sha256:' + c * 64, override)

    def test_reject_incomplete_or_corrupt_image_indexes(self):
        for platforms, valid in [(['amd64'], True), (['amd64', 'arm64'], False)]:
            data = json.dumps({'manifests': [{'platform': {'os': 'linux', 'architecture': arch}}
                                             for arch in platforms]}).encode()
            response = BytesIO(data)
            response.headers = {'Docker-Content-Digest': 'sha256:' + hashlib.sha256(data).hexdigest() if valid else 'bad'}
            with patch.object(release, 'urlopen', return_value=response), self.assertRaises(ValueError):
                release.manifest('example/image', 'v1.2.3', 'fixture')

    def test_reject_mismatched_release_and_commit_tags(self):
        with patch.object(release, 'urlopen', return_value=BytesIO(b'{"token":"fixture"}')), \
             patch.object(release, 'manifest', side_effect=['first', 'second']) as manifest, \
             self.assertRaises(ValueError):
            release.image_digest('frontend', 'v1.2.3', '0' * 40)
        self.assertEqual([call.args[1] for call in manifest.call_args_list], ['v1.2.3', 'sha-' + '0' * 40])

    def test_pages_deploys_only_the_tested_artifact(self):
        workflows = release.ROOT / '.github/workflows'
        pages = (workflows / 'pages.yml').read_text()
        self.assertIn('workflows: [Release]', pages)
        self.assertIn("github.event.workflow_run.conclusion == 'success'", pages)
        self.assertIn('needs: build', pages)
        self.assertLess(pages.index('bash scripts/quick-start/test.sh'), pages.index('actions/upload-pages-artifact'))
        for filename in ['pages.yml', 'build.yml']:
            workflow = (workflows / filename).read_text()
            self.assertIn('repos/tdferreira/inboxbridge/releases/latest', workflow)
            self.assertIn('ref: refs/tags/${{ env.QUICKSTART_TAG }}', workflow)


if __name__ == '__main__':
    unittest.main()
