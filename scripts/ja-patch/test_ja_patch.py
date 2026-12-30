#!/usr/bin/env python3
"""Offline tests for every fork locale, including the Japanese and Chinese patches."""
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import frontend_image
import ja_catalog


class CatalogTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        catalogs = patch.object(ja_catalog, 'CATALOGS', self.directory)
        catalogs.start()
        self.addCleanup(catalogs.stop)
        self.english = {'first': '{who} has {count} for {who}', 'second': 'Save'}
        (self.directory / 'en.js').write_text(ja_catalog.render(self.english), encoding='utf-8')

    def command(self, *args, data=None):
        output = io.StringIO()
        with redirect_stdout(output), patch('sys.stdin', io.StringIO(data or '')):
            result = ja_catalog.main(args)
        return result, output.getvalue()

    def test_partial_merge_report_reordering_and_explicit_prune(self):
        for locale, save in [('ja', '保存'), ('zh', '保存')]:
            with self.subTest(locale=locale):
                options = ['--locale', locale]
                path = self.directory / f'{locale}.js'
                self.command(*options, 'merge', '-', data=json.dumps({'second': save}))
                self.assertEqual(self.command(*options, 'check')[0], 1)
                self.assertIn('1 missing', self.command(*options, 'status')[1])
                self.assertEqual(json.loads(self.command(*options, 'missing')[1]), {'first': self.english['first']})
                fragment = self.directory / 'update.json'
                fragment.write_text(json.dumps({'first': '{count} / {who} / {who}'}))
                self.command(*options, 'merge', str(fragment))
                self.assertEqual(self.command(*options, 'check')[0], 0)
                catalog = ja_catalog.read_catalog(path)
                self.assertEqual(list(catalog), list(self.english))
                self.assertEqual(catalog['second'], save)
                original = path.read_bytes()
                path.write_text(ja_catalog.render({'obsolete': 'old', **catalog}), encoding='utf-8')
                self.assertEqual(self.command(*options, 'check')[0], 1)
                self.command(*options, 'prune')
                self.assertEqual(path.read_bytes(), original)

    def test_invalid_merge_never_changes_existing_file(self):
        path = self.directory / 'ja.js'
        path.write_text(ja_catalog.render({'second': '保存'}), encoding='utf-8')
        original = path.read_bytes()
        for data in ['{"second":"new","other":"unknown"}', '{"first":"{count} {who}"}',
                     '{"first":"{count} {who} {other}"}', '{"second":"{new}"}', '{"second":"{bad-token}"}',
                     '{"second":"x","second":"y"}', '{"second":" "}', '{"second":false}', '[]', 'invalid']:
            with self.subTest(data=data), self.assertRaises(ValueError):
                self.command('merge', '-', data=data)
            self.assertEqual(path.read_bytes(), original)

    def test_check_detects_placeholder_drift_and_order(self):
        for translations in [{'second': '保存', 'first': self.english['first']},
                             {'first': '{who}', 'second': '保存'}]:
            (self.directory / 'ja.js').write_text(ja_catalog.render(translations), encoding='utf-8')
            self.assertEqual(self.command('check')[0], 1)

    def test_rebase_can_remove_keys_and_change_tokens_together(self):
        path = self.directory / 'ja.js'
        path.write_text(ja_catalog.render({'first': '{who}', 'obsolete': 'old', 'second': '保存'}))
        self.command('prune')
        self.assertEqual(self.command('check')[0], 1)
        self.command('merge', '-', data='{"first":"{count} / {who} / {who}"}')
        self.assertEqual(self.command('check')[0], 0)

    def test_blank_values_and_legacy_patch_fragments(self):
        path = self.directory / 'ja.js'
        path.write_text(ja_catalog.render({'first': self.english['first'], 'second': '  '}))
        self.assertIn('missing: second', self.command('status')[1])
        self.assertEqual(json.loads(self.command('missing')[1]), {'second': 'Save'})
        self.command('merge', '-', data='  "second": "保存",')
        self.assertEqual(self.command('check')[0], 0)

    def test_modules_are_data_only(self):
        path = self.directory / 'ja.js'
        path.write_text('const dictionary = {}\nexecute()\nexport default dictionary')
        with self.assertRaises(ValueError):
            ja_catalog.read_catalog(path)


class FrontendTests(unittest.TestCase):
    def test_paired_images(self):
        for locale in ja_catalog.LOCALES:
            tag = f'{locale}-v0.8.6-r12'
            self.assertEqual(frontend_image.metadata('Fork/InboxBridge', tag, '0.8.6', 'a' * 40), {
                'revision': 'a' * 40,
                'backend': 'ghcr.io/tdferreira/inboxbridge-backend:v0.8.6',
                'versioned': f'ghcr.io/fork/inboxbridge-frontend-{locale}:v0.8.6-{locale}.12',
                'by_commit': f'ghcr.io/fork/inboxbridge-frontend-{locale}:sha-' + 'a' * 40,
                'frontend': f'ghcr.io/fork/inboxbridge-frontend-{locale}:{tag}',
            })

    def test_invalid_inputs(self):
        for tag in ['v1.2.3', 'ja-v1.2.3', 'ja-v1.2.3-r0', 'zh-v1.2.3-r01', 'ja-v1.2.3-r１',
                    'ja-v1.2.3-r1\nextra=value', 'zh-v1.2.3-r$(id)', 'zh-v1.2.4-r1',
                    'xx-v1.2.3-r1', 'ja-v1.2.3-r' + '1' * 128]:
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                frontend_image.metadata('example/fork', tag, '1.2.3', 'a' * 40)

        with self.assertRaises(ValueError):
            frontend_image.metadata('example/fork', 'ja-v1.2.3-r1', '1.2.3', 'HEAD')

    def test_repository_components(self):
        images = frontend_image.metadata('My-Team/Inbox.Bridge_2-fork', 'ja-v1.2.3-r1', '1.2.3', 'a' * 40)
        self.assertEqual(images['frontend'], 'ghcr.io/my-team/inbox.bridge_2-fork-frontend-ja:ja-v1.2.3-r1')
        for repo in ['repo', '../fork', 'example/repo\nother=bad', 'owner/repo:tag',
                     '/fork', 'owner/', 'owner/path/fork', 'owner//fork', '-owner/fork',
                     'owner-/fork', 'bad_owner/fork', 'owner/.fork', 'owner/fork-',
                     'owner/fork._test', 'owner/fořk', 'öwner/fork', 'owner/' + 'a.' * 5000]:
            with self.subTest(repo=repo), self.assertRaises(ValueError):
                frontend_image.metadata(repo, 'ja-v1.2.3-r1', '1.2.3', 'a' * 40)

    def test_prepare_rejects_cli_destinations(self):
        with tempfile.TemporaryDirectory() as tmp:
            destination = Path(tmp) / 'custom'
            result = subprocess.run(
                [sys.executable, frontend_image.__file__, 'prepare', str(destination)],
                cwd=tmp, capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 2, result.stderr)
            self.assertIn('unrecognized arguments', result.stderr)
            self.assertFalse(destination.exists())

    def test_frontend_only_context(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(frontend_image, 'ROOT', Path(tmp)):
            root = Path(tmp)
            out = root / '.locale-frontend-context'
            for name in ['LICENSE', 'target/quarkus-app/app.jar', 'admin-ui/src/main.jsx',
                         'admin-ui/nginx.conf', 'admin-ui/nginx-main.conf', 'admin-ui/dist/index.html',
                         'admin-ui/dist/assets/app.js', 'docker/release/ingress/entrypoint.sh',
                         'docker/release/ingress/default.conf.template']:
                source = root / name
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text(name)
            link = root / 'admin-ui/dist/outside'
            link.symlink_to(root / 'target')
            with self.assertRaises(ValueError):
                frontend_image.prepare()
            self.assertFalse(out.exists())
            link.unlink()
            for target in [root / 'target', root / 'missing', root / 'admin-ui/dist']:
                with self.subTest(target=target):
                    out.symlink_to(target)
                    with self.assertRaises(ValueError):
                        frontend_image.prepare()
                    self.assertTrue(out.is_symlink())
                    self.assertFalse((target / 'frontend').exists())
                    out.unlink()
            frontend_image.prepare()
            self.assertEqual({str(p.relative_to(out)) for p in out.rglob('*') if p.is_file()},
                             {'LICENSE', 'frontend/index.html', 'frontend/assets/app.js', 'nginx.conf',
                              'nginx-main.conf', 'ingress/default.conf.template', 'ingress/entrypoint.sh'})
            index = out / 'frontend/index.html'
            index.write_text('existing')
            with self.assertRaises(ValueError):
                frontend_image.prepare()
            self.assertEqual(index.read_text(), 'existing')

    def test_workflow_smokes_before_publishing_only_frontend(self):
        workflow = (ja_catalog.ROOT / '.github/workflows/ja-frontend-image.yml').read_text()
        for locale in ja_catalog.LOCALES:
            self.assertIn(f"      - '{locale}-v*'", workflow)
        self.assertNotIn("'v*'", workflow)
        self.assertNotIn('Dockerfile.backend', workflow)
        self.assertIn('python3 scripts/ja-patch/frontend_image.py prepare\n', workflow)
        self.assertIn('--tag "$FRONTEND_IMAGE" .locale-frontend-context\n', workflow)
        self.assertIn('--push .locale-frontend-context\n', workflow)
        self.assertIn('linux/amd64,linux/arm64', workflow)
        self.assertLess(workflow.index('smoke-images.sh'), workflow.index('--push'))


class RepositoryTests(unittest.TestCase):
    def test_complete_ordered_catalogs(self):
        english = ja_catalog.read_catalog(ja_catalog.CATALOGS / 'en.js')
        for locale in ja_catalog.CATALOG_LOCALES:
            with self.subTest(locale=locale):
                catalog = ja_catalog.read_catalog(ja_catalog.CATALOGS / f'{locale}.js')
                self.assertEqual(list(catalog), list(english))
                self.assertEqual(ja_catalog.invalid_entries(english, catalog), [])
                self.assertEqual(catalog['language.' + locale], english['language.' + locale])
                self.assertNotEqual(catalog['auth.signIn'], english['auth.signIn'])


if __name__ == '__main__':
    unittest.main()
