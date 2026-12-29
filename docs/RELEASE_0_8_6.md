# InboxBridge 0.8.6

**Plan downtime before upgrading.** This release moves the bundled database
from PostgreSQL 16 to 18.7. On standard Compose installations, the first
startup copies and verifies the database on a separate volume. Back up the
database, keys and configuration together and test the restore before you
start. Follow the [PostgreSQL 18 upgrade guide](UPGRADE.md) and keep both
volumes. Never use `docker compose down -v` during an upgrade.

## What changed

- **Database connections.** The bundled server rejects plaintext TCP.
  The default JDBC connection verifies the certificate and hostname.
  Review any explicit `JDBC_URL` before restarting.
- **Hybrid TLS.** InboxBridge prefers `X25519MLKEM768` over TLS 1.3 when
  supported. Clients and mail providers can still negotiate secure classical
  TLS. The web app, InboxBridge Go and both browser extensions (Chromium
  and Firefox 0.2.2) [warn about classical key exchange](SETUP.md#tls-connection-warnings)
  when the HTTPS endpoint reports it. This warning covers the browser
  connection only. External HTTPS proxies must report their own result or
  remove the header.
- **Encrypted configuration exports.** New exports default to ML-KEM-768
  and AES-256-GCM. RSA clients must explicitly request `RSA-OAEP-SHA256`
  and use keys of at least 3072 bits for new exports. Existing RSA backups
  remain readable. The [offline recovery tool](SETUP.md#configuration-backups)
  now requires plain filenames in a private directory and rejects symlinks.
  A configuration export alone cannot restore the database or import history.
- **Runtime updates.** The [dependency refresh](DEPENDENCIES.md) includes
  Quarkus 3.40.2.1 LTS, Temurin 25.0.5.1+2, Node.js 26.15.1 LTS and Nginx
  1.31.11. The patched Java runtime replaces the temporary Base64 workaround.

## Migration testing

The [Compose rehearsal](https://github.com/tdferreira/inboxbridge/actions/runs/52412616343)
used synthetic data. It checked the original volume byte for byte, verified
accounts and imports after migration, and confirmed that new writes survived
a second restart. It also checked hybrid JDBC key exchange, rollback and
refusal to replay an old database if the verified target disappears.
