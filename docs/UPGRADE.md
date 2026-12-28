# Upgrading InboxBridge

**Keep your current PostgreSQL major version when updating InboxBridge.**
The default remains PostgreSQL 16. If you already migrated to 18, keep the
18 override and its selected volume. InboxBridge applies pending application
schema changes at startup. Moving from 16 to 18 requires separate downtime.

## Update an existing installation

1. Stop application writes and [back up the database and configuration](SETUP.md#back-up-and-recover-your-deployment).
   Test the restore on an isolated system. Preserve the original `.env`,
   encryption keys, `certs/`, Docker context, Compose project name and volumes.
   **Never run `docker compose down -v` during an upgrade.**
2. Download the release ZIP and its checksum into the original deployment
   directory. For the standard source deployment, make sure `release` matches
   the downloaded tag. Run these commands only after verifying your backup.

   ```sh
   release=vX.Y.Z
   sha256sum -c "inboxbridge-${release}.sha256" &&
     docker compose down &&
     unzip -o "inboxbridge-${release}.zip" &&
     docker compose up -d
   ```

   If the verified files are already installed, use
   `docker compose down && docker compose up -d`. For [prebuilt images](CONTAINERS.md#run-a-published-version),
   update both image references together and keep all existing Compose
   overrides, including any PostgreSQL 18 selection.

3. Check `docker compose ps`, sign in with an existing account and confirm
   the application version, mailboxes and recent imports. If the database
   check fails or the installation looks empty, **stop the stack** and
   [check the original storage](SETUP.md#upgrade-an-existing-installation).
   Do not reset the database or bypass its identity checks.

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
  9 November 2028, so you can schedule the move separately.

We chose 18 for testing because the database migration tool, Flyway, lists
support for it. [PostgreSQL 19 compatibility](DEPENDENCIES.md#postgresql-19-decision)
with the version of Flyway bundled in InboxBridge is still unverified.

## Optional PostgreSQL 16 to 18 migration

**Treat this migration as experimental until the release migration tests pass.**
Never change the image tag alone. PostgreSQL major versions can use
[different storage formats](https://www.postgresql.org/docs/18/upgrading.html).
First verify the application update on 16. Then follow the
[offline migration and rollback procedure](SETUP.md#postgresql-16-to-18)
for the bundled database. Rehearse on a copy before production use.
The helper reads the stopped original volume, restores into a separate volume
and verifies the copy before you select it. Keep the original and the backup.
Once the new database accepts writes, switching back can lose those changes.
