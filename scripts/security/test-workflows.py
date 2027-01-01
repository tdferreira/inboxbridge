#!/usr/bin/env python3
"""Exercise release input handling without publishing or accessing credentials."""
import os
from pathlib import Path
import re
import runpy
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


def steps(path):
    return path.read_text().split("      - name: ")[1:]


class WorkflowSecurityTests(unittest.TestCase):
    def test_mail_regressions_block_ci_and_release(self):
        for workflow in ('build', 'release'):
            jobs = steps(ROOT / f'.github/workflows/{workflow}.yml')
            backend = next(i for i, step in enumerate(jobs) if "mvn -q -Dit.test='*QuarkusIT' verify" in step)
            self.assertEqual(jobs[backend + 1].strip(),
                             'Require mail regression results\n        run: python3 scripts/validation/check-mail-regressions.py')
        check = runpy.run_path(str(ROOT / 'scripts/validation/check-mail-regressions.py'))
        for suite, cases in check['REQUIRED'].items():
            source = (ROOT / 'src/test/java/dev/inboxbridge' / (suite.replace('.', '/') + '.java')).read_text()
            for case in cases:
                self.assertIn('void ' + case + '(', source)
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            required = {'Example': ['critical']}
            with self.assertRaises(FileNotFoundError):
                check['verify'](path, required)
            report = path / 'TEST-dev.inboxbridge.Example.xml'
            case = '<testcase classname="dev.inboxbridge.Example" name="critical">{}</testcase>'
            for bad in ['', case.format('') * 2, *(case.format(f'<{tag}/>') for tag in ('skipped', 'error', 'failure', 'flakyFailure', 'flakyError'))]:
                report.write_text('<testsuite>' + bad + '</testsuite>')
                with self.assertRaises(ValueError):
                    check['verify'](path, required)
            report.write_text('<testsuite>' + case.format('') + '</testsuite>')
            check['verify'](path, required)

    def test_maintainer_approval_is_a_protected_job_for_every_pr_author(self):
        workflow = (ROOT / '.github/workflows/maintainer-approval.yml').read_text()
        self.assertIn('  pull_request:\n    branches: [main]', workflow)
        self.assertIn('types: [opened, reopened, synchronize, ready_for_review, edited]', workflow)
        self.assertIn('permissions: {}', workflow)
        self.assertIn('environment: maintainer-approval', workflow)
        self.assertIn('group: maintainer-approval-${{ github.event.pull_request.number }}', workflow)
        self.assertIn('cancel-in-progress: true', workflow)
        self.assertIn('if: ${{ !github.event.pull_request.draft }}', workflow)
        self.assertNotIn('pull_request.author', workflow)
        self.assertNotIn('pull_request.user', workflow)
        self.assertNotIn('github.actor', workflow)
        self.assertNotIn('pull_request_target:', workflow)
        self.assertNotIn('workflow_dispatch:', workflow)
        self.assertNotRegex(workflow, r'(?m)^\s+uses:')
        self.assertNotRegex(workflow, r'(?m)^\s+\w[\w-]*:\s*write\b')
        # Exercise the exact step: it must have no checkout, API call or secret input.
        gate = steps(ROOT / '.github/workflows/maintainer-approval.yml')
        self.assertEqual(len(gate), 1)
        script = gate[0].split('        run: ', 1)[1].strip()
        self.assertEqual(script, "echo 'The designated maintainer approved this candidate.'")
        result = subprocess.run(['sh', '-c', script], env={}, capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, 'The designated maintainer approved this candidate.\n')

    def test_actions_have_immutable_commit_references(self):
        for path in (ROOT / ".github/workflows").glob("*.yml"):
            for action in re.findall(r"uses:\s*([^\s]+)", path.read_text()):
                self.assertRegex(action, r"^[^@]+@[a-f0-9]{40}$", str(path))

    def test_java_images_are_pinned_to_patched_multi_arch_releases(self):
        # Version output is checked in smoke tests; immutable manifests prevent
        # a later tag change from substituting an unreviewed runtime.
        for name in ('Dockerfile', 'dev/Dockerfile.backend', 'docker/release/Dockerfile.backend'):
            stages = (ROOT / name).read_text().split('FROM ')[1:]
            self.assertTrue(stages, name)
            for stage in stages:
                self.assertRegex(stage.splitlines()[0], r'^(?:maven:3\.10\.3-eclipse-temurin-25|eclipse-temurin:25\.0\.5\.1_2-jre-noble)@sha256:[a-f0-9]{64}(?: AS build)?$')
                self.assertNotIn('-XX:-UseBASE64Intrinsics', stage)
        self.assertNotIn('-XX:-UseBASE64Intrinsics', (ROOT / 'dev/compose.yaml').read_text())
        for workflow in ('build', 'release'):
            workflow_steps = steps(ROOT / f'.github/workflows/{workflow}.yml')
            setup = next(step for step in workflow_steps if step.startswith('Set up Java\n'))
            self.assertIn("java-version: '25'", setup)
            self.assertIn('verify-signature: true', setup)
            self.assertIn('check-latest: true', setup)
            check = next(i for i, step in enumerate(workflow_steps) if 'check-java-runtime.py' in step)
            backend = next(i for i, step in enumerate(workflow_steps) if 'mvn -q' in step)
            self.assertLess(check, backend)
            self.assertNotIn('-XX:-UseBASE64Intrinsics', ''.join(workflow_steps))

    def test_runtime_version_check_rejects_old_or_unidentified_jvms(self):
        check = runpy.run_path(str(ROOT / 'scripts/security/check-java-runtime.py'))['check']
        for version in ('25.0.5.1', '25.0.6', '25.0.6.1'):
            self.assertEqual(check(f'openjdk version "{version}"\nTemurin-{version}+2'), version + '+2')
        for report in ('', 'openjdk version "25.0.5.1"',
                       'openjdk version "25.0.5.1"\nTemurin-25.0.5.1+1',
                       'openjdk version "25.0.6-ea"\nTemurin-25.0.6+2',
                       'openjdk version "25.0.6"\nTemurin-25.0.5+8',
                       'openjdk version "25.0.5"\nTemurin-25.0.5+8',
                       'openjdk version "25.0.4.1"\nTemurin-25.0.4.1+1',
                       'openjdk version "21.0.9"\nTemurin-21.0.9+1'):
            with self.assertRaises(ValueError):
                check(report)

    def test_context_values_never_become_shell_source(self):
        for path in (ROOT / ".github/workflows").glob("*.yml"):
            for step in steps(path):
                script = step.partition("        run:")[2]
                self.assertNotIn("${{", script, step.splitlines()[0])

    def test_release_notes_include_tagged_upgrade_guide_and_generated_history(self):
        workflow = ROOT / ".github/workflows/release.yml"
        step = next(item for item in steps(workflow) if item.startswith("Generate release notes\n"))
        script = "\n".join(line[10:] for line in step.split("        run: |\n", 1)[1].splitlines())
        # Exercise the actual rendering commands without GitHub or credentials.
        stubs = """
gh() { echo '{}'; }
jq() { echo 'Generated changes https://github.com/example/bridge/compare/old...new'; }
"""
        for tag in ("v0.8.6", "v0.8.8", "v1.2.3", "v1.2.3-rc.1"):
            with self.subTest(tag=tag), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "docs").mkdir()
                guide = (ROOT / "docs/UPGRADE.md").read_text()
                (root / "docs/UPGRADE.md").write_text(guide)
                summaries = {}
                for version in ("0.8.6", "0.8.8"):
                    filename = "RELEASE_" + version.replace(".", "_") + ".md"
                    summaries["v" + version] = (ROOT / "docs" / filename).read_text()
                    (root / "docs" / filename).write_text(summaries["v" + version])
                base = f"https://github.com/example/bridge/blob/{tag}"
                env = dict(PATH=os.environ["PATH"], TAG_NAME=tag, DOCS_BASE_URL=base,
                           REPOSITORY="example/bridge", RELEASE_BUNDLE=f"inboxbridge-{tag}.zip",
                           RELEASE_CHECKSUM=f"inboxbridge-{tag}.sha256", CHROME_PACKAGE="chrome.zip",
                           FIREFOX_PACKAGE="firefox.xpi", BACKEND_REPOSITORY="example/backend",
                           FRONTEND_REPOSITORY="example/frontend", GITHUB_OUTPUT=str(root / "output"))
                result = subprocess.run(["bash", "-c", stubs + script], cwd=root, env=env,
                                        capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, 0, result.stderr)
                notes = (root / "release-notes.md").read_text()
                if tag == "v0.8.6":
                    self.assertTrue(notes.startswith("## InboxBridge 0.8.6\n"))
                    self.assertIn("### What changed", notes)
                    self.assertLess(notes.index("### What changed"), notes.index("## Upgrading InboxBridge"))
                    self.assertIn("ML-KEM-768", notes)
                    self.assertIn("RSA-OAEP-SHA256", notes)
                elif tag == "v0.8.8":
                    self.assertTrue(notes.startswith("## InboxBridge 0.8.8\n"))
                    self.assertLess(notes.index("### Before resuming polling"), notes.index("## Upgrading InboxBridge"))
                    self.assertIn("reconnect", notes)
                    self.assertIn("V76", notes)
                    self.assertNotIn("InboxBridge 0.8.6", notes)
                else:
                    self.assertNotIn("InboxBridge 0.8.8", notes)
                    self.assertTrue(notes.startswith("## Upgrading InboxBridge"))
                    self.assertNotIn("InboxBridge 0.8.6", notes)
                self.assertEqual(notes.count("## Upgrading InboxBridge"), 1)
                self.assertIn(f"   release={tag}\n", notes)
                self.assertNotIn("vX.Y.Z", notes)
                self.assertIn('sha256sum -c "inboxbridge-${release}.sha256"', notes)
                self.assertIn("docker compose down && docker compose up -d", notes)
                self.assertIn("Never run `docker compose down -v`", notes)
                self.assertLess(notes.index("sslmode=verify-full"), notes.index("   release="))
                self.assertIn("PostgreSQL 18 is now the default", notes)
                self.assertIn("postgres18_data", notes)
                self.assertIn("X25519MLKEM768", notes)
                self.assertIn("### Why PostgreSQL 18?\n\n- **Post-quantum cryptography (PQC)", notes)
                self.assertIn("encrypted database traffic today", notes)
                self.assertIn("secure classical TLS", notes)
                self.assertIn("14 November 2030", notes)
                self.assertLess(notes.index("### Why PostgreSQL 18?"), notes.index("## Install And Artifacts"))
                self.assertIn(f"{base}/docs/UPGRADE.md", notes)
                self.assertIn("Generated changes https://github.com/example/bridge/compare/old...new", notes)
                self.assertEqual((root / "output").read_text(), "notes_file=release-notes.md\n")
                source = summaries.get(tag, "") + guide
                for link in re.findall(r"\]\(([^)]+)\)", source):
                    if link.startswith("https://"):
                        self.assertIn(link, notes)
                        continue
                    self.assertIn(f"]({base}/docs/{link})", notes)
                    filename, _, anchor = link.partition("#")
                    document = (ROOT / "docs" / filename).read_text()
                    if anchor:
                        headings = re.findall(r"^#+ (.+)$", document, re.MULTILINE)
                        self.assertIn(anchor, [title.lower().replace(" ", "-") for title in headings])

    def test_release_tags_are_validated_as_data(self):
        metadata = next(step for step in steps(ROOT / ".github/workflows/release.yml")
                        if step.startswith("Resolve release metadata\n"))
        script = metadata.split("        run: |\n", 1)[1]
        script = "\n".join(line[10:] for line in script.splitlines())
        for event in ("push", "workflow_dispatch"):
            for tag, valid in (("v1.2.3", True), ("v1.2.3-rc.1", True),
                               ("v1.2.3$(touch injected)", False),
                               ('v1.2.3"; touch injected; #', False),
                               ("v1.2.3\nextra_output=attacker", False), ("../main", False)):
                with self.subTest(event=event, tag=tag), tempfile.TemporaryDirectory() as directory:
                    output = Path(directory) / "output"
                    env = {**os.environ, "RELEASE_EVENT_NAME": event,
                           "INPUT_TAG_NAME": tag, "REF_NAME": tag,
                           "REPOSITORY": "example/inboxbridge", "GITHUB_OUTPUT": str(output)}
                    result = subprocess.run(["bash", "-c", script], cwd=directory, env=env,
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual(result.returncode == 0, valid, result.stderr)
                    self.assertFalse((Path(directory) / "injected").exists())
                    if valid:
                        self.assertEqual(output.read_text(), f"tag_name={tag}\n"
                                         f"docs_base_url=https://github.com/example/inboxbridge/blob/{tag}\n")
                    else:
                        self.assertFalse(output.exists())


if __name__ == "__main__":
    unittest.main()
