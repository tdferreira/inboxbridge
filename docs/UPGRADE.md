# Upgrading InboxBridge

**PostgreSQL 18 is now the default.** Standard Compose installations migrate
the bundled PostgreSQL 16 database automatically during startup. Schedule
downtime. Keep enough free space for a physical copy, dump, new database
and working files in addition to the original and a tested backup. The
first startup can take much longer than a restart.

This path covers the stock single-role database on the original named
volume. For custom roles, tablespaces, bind mounts, replicas or external
databases, arrange a separate migration before updating. If already using
an explicit PostgreSQL 18 volume, keep its override and volume selection.

## Update an existing installation

1. Stop polling and all writers, then [back up the database and configuration](SETUP.md#back-up-and-recover-your-deployment).
   Test the restore on an isolated system. Preserve the original `.env`,
   encryption keys, `certs/`, Docker context, Compose project name and volumes.
   **Never run `docker compose down -v` during an upgrade.**
2. Check any explicit `JDBC_URL` **before** starting the new version. It
   overrides the secure default. The bundled server rejects plaintext TCP
   even on loopback. Replace `sslmode=disable` or an old URL without
   certificate verification with the [documented JDBC URL](SETUP.md#minimum-local-bootstrap)
   using `sslmode=verify-full` and the matching CA and hostname. Keep your
   existing configuration and keys. Do not copy fresh-install defaults over them.
3. Download the release ZIP and its checksum into the original deployment
   directory. For the standard source deployment, make sure `release` matches
   the downloaded tag. Run these commands only after verifying your backup.

   ```sh
   release=vX.Y.Z
   sha256sum -c "inboxbridge-${release}.sha256" &&
     docker compose down --timeout 120 &&
     unzip -o "inboxbridge-${release}.zip" &&
     bash scripts/upgrade.sh
   ```

   If the files are already installed, run `bash scripts/upgrade.sh` in the
   original project directory. Keep any custom `COMPOSE_PROJECT_NAME` and
   `COMPOSE_FILE`. For [prebuilt images](CONTAINERS.md#run-a-published-version),
   update both image references and use `bash scripts/upgrade.sh --no-build`
   with the same overrides. Keep any explicit database volume selection.

   The script stops the project and checks Docker for other users of both
   migration volumes. If a stock PostgreSQL 16 primary stopped abruptly, it replays WAL
   on a private copy and checks the result before migration. Disable automated
   restarts and keep all other writers stopped until acceptance. Do not start
   another upgrade in parallel. Plain `docker compose down && docker compose up -d`
   still handles a clean shutdown. It cannot verify an interrupted volume
   across containers and will direct you to the script.

4. Check `docker compose ps -a`. Both `postgres-export` and `postgres-restore`
   should exit with code 0 and PostgreSQL should be healthy. Sign in with
   an existing account and confirm the application version, mailboxes
   and recent imports. If the database
   check fails or the installation looks empty, **stop the stack** and
   [check the original storage](SETUP.md#upgrade-an-existing-installation).
   Do not reset the database or bypass its identity checks. Verify encrypted
   credentials before resuming polling. Make a new backup after acceptance.

## Checking mail with a reused Message-ID

Thanks to [@CarlosRoberts](https://github.com/CarlosRoberts) for reporting
that older versions could skip a distinct message when its sender reused a
`Message-ID`. Upgrading keeps existing checkpoints, so a normal poll can
still miss a message skipped before the upgrade.

If you suspect a gap, compare the bodies and attachments in both mailboxes.
Keep the originals and disable automatic source cleanup during recovery.
For IMAP, pause polling and copy the missing original into a watched folder
so the server assigns a new UID. Mark the copy unread if you poll unread
mail only. Resume polling and verify delivery before restoring cleanup.
If the original is gone, check the source provider's recovery options or a
mailbox backup. The InboxBridge database stores import metadata and cannot
reconstruct message bodies.

## Why PostgreSQL 18?

- **Post-quantum cryptography (PQC) for database traffic.** PostgreSQL 18
  [supports multiple TLS key exchange groups](https://www.postgresql.org/docs/18/runtime-config-connection.html#GUC-SSL-GROUPS).
  InboxBridge configures it to prefer `X25519MLKEM768` over TLS 1.3. This
  combines classical X25519 with post-quantum ML-KEM-768 to reduce the risk
  that someone records encrypted database traffic today and decrypts it
  later with a powerful quantum computer. Clients without hybrid support
  can still use secure classical TLS. This change protects the connection
  between InboxBridge and PostgreSQL. It does not encrypt the database
  volume or change how browsers and mail providers negotiate TLS.
- **Longer support.** PostgreSQL [plans to support](https://www.postgresql.org/support/versioning/)
  version 18 through 14 November 2030. Version 16 remains supported through
  9 November 2028.

We chose 18 because the database migration tool, Flyway, lists
support for it. [PostgreSQL 19 compatibility](DEPENDENCIES.md#postgresql-19-decision)
with the version of Flyway bundled in InboxBridge is still unverified.

## How the migration protects your data

The export worker mounts `postgres_data` read-only and runs a temporary
copy with networking disabled. The restore worker checks table counts,
row digests, sequences and the database password verifier on a separate
`postgres18_data` volume before the application can start. The restore worker
records the verified cluster identity outside that volume before PostgreSQL
starts serving connections. Even if the volume disappears before its first
health check, startup stops instead of replaying the old database.
Keep **both** volumes and `certs/database-state/`.
A failed transfer, changed source or missing active target blocks startup.

Never change the image tag alone. PostgreSQL major versions can use
[different storage formats](https://www.postgresql.org/docs/18/upgrading.html).
See [verification, recovery and rollback](SETUP.md#postgresql-16-to-18).
Returning to the original after accepting writes on 18 can lose new data.
