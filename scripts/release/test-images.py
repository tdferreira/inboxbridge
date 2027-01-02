#!/usr/bin/env python3
"""Regression coverage for release naming, context isolation and publication gates."""
import importlib.util
from pathlib import Path
import tempfile
import sys
import json
import os
import re
import shutil
import subprocess
import uuid
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parents[2]


def load(name):
    spec=importlib.util.spec_from_file_location(name, Path(__file__).with_name(name+'.py'))
    module=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ContainerReleaseTests(unittest.TestCase):
    def test_official_and_fork_names_share_the_same_release_contract(self):
        helper=load('image-metadata')
        for repo in ('tdferreira/inboxbridge','ExampleOwner/inboxbridge'):
            result=helper.metadata(repo,'v1.2.3-rc.1','a'*40)
            self.assertEqual(result['backend_image'],'ghcr.io/'+repo.lower()+'-backend')
            self.assertEqual(result['frontend_image'],'ghcr.io/'+repo.lower()+'-frontend')
            self.assertEqual(result['image_tag'],'v1.2.3-rc.1')
        for bad in ('../main','v1.2.3$(touch injected)','v1.2.3\nextra=true','v1.2.3+build'):
            with self.assertRaises(ValueError): helper.metadata('example/repo',bad,'a'*40)
        with self.assertRaises(ValueError): helper.metadata('example/repo','v1.2.3','main')

    def test_context_contains_only_built_outputs_and_public_runtime_config(self):
        helper=load('prepare-images')
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)/'source'; out=Path(directory)/'context'
            for name,body in {'target/quarkus-app/quarkus-run.jar':'runtime',
                              'admin-ui/dist/index.html':'<html>', 'admin-ui/nginx.conf':'nginx',
                              'admin-ui/nginx-main.conf':'nginx', 'LICENSE':'license',
                              'docker/release/ingress/default.conf.template':'proxy template',
                              'docker/release/ingress/entrypoint.sh':'proxy entrypoint',
                              '.env':'synthetic-private-canary', 'certs/ca.key':'synthetic-private-canary',
                              '.dev-local/encryption-key':'synthetic-private-canary'}.items():
                file=root/name;file.parent.mkdir(parents=True,exist_ok=True);file.write_text(body)
            with patch.object(helper,'ROOT',root): helper.prepare(out)
            self.assertEqual({str(p.relative_to(out)) for p in out.rglob('*') if p.is_file()},
                             {'backend/quarkus-run.jar','frontend/index.html','nginx.conf','nginx-main.conf','LICENSE',
                              'ingress/default.conf.template','ingress/entrypoint.sh'})
            with patch.object(helper,'ROOT',root), self.assertRaises(ValueError): helper.prepare(out)

    def test_missing_outputs_fail_before_context_creation(self):
        helper=load('prepare-images')
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);out=root/'context'
            with patch.object(helper,'ROOT',root), self.assertRaises(ValueError): helper.prepare(out)
            self.assertFalse(out.exists())

    def test_context_refuses_existing_symlink_destination_without_overwriting_target(self):
        helper=load('prepare-images')
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory); protected=root/'existing'; protected.mkdir()
            canary=protected/'canary'; canary.write_text('synthetic-preserve-me')
            output=root/'context'; output.symlink_to(protected, target_is_directory=True)
            with patch.object(helper,'ROOT',root), self.assertRaises(ValueError): helper.prepare(output)
            self.assertEqual(canary.read_text(), 'synthetic-preserve-me')
            self.assertEqual(list(protected.iterdir()), [canary])

    def test_repository_metadata_rejects_shell_newline_and_path_payloads(self):
        helper=load('image-metadata')
        for repository in ('owner/../repo', 'owner/repo\nextra=true',
                           'owner/repo$(id)', 'owner/repo/other', '-'*100000+'!'):
            with self.assertRaises(ValueError): helper.metadata(repository, 'v0.8.4', 'a'*40)

    def test_image_override_preserves_ingress_and_isolation_without_reading_operator_env(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary=Path(directory)
            shutil.copyfile(ROOT/'docker-compose.yml',temporary/'base.yml')
            (temporary/'.env').write_text('')
            env={**os.environ,'INBOXBRIDGE_BACKEND_IMAGE':'example/backend:v1.2.3',
                 'INBOXBRIDGE_FRONTEND_IMAGE':'example/frontend:v1.2.3',
                 'PUBLIC_BIND_ADDRESS':'127.0.0.1','PUBLIC_PORT':'3000'}
            result=subprocess.check_output(['docker','compose','--project-directory',directory,
                '--env-file',str(temporary/'.env'),'-f',str(temporary/'base.yml'),
                '-f',str(ROOT/'docker-compose.images.yml'),'config','--format','json'],env=env,text=True)
            services=json.loads(result)['services']
            self.assertEqual(services['inboxbridge']['image'],'example/backend:v1.2.3')
            self.assertEqual(services['inboxbridge-admin']['image'],'example/frontend:v1.2.3')
            for name in ('inboxbridge', 'inboxbridge-admin'):
                self.assertEqual(services[name]['pull_policy'], 'missing')
            self.assertFalse(services['inboxbridge'].get('ports'))
            self.assertFalse(services['postgres'].get('ports'))
            self.assertEqual(services['inboxbridge-admin']['ports'][0]['host_ip'],'127.0.0.1')

    def test_disposable_root_owned_certificates_can_be_removed_without_capabilities(self):
        volume='inboxbridge-cleanup-test-'+uuid.uuid4().hex
        subprocess.run(['docker','volume','create',volume],check=True,capture_output=True)
        mount=['--mount',f'type=volume,source={volume},target=/certs']
        try:
            subprocess.run(['docker','run','--rm','--network','none',*mount,'alpine:3.25.1',
                'sh','-c','mkdir /certs/private; chmod 700 /certs/private; echo synthetic > /certs/private/key'],check=True,capture_output=True)
            denied=subprocess.run(['docker','run','--rm','--network','none','--user','1001:1001',
                *mount,'alpine:3.25.1','sh','-c','rm -rf /certs/private'],capture_output=True)
            self.assertNotEqual(denied.returncode,0)
            subprocess.run(['docker','run','--rm','--network','none','--read-only','--cap-drop','ALL',
                '--security-opt','no-new-privileges',*mount,'alpine:3.25.1','sh','-c','rm -rf /certs/*'],check=True,capture_output=True)
            files=subprocess.check_output(['docker','run','--rm','--network','none',*mount,
                'alpine:3.25.1','ls','-A','/certs'],text=True)
            self.assertEqual(files,'')
        finally:
            subprocess.run(['docker','volume','rm',volume],check=True,capture_output=True)

    def test_nginx_configs_are_readable_from_private_checkouts(self):
        # Docker COPY otherwise preserves 0600 from a checkout made with umask 077.
        for path in ('dev/Dockerfile.frontend', 'admin-ui/Dockerfile', 'docker/release/Dockerfile.frontend'):
            with self.subTest(path=path):
                image = (ROOT / path).read_text().split('FROM nginx:')[-1]
                self.assertIn('USER 101:101', image)
                configs = [line for line in image.splitlines()
                           if line.startswith('COPY ') and ' /etc/nginx/' in line]
                self.assertEqual(len(configs), 3 if path.startswith('docker/release/') else 2)
                for line in configs:
                    self.assertIn(' --chmod=0444 ', line)

    def test_release_checks_both_ingress_modes_as_the_runtime_user(self):
        image = (ROOT / 'docker/release/Dockerfile.frontend').read_text()
        # The file mode alone does not grant search permission on the parent.
        directory = '/etc/nginx/inboxbridge'
        for config in ('internal-tls.conf', 'proxy.conf.template'):
            path = f'{directory}/{config}'
            self.assertLess(image.index(f' {path}'), image.index(f'chmod 0555 {directory}'))
            self.assertLess(image.index(f'chmod 0555 {directory}'), image.index('USER 101:101'))
            self.assertLess(image.index('USER 101:101'), image.index(f'test -r {path}'))
            self.assertIn(f'test ! -w {path}', image)

    def test_only_the_app_document_can_request_first_party_location(self):
        main = (ROOT / 'admin-ui/nginx-main.conf').read_text()
        policy = re.search(r'map \$uri \$inboxbridge_permissions_policy\s*\{([^}]+)\}', main)
        self.assertIsNotNone(policy)
        self.assertEqual(policy.group(1).split(';')[-1].strip(), '')
        self.assertEqual([rule.strip() for rule in policy.group(1).split(';') if rule.strip()], [
            'default "camera=(), geolocation=(), microphone=()"',
            '/index.html "camera=(), geolocation=(self), microphone=()"',
        ])
        for path in ('admin-ui/nginx.conf', 'docker/release/ingress/default.conf.template'):
            with self.subTest(path=path):
                config = (ROOT / path).read_text()
                self.assertEqual(re.findall(r'add_header Permissions-Policy ([^;]+);', config),
                                 ['$inboxbridge_permissions_policy always'])
                self.assertIn('proxy_hide_header Permissions-Policy;', config)

    def test_ingress_reports_only_known_negotiated_key_exchanges(self):
        tls = (ROOT / 'admin-ui/nginx.conf').read_text()
        proxy = (ROOT / 'docker/release/ingress/default.conf.template').read_text()
        for config in (tls, proxy):
            self.assertIn('proxy_hide_header X-InboxBridge-Key-Exchange;', config)
        self.assertNotIn('add_header X-InboxBridge-Key-Exchange', proxy)
        self.assertIn('add_header X-InboxBridge-Key-Exchange $inboxbridge_exchange always;', tls)
        self.assertIn('map "$ssl_protocol:$ssl_curve" $inboxbridge_exchange {', tls)
        self.assertIn('ssl_ecdh_curve auto;', tls)
        self.assertIn('ssl_prefer_server_ciphers on;', tls)
        self.assertIn('ssl_ciphers ECDHE+AESGCM:ECDHE+CHACHA20;', tls)
        # Exercise the map patterns offline. Live handshakes run in the smoke tests.
        rules = re.findall(r'(?m)^  ~(\*?)(\S+) (hybrid|classical);', tls)
        for value, expected in (
                ('TLSv1.3:X25519MLKEM768', ['hybrid']), ('TLSv1.3:0x11ec', ['hybrid']),
                ('TLSv1.3:X25519', ['classical']), ('TLSv1.3:prime256v1', ['classical']),
                ('TLSv1.2:', ['classical']), ('TLSv1.3:', []), ('TLSv1.3:unknown', [])):
            actual = [label for insensitive, pattern, label in rules
                      if re.match(pattern, value, re.I if insensitive else 0)]
            self.assertEqual(expected, actual, value)

    def test_same_images_preserve_command_override_and_explicit_tls_choice(self):
        backend=(ROOT/'docker/release/Dockerfile.backend').read_text()
        self.assertIn('CMD ["java"',backend)
        self.assertNotIn('ENTRYPOINT',backend)
        standard=(ROOT/'docker/release/Dockerfile.frontend').read_text()
        self.assertIn('nginx.conf /etc/nginx/inboxbridge/internal-tls.conf',standard)
        self.assertIn('ENV TLS_ENABLED=true',standard)
        self.assertIn('listen 8443 ssl',(ROOT/'admin-ui/nginx.conf').read_text())
        proxy=(ROOT/'docker/release/ingress/default.conf.template').read_text()
        self.assertIn('server inboxbridge:8080 resolve',proxy)
        self.assertIn('proxy_set_header X-Forwarded-Proto https;',proxy)
        self.assertIn('proxy_set_header X-Forwarded-Port 443;',proxy)
        self.assertIn('proxy_set_header Forwarded "";',proxy)
        self.assertNotIn('proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for',proxy)
        for workflow in ('build','release'):
            self.assertIn('sh scripts/release/smoke-proxy-images.sh',
                          (ROOT/'.github/workflows'/f'{workflow}.yml').read_text())
        entrypoint=(ROOT/'docker/release/ingress/entrypoint.sh').read_text()
        self.assertIn('case "${TLS_ENABLED-true}"',entrypoint)
        self.assertIn('TLS_ENABLED=true requires readable',entrypoint)

    def test_release_checks_exact_tag_and_tests_before_registry_publication(self):
        workflow=(ROOT/'.github/workflows/release.yml').read_text()
        self.assertIn('ref: ${{ steps.release_meta.outputs.tag_name }}',workflow)
        gates=['Verify backend and package runtime','Test frontend',
               'Rebuild production PostgreSQL runtime','Build and smoke-test release images',
               'Publish versioned multiarchitecture images','Publish GitHub release']
        positions=[workflow.index('- name: '+gate) for gate in gates]
        self.assertEqual(positions,sorted(positions))
        self.assertIn('packages: write',workflow)
        publish=(ROOT/'scripts/release/publish-images.sh').read_text()
        self.assertIn('--platform linux/amd64,linux/arm64',publish)
        self.assertNotIn(':latest',publish)
        self.assertIn('--provenance=true --sbom=true',publish)
        smoke=(ROOT/'scripts/release/smoke-images.sh').read_text()
        self.assertIn('compose cp cert-init:/certs/ca.crt',smoke)
        self.assertIn('compose down && compose up -d',smoke)
        self.assertIn('test "$(cluster_id)" = "$original_id"',smoke)
        self.assertIn('check_data 16',smoke)
        self.assertIn('check_data 18',smoke)
        self.assertNotIn('--insecure',smoke)
        self.assertIn('https://localhost:',smoke)
        self.assertIn('--network none --read-only --cap-drop ALL',smoke)
        self.assertIn('source=$task_tmp/certs,target=/certs',smoke)
        self.assertIn('SELECT max(version::int) FROM flyway_schema_history',smoke)
        self.assertIn("user_handle='legacy-handle'",smoke)
        for name in ('build','release'):
            workflow=(ROOT/f'.github/workflows/{name}.yml').read_text()
            prepare=workflow.index('-Dtest.inboxbridge.legacyDump="$RUNNER_TEMP/released.dump"')
            self.assertIn('-Dtest.inboxbridge.postgres.image=postgres:18.', workflow)
            self.assertIn('Postgres*QuarkusTest,AdminSecretManagementTransitQuarkusTest,PostgresUpgradeTest', workflow)
            self.assertNotIn('-Dinboxbridge.test.', workflow)
            exercise=workflow.index('LEGACY_DUMP="$RUNNER_TEMP/released.dump" sh scripts/release/smoke-images.sh')
            self.assertLess(prepare,exercise)
            candidate=workflow.index('LEGACY_DUMP="$RUNNER_TEMP/released.dump" bash scripts/validation/test-postgres18-compose.sh')
            self.assertLess(prepare,candidate)
            crash=workflow.index('bash scripts/validation/test-postgres18-compose.sh --crash')
            if name == 'release':
                publish=workflow.index('- name: Publish versioned multiarchitecture images')
                self.assertLess(candidate,publish)
                self.assertLess(crash,publish)


if __name__=='__main__': unittest.main()
