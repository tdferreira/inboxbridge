#!/usr/bin/env python3
"""Exercise storage decisions on synthetic trees. Never mount or query a live database."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import sys
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class StorageTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.volume = Path(temporary.name)

    def cluster(self, path, major=16):
        for name in ('base', 'global', 'pg_wal'):
            (path / name).mkdir(parents=True, exist_ok=True)
        (path / 'global/pg_control').write_text('synthetic')
        (path / 'PG_VERSION').write_text(f'{major}\n')

    def check(self, command, *args, ok=False):
        result = subprocess.run(['bash', '-euo', 'pipefail', '-c',
                                 'source docker/postgres-storage.sh; '
                                 'pg_controldata() { echo "Database system identifier:  123"; }; '
                                 + command + ' "$@"', 'test', str(self.volume), *args],
                                cwd=ROOT, text=True, capture_output=True, timeout=5)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        if not ok:
            self.assertIn('Refusing', result.stderr)
        return result.stdout.strip()

    def test_unrelated_compose_project_is_never_stopped(self):
        docker = self.volume / 'docker'
        docker.write_text('#!/bin/sh\necho "$@" >> calls\necho postgres\n')
        docker.chmod(0o700)
        result = subprocess.run(['bash', str(ROOT / 'scripts/upgrade.sh')], cwd=self.volume,
                                env={'PATH': str(self.volume) + os.pathsep + os.environ['PATH']},
                                text=True, capture_output=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('deployment directory', result.stderr)
        self.assertEqual((self.volume / 'calls').read_text(), 'compose config --services\n')

    def test_interrupted_source_requires_host_check_and_stock_primary(self):
        self.cluster(self.volume)
        pid = self.volume / 'postmaster.pid'
        def mode(state, flag='--offline-copy', expected=None):
            command = ('pg_controldata() { echo "Database cluster state:  ' + state +
                       '"; }; pg16_copy_mode')
            self.assertEqual(self.check(command, flag, ok=bool(expected)), expected or '')
        mode('shut down', '', 'clean')
        mode('in production')
        pid.write_text('1\n')
        mode('in production', '')
        mode('in production', expected='recover')
        for state in ('shut down', 'shut down in recovery', 'in archive recovery',
                      'in crash recovery', 'shutting down', ''):
            mode(state)
        for marker in ('standby.signal', 'recovery.signal', 'tablespace_map', 'backup_label'):
            path = self.volume / marker
            path.touch()
            mode('in production')
            path.unlink()
        (self.volume / 'external').symlink_to('base')
        mode('in production')
        self.assertEqual(pid.read_text(), '1\n')

    def test_copy_digest_detects_wal_changes_without_control_file_updates(self):
        self.cluster(self.volume)
        segment = self.volume / 'pg_wal/segment'
        segment.write_bytes(b'wal')
        first = self.check('pg16_digest', ok=True)
        segment.write_bytes(b'WAL')
        self.assertNotEqual(first, self.check('pg16_digest', ok=True))

    def test_only_empty_initial_install_can_bootstrap(self):
        self.check('resolve_pg16', str(self.volume), '1')
        self.assertEqual(self.check('resolve_pg16', str(self.volume), '0', ok=True), str(self.volume))
        (self.volume / '.unexpected').touch()
        self.check('resolve_pg16', str(self.volume), '0')

    def test_published_flyway_history_is_immutable(self):
        # v0.8.5 includes all the SQL shipped by the previous 13 releases.
        # New migrations must be appended without rewriting an old checksum.
        migrations = ROOT / 'src/main/resources/db/migration'
        history = hashlib.sha256()
        for version in range(1, 76):
            script, = migrations.glob(f'V{version}__*.sql')
            history.update(script.name.encode() + b'\0' + script.read_bytes().replace(b'\r\n', b'\n') + b'\0')
        self.assertEqual(history.hexdigest(), 'a463f5c6f9aefbba3cca67bd23243effca75c5878e896852ea7548edac4bbe2b')

    def test_existing_root_wins_over_changed_pgdata(self):
        self.cluster(self.volume)
        self.assertEqual(self.check('resolve_pg16', str(self.volume / 'pgdata'), '1', ok=True), str(self.volume))

    def test_project_change_cannot_initialize_new_storage(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            certs = state / 'postgres'
            certs.mkdir()
            args = (self.volume, state, certs)
            self.check('select_pg16', *args, '1')
            self.check('select_pg16', *args, 'invalid')
            self.check('select_pg16', *args, 'auto', ok=True)
            (certs / '.require-existing-database').touch()
            self.check('select_pg16', *args, 'auto')
            self.check('select_pg16', *args, '0', ok=True)
            (state / '16').write_text('123')
            (certs / '.require-existing-database').unlink()
            for mode in ('0', '1', 'auto'):
                self.check('select_pg16', *args, mode)
            self.assertEqual(list(self.volume.iterdir()), [])
            self.cluster(self.volume)
            self.check('select_pg16', *args, '1', ok=True)
            (state / '16').write_text('456')
            self.check('select_pg16', *args, '0')

    def test_nested_cluster_is_preserved_and_ambiguous_data_rejected(self):
        self.cluster(self.volume / 'pgdata')
        self.assertEqual(self.check('resolve_pg16', str(self.volume), '1', ok=True), str(self.volume / 'pgdata'))
        self.cluster(self.volume)
        self.check('resolve_pg16', str(self.volume), '0')

    def test_partial_wrong_major_and_misdirected_clusters_fail_closed(self):
        self.cluster(self.volume, 18)
        self.check('resolve_pg16', str(self.volume), '0')
        self.cluster(self.volume)
        self.check('resolve_pg16', str(self.volume / 'other'), '0')
        (self.volume / 'global/pg_control').unlink()
        self.check('resolve_pg16', str(self.volume), '0')

    def test_18_requires_a_completed_restore_bound_to_this_cluster(self):
        self.check('check_upgraded_pg18')
        self.cluster(self.volume / '18/docker', 18)
        self.check('check_upgraded_pg18')
        marker = self.volume / '.inboxbridge-verified'
        marker.write_text('321')
        self.check('check_upgraded_pg18')
        marker.write_text('123')
        self.check('check_upgraded_pg18', ok=True)

    def test_pinned_database_rejects_another_valid_cluster_and_corrupt_state(self):
        data = self.volume / 'data'
        self.cluster(data)
        self.check('check_selection', '16', data, ok=True)
        marker = self.volume / '16'
        for value in ('321', '', 'invalid'):
            marker.write_text(value)
            self.check('check_selection', '16', data)
        marker.write_text('123\n')
        self.check('check_selection', '16', data, ok=True)
        marker.unlink()
        marker.symlink_to('missing')
        self.check('check_selection', '16', data)

    def test_cutover_checks_source_and_blocks_silent_rollback(self):
        target = self.volume / 'target'
        data = target / '18/docker'
        self.cluster(data, 18)
        (target / '.inboxbridge-source').write_text('456')
        self.check('check_selection', '18', data)
        (self.volume / '16').write_text('789')
        self.check('check_selection', '18', data)
        (self.volume / '16').write_text('456')
        self.check('check_selection', '18', data, ok=True)
        (self.volume / '18').write_text('321')
        self.check('check_selection', '18', data)
        (self.volume / '18').write_text('123')
        self.check('check_selection', '18', data, ok=True)
        (self.volume / '16').write_text('123')
        self.check('check_selection', '16', self.volume)

    def test_upgrade_copies_read_only_and_never_activates_a_failed_restore(self):
        docker = self.volume / 'docker'
        log = self.volume / 'calls'
        docker.write_text("""#!/bin/bash
echo "$*" >> "$CALLS"
case "$1" in
  volume) if [ "$2" = inspect ] && [ "$MODE" = missing ]; then exit 1; fi ;;
  ps) if [ "$MODE" = live ]; then echo running; fi ;;
  run) if [ "$MODE" = fail ] && [ "${!#}" = restore ]; then exit 1; fi ;;
esac
""")
        docker.chmod(0o700)
        for mode in ('missing', 'live', 'fail', 'success'):
            log.write_text('')
            env = dict(os.environ, MODE=mode, CALLS=str(log), PATH=str(self.volume) + ':' + os.environ['PATH'])
            result = subprocess.run(['bash', 'scripts/upgrade-postgres18.sh', '--copy-stopped-volume', 'old-volume'],
                                    cwd=ROOT, env=env, text=True, capture_output=True, timeout=5)
            self.assertEqual(result.returncode == 0, mode == 'success', result.stderr)
            self.assertEqual('INBOXBRIDGE_POSTGRES18_VOLUME=' in result.stdout, mode == 'success')
            commands = log.read_text()
            self.assertNotIn('volume rm', commands)
            if mode in ('live', 'missing'):
                self.assertNotIn('volume create', commands)
            else:
                self.assertEqual(commands.count('--network none'), 2)
                self.assertEqual(commands.count('src=old-volume'), 1)
                self.assertIn('src=old-volume,dst=/original,readonly,volume-nocopy', commands)

    def test_restore_binds_target_before_first_healthcheck_without_blocking_legacy_16(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            empty = state / 'empty'
            empty.mkdir()
            self.cluster(self.volume)
            (state / '16').write_text('123')
            # A previous 16 healthcheck alone must not block a real first upgrade.
            args = (empty, state, state, '1')
            self.assertEqual(self.check('transition_action', *args, ok=True), 'migrate')
            (self.volume / '.inboxbridge-source').write_text('456')
            self.check('bind_restored_pg18', state, '789')
            self.assertFalse((state / '18').exists())
            (self.volume / '.inboxbridge-source').write_text('123')
            self.check('bind_restored_pg18', state, '789', ok=True)
            for mode in ('auto', '1', '0'):
                self.check('transition_action', empty, state, state, mode)
            self.check('bind_restored_pg18', state, '999')
            self.assertEqual((state / '18').read_text().strip(), '789')

    def test_automatic_upgrades_once_and_never_replays_stale_source(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / 'target'
            state = Path(directory) / 'state'
            for path in (target, state):
                path.mkdir()
            args = (target, state, state, '1')
            self.check('transition_action', *args)
            self.cluster(self.volume)
            self.assertEqual(self.check('transition_action', *args, ok=True), 'migrate')
            (state / '16').write_text('123')
            (target / '.bridge-migration').mkdir()
            self.check('transition_action', *args)
            (target / '.bridge-migration').rmdir()
            self.cluster(target / '18/docker', 18)
            (target / '.inboxbridge-source').write_text('123')
            control = hashlib.sha256(b'synthetic').hexdigest() + '  -\n'
            (target / '.inboxbridge-control').write_text(control)
            self.check('transition_action', *args)
            (target / '.inboxbridge-verified').write_text('789')
            self.check('transition_action', *args)
            (state / '18').write_text('789')
            self.assertEqual(self.check('transition_action', *args, ok=True), 'reuse')
            empty = Path(directory) / 'missing'
            empty.mkdir()
            for mode in ('auto', '1', '0'):
                self.check('transition_action', empty, state, state, mode)
            (self.volume / 'global/pg_control').write_text('source-was-restarted')
            self.check('transition_action', *args)

    def test_direct_start_checks_original_without_postgres16_tools(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            target = state / 'target'
            target.mkdir()
            check = 'PG_MAJOR=18; pg_controldata() { exit 1; }; check_runtime_transition'
            args = (target, state, state, 'auto')
            self.check(check, *args, ok=True)
            self.cluster(self.volume / 'pgdata')
            control = self.volume / 'pgdata/global/pg_control'
            raw = (12345678901234567890).to_bytes(8, sys.byteorder) + b'control'
            control.write_bytes(raw)
            self.check(check, *args)
            self.assertEqual(list(target.iterdir()), [])
            self.cluster(target / '18/docker', 18)
            (state / '16').write_text('12345678901234567890')
            (state / '18').write_text('789')
            (target / '.inboxbridge-source').write_text('12345678901234567890')
            (target / '.inboxbridge-verified').write_text('789')
            (target / '.inboxbridge-control').write_text(hashlib.sha256(raw).hexdigest() + '  -')
            self.check(check, *args, ok=True)
            control.write_bytes(raw + b'changed')
            self.check(check, *args)
            control.write_bytes(raw)
            (state / '16').write_text('456')
            (target / '.inboxbridge-source').write_text('456')
            self.check(check, *args)

    def test_automatic_fresh_install_requires_opt_in_and_matching_identity_on_restart(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            self.check('check_automatic_pg18', state, state, '1')
            self.check('check_automatic_pg18', state, state, 'auto', ok=True)
            (state / '.require-existing-database').touch()
            self.check('check_automatic_pg18', state, state, 'auto')
            self.cluster(self.volume / '18/docker', 18)
            self.check('check_automatic_pg18', state, state, 'auto')
            (state / '18').write_text('123')
            self.check('check_automatic_pg18', state, state, 'auto', ok=True)
            (state / '18').write_text('456')
            self.check('check_automatic_pg18', state, state, 'auto')

    def test_automatic_requires_verified_restore_and_matching_16_and_18_identities(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            (state / '16').write_text('456')
            self.cluster(self.volume / '18/docker', 18)
            (self.volume / '.inboxbridge-source').write_text('456')
            self.check('check_automatic_pg18', state, state, '1')
            (self.volume / '.inboxbridge-verified').write_text('123')
            self.check('check_automatic_pg18', state, state, '1', ok=True)
            (state / '18').write_text('321')
            self.check('check_automatic_pg18', state, state, '1')
            (state / '18').write_text('123')
            (state / '16').write_text('789')
            self.check('check_automatic_pg18', state, state, '1')

    def test_jdbc_tls_evidence_requires_the_negotiated_server_group(self):
        check = runpy.run_path(str(ROOT / 'scripts/validation/check-jdbc-handshake.py'))['check']
        offer = 'javax.net.ssl|Produced ClientHello handshake message\n"named group": X25519MLKEM768\n'
        hello = 'javax.net.ssl|Consuming ServerHello handshake message\n"named group": '
        for invalid in ('', offer, offer + hello + 'x25519', hello.replace('Consuming','Produced') + 'X25519MLKEM768',
                        hello + 'X25519MLKEM768\n' + hello + '"secp256r1"'):
            with self.assertRaises(SystemExit):
                check(invalid)
        check(offer + hello + '"X25519MLKEM768"')
        check(offer + hello + 'x25519mlkem768,')

    def test_empty_schema_does_not_pass_upgrade_healthcheck(self):
        for name, body in [('pg_isready', 'exit 0'), ('psql', '''
case "$*" in *pg_control_system*) echo 123 ;; *) echo "$RESULT" ;; esac''')]:
            stub = self.volume / name
            stub.write_text('#!/bin/sh\n' + body + '\n')
            stub.chmod(0o700)
        marker = self.volume / '18'
        for response in ('f', '', 't', 't', 'wrong-volume'):
            if response == 'wrong-volume':
                marker.write_text('321')
                response = 't'
            env = dict(os.environ, PG_MAJOR='18', RESULT=response, PATH=str(self.volume) + ':' + os.environ['PATH'])
            expected = response == 't' and (not marker.exists() or marker.read_text().strip() == '123')
            result = subprocess.run(['bash', '-c', 'source docker/postgres-healthcheck.sh; check_database "$1"',
                                     'test', self.volume], cwd=ROOT, env=env, capture_output=True, timeout=5)
            self.assertEqual(result.returncode == 0, expected, result.stderr)
            self.assertEqual(marker.exists(), response == 't')
        self.assertEqual(marker.read_text(), '321')

    def test_fresh_bootstrap_survives_recreation_only_on_the_original_cluster(self):
        for name, body in [('pg_isready', 'exit 0'), ('psql', '''
case "$*" in *pg_control_system*) echo "$IDENTITY" ;; *) echo "$READY" ;; esac''')]:
            stub = self.volume / name
            stub.write_text('#!/bin/sh\n' + body + '\n')
            stub.chmod(0o700)
        first = self.volume / 'first'
        pending = self.volume / '18.bootstrap'
        first.touch()

        def probe(identity='123', ready='f', ok=False):
            env = dict(os.environ, PG_MAJOR='18', IDENTITY=identity, READY=ready,
                       INBOXBRIDGE_REQUIRE_EXISTING_DATABASE='auto', INBOXBRIDGE_POSTGRES18_AUTOMATIC='1',
                       PATH=str(self.volume) + ':' + os.environ['PATH'])
            result = subprocess.run(['bash', '-c', 'source docker/postgres-healthcheck.sh; check_database "$1" "$2"',
                                     'test', self.volume, first], cwd=ROOT, env=env, capture_output=True, timeout=5)
            self.assertEqual(result.returncode == 0, ok, result.stderr)

        probe(ok=True)
        self.assertEqual(pending.read_text().strip(), '123')
        first.unlink()
        probe(ok=True)
        probe(identity='456')
        (self.volume / '16').touch()
        probe()
        (self.volume / '16').unlink()
        probe(ready='t', ok=True)
        self.assertFalse(pending.exists())
        first.touch()
        probe()  # A lingering /run file cannot reopen a completed bootstrap.

    def test_cutover_requires_explicit_external_volume_and_replaces_the_old_mount(self):
        (self.volume / '.env').touch()
        compose = ['docker', 'compose', '--project-directory', str(self.volume), '--env-file', '/dev/null',
                   '-f', str(ROOT / 'docker-compose.yml')]
        render = ['config', '--no-env-resolution', '--format', 'json']
        command = compose + ['-f', str(ROOT / 'docker/compose.postgres18.yaml')] + render
        env = dict(os.environ)
        env.pop('INBOXBRIDGE_POSTGRES18_VOLUME', None)
        env.pop('INBOXBRIDGE_REQUIRE_EXISTING_DATABASE', None)
        # The recovery override must keep the original 16 service and volume identity.
        base = json.loads(subprocess.check_output(compose + render, env=env))
        recovery = compose + ['-f', str(ROOT / 'docker/compose.postgres16.yaml')] + render
        original = json.loads(subprocess.check_output(recovery, env=env))['services']['postgres']
        self.assertEqual(original['environment']['INBOXBRIDGE_REQUIRE_EXISTING_DATABASE'], '1')
        self.assertIn('INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto', (ROOT / '.env.example').read_text().splitlines())
        backend = base['services']['inboxbridge']['environment']
        self.assertEqual(backend['QUARKUS_FLYWAY_CLEAN_DISABLED'], 'true')
        self.assertEqual(backend['QUARKUS_FLYWAY_CLEAN_AT_START'], 'false')
        self.assertEqual(backend['QUARKUS_HIBERNATE_ORM_SCHEMA_MANAGEMENT_STRATEGY'], 'validate')
        self.assertTrue(original['image'].startswith('postgres:16.'))
        for name in ('inboxbridge', 'inboxbridge-admin'):
            self.assertEqual(base['services'][name]['pull_policy'], 'build')
        self.assertEqual([(v['source'], v['target']) for v in original['volumes'] if v['type'] == 'volume'],
                         [('postgres_data', '/var/lib/postgresql/data')])
        self.assertEqual(base['services']['inboxbridge']['depends_on']['postgres']['condition'], 'service_healthy')
        self.assertIn('postgres-healthcheck.sh', original['healthcheck']['test'][-1])
        services = base['services']
        self.assertEqual(services['postgres']['environment']['INBOXBRIDGE_POSTGRES18_AUTOMATIC'], '1')
        self.assertEqual(services['postgres']['environment']['INBOXBRIDGE_REQUIRE_EXISTING_DATABASE'], '1')
        self.assertEqual(set(services), {'cert-init', 'inboxbridge', 'inboxbridge-admin', 'postgres'})
        self.assertEqual(set(services['postgres']['depends_on']), {'cert-init'})
        self.assertEqual(services['postgres']['image'], 'postgres:18.7')
        self.assertEqual(services['postgres']['depends_on']['cert-init']['condition'], 'service_completed_successfully')
        active = json.loads(subprocess.check_output(compose + ['--profile', 'migration'] + render, env=env))['services']
        self.assertEqual(set(active) - set(services), {'postgres-export', 'postgres-restore'})
        for worker in ('postgres-export', 'postgres-restore'):
            self.assertEqual(active[worker]['profiles'], ['migration'])
            self.assertEqual(active[worker]['network_mode'], 'none')
            self.assertTrue(any(v['target'] == '/var/lib/inboxbridge-state' and
                                v['source'].endswith('/certs/database-state') and not v.get('read_only')
                                for v in active[worker]['volumes']))
        legacy = {name: v for name, svc in active.items() for v in svc.get('volumes', [])
                  if v.get('source') == 'postgres_data'}
        self.assertEqual(set(legacy), {'postgres-export', 'postgres'})
        self.assertEqual(legacy['postgres']['target'], '/root/inboxbridge-pg16')
        self.assertEqual(legacy['postgres-export']['target'], '/original')
        for mount in legacy.values():
            self.assertTrue(mount['read_only'])
            self.assertTrue(mount['volume']['nocopy'])
        for name in ('postgres', 'postgres-restore'):
            self.assertEqual([v['source'] for v in active[name]['volumes'] if v['target'] == '/var/lib/postgresql'],
                             ['postgres18_data'])
        self.assertNotEqual(subprocess.run(command, env=env, capture_output=True).returncode, 0)
        env['INBOXBRIDGE_POSTGRES18_VOLUME'] = 'synthetic-verified-volume'
        config = json.loads(subprocess.check_output(command, env=env))
        pg = config['services']['postgres']
        self.assertFalse({'postgres-export', 'postgres-restore'} & config['services'].keys())
        for service in (original, pg):
            self.assertEqual(set(service['depends_on']), {'cert-init'})
            self.assertEqual(service['environment']['INBOXBRIDGE_POSTGRES18_AUTOMATIC'], '0')
            self.assertTrue(any(v['target'] == '/var/lib/inboxbridge-state' and
                                v['source'].endswith('/certs/database-state') for v in service['volumes']))
        self.assertEqual(pg['image'], 'postgres:18.7')
        self.assertEqual(pg['environment']['PGDATA'], '/var/lib/postgresql/18/docker')
        self.assertEqual([v['target'] for v in pg['volumes'] if v['type'] == 'volume'], ['/var/lib/postgresql'])
        self.assertTrue(config['volumes']['upgraded_postgres']['external'])
        self.assertEqual(config['volumes']['upgraded_postgres']['name'], 'synthetic-verified-volume')


if __name__ == '__main__':
    unittest.main()
