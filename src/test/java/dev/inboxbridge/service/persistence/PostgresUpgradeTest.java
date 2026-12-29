package dev.inboxbridge.service.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.DriverManager;
import java.sql.SQLException;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Rehearse a logical upgrade using disposable databases and the project's actual migration history. */
@EnabledIfSystemProperty(named = "test.inboxbridge.postgres.image", matches = "postgres:(18[.]7|19[.]0)")
class PostgresUpgradeTest {

    private static final String INSERT = """
            insert into imported_message (source_account_id, source_message_key, raw_sha256,
                gmail_message_id, imported_at, destination_identity_key, content_sanitized)
            values ('synthetic-source', 'uid-42', repeat('a', 64), 'synthetic-id', now(), ?, true)
            returning id
            """;

    private static final int[] RELEASED_VERSIONS = {45, 48, 49, 57, 58, 62, 70, 72, 73, 75};

    private static String schemaFor(int version) {
        return version == 45 ? "public" : "released_" + version;
    }

    @Test
    void everyReleasedSchemaRetainsAccountsCredentialsAndImportsAcrossBothUpgradePaths() throws Exception {
        try (var network = Network.newNetwork();
                var source = database("postgres:16.16", network, "old-db");
                var target = database(System.getProperty("test.inboxbridge.postgres.image"), network, "new-db")) {
            source.start();
            try (var connection = DriverManager.getConnection(source.getJdbcUrl(), source.getUsername(), source.getPassword());
                    var sql = connection.createStatement()) {
                // Distinct Flyway versions from v0.1.0 through v0.8.5. Isolate
                // each starting point so every case upgrades directly to latest.
                for (int version : RELEASED_VERSIONS) {
                    String schema = schemaFor(version);
                    Flyway.configure().dataSource(source.getJdbcUrl(), source.getUsername(), source.getPassword())
                            .schemas(schema).target(Integer.toString(version)).load().migrate();
                    sql.execute("SET search_path TO " + schema);
                    sql.executeUpdate("""
                            insert into app_user (username, user_handle, password_hash, role,
                                must_change_password, active, created_at, updated_at)
                            values ('admin', 'legacy-handle', 'synthetic-hash', 'ADMIN', false, true, now(), now())
                            """);
                    sql.executeUpdate("""
                            insert into oauth_credential (provider, subject_key, key_version,
                                refresh_token_ciphertext, refresh_token_nonce, created_at, updated_at)
                            values ('fixture', 'subject', 'key-1', 'opaque', 'nonce', now(), now())
                            """);
                    String identity = version >= 52 ? ", destination_identity_key" : "";
                    String value = version >= 52 ? ", 'destination'" : "";
                    sql.executeUpdate("""
                            insert into imported_message (source_account_id, source_message_key, raw_sha256,
                                gmail_message_id, imported_at, destination_key%s)
                            values ('source', 'uid-1', repeat('a',64), 'message', now(), 'destination'%s)
                            """.formatted(identity, value));
                    // Pass the oldest populated schema to the Compose smoke test
                    // before migration. Only the CI rehearsal requests this file.
                    String fixture = System.getProperty("test.inboxbridge.legacyDump");
                    if (version == 45 && fixture != null) {
                        var dump = source.execInContainer("pg_dump", "-U", source.getUsername(), "-Fc",
                                "--exclude-table-data=public.oauth_credential",
                                "-f", "/tmp/released.dump", source.getDatabaseName());
                        assertEquals(0, dump.getExitCode(), dump.getStderr());
                        source.copyFileFromContainer("/tmp/released.dump", fixture);
                    }
                }
            }
            // Copy before running any pending application migrations. This is
            // the order used by a direct release-to-18 Compose upgrade.
            target.start();
            restoreCopy(source, target);
            verifyReleasedSchemas(source);
            verifyReleasedSchemas(target);
        }
    }

    private static void verifyReleasedSchemas(PostgreSQLContainer database) throws SQLException {
        try (var connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
                var sql = connection.createStatement()) {
            for (int version : RELEASED_VERSIONS) {
                String schema = schemaFor(version);
                sql.execute("SET search_path TO " + schema);
                var latest = Flyway.configure()
                        .dataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword())
                        .schemas(schema).load();
                latest.migrate();
                latest.validate();
                assertEquals(0, latest.migrate().migrationsExecuted);
                try (var rows = sql.executeQuery("""
                        select count(*) from app_user u cross join oauth_credential c cross join imported_message m
                        where u.username='admin' and u.user_handle='legacy-handle' and u.password_hash='synthetic-hash'
                          and c.subject_key='subject' and c.key_version='key-1'
                          and c.refresh_token_ciphertext='opaque' and c.refresh_token_nonce='nonce'
                          and m.source_message_key='uid-1' and m.destination_identity_key='destination'
                          and m.gmail_message_id='message' and not m.content_sanitized
                        """)) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1), "Upgrade from V" + version);
                }
            }
        }
    }

    @Test
    void restorePreservesHistorySequencesAndDestinationIsolation() throws Exception {
        String image = System.getProperty("test.inboxbridge.postgres.image");
        int expectedMajor = Integer.parseInt(image.substring("postgres:".length(), image.indexOf('.')));
        try (var network = Network.newNetwork();
                var source = database("postgres:16.16", network, "old-db");
                var target = database(image, network, "new-db")) {
            source.start();
            target.start();
            var before = migrations(source);
            before.migrate();
            long originalId = insert(source, "first");
            restoreCopy(source, target);
            var after = migrations(target);
            after.validate();
            assertEquals(before.info().applied().length, after.info().applied().length);
            assertEquals(0, after.migrate().migrationsExecuted);
            try (var connection = DriverManager.getConnection(target.getJdbcUrl(), target.getUsername(), target.getPassword());
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("select id, content_sanitized from imported_message")) {
                assertEquals(expectedMajor, connection.getMetaData().getDatabaseMajorVersion());
                assertTrue(rows.next());
                assertEquals(originalId, rows.getLong(1));
                assertTrue(rows.getBoolean(2));
            }
            assertTrue(insert(target, "second") > originalId);
            assertEquals("23505", assertThrows(SQLException.class, () -> insert(target, "first")).getSQLState());
        }
    }

    private static void restoreCopy(PostgreSQLContainer source, PostgreSQLContainer target) throws Exception {
        // Run the newer tools on the isolated network. The archive never leaves the container.
        var dump = target.execInContainer("pg_dump", "-h", "old-db", "-U", source.getUsername(),
                "-Fc", "-f", "/tmp/bridge.dump", source.getDatabaseName());
        assertEquals(0, dump.getExitCode(), dump.getStderr());
        var restore = target.execInContainer("pg_restore", "--exit-on-error", "--single-transaction",
                "-U", target.getUsername(), "-d", target.getDatabaseName(), "/tmp/bridge.dump");
        assertEquals(0, restore.getExitCode(), restore.getStderr());
    }

    private static PostgreSQLContainer database(String image, Network network, String alias) {
        return new PostgreSQLContainer(DockerImageName.parse(image))
                .withNetwork(network).withNetworkAliases(alias)
                .withDatabaseName("bridge_test").withUsername("inboxbridge").withPassword("inboxbridge")
                .withEnv("PGPASSWORD", "inboxbridge");
    }

    private static Flyway migrations(PostgreSQLContainer database) {
        return Flyway.configure().dataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword()).load();
    }

    private static long insert(PostgreSQLContainer database, String destination) throws SQLException {
        try (var connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
                var insert = connection.prepareStatement(INSERT)) {
            insert.setString(1, destination);
            try (var result = insert.executeQuery()) {
                assertTrue(result.next());
                return result.getLong(1);
            }
        }
    }
}
