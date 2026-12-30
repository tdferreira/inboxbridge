# InboxBridge 0.8.7

## What changed

- The [upgrade command](SETUP.md#postgresql-16-to-18) checks for an interrupted
  PostgreSQL 16 primary. It can recover a private copy using PostgreSQL's own
  write-ahead log before moving the data to PostgreSQL 18.
- The original volume remains read-only. Another container using either volume,
  an unsupported layout or failed recovery blocks the upgrade.
- CI and release checks now simulate a forced stop, verify committed data
  after recovery and compare the original files before and after the upgrade.
- The admin UI and [project site](https://tdferreira.github.io/inboxbridge/)
  now support 28 locales. The site refreshes both Docker setup options
  automatically after a successful release. Each [local installer](CONTAINERS.md#local-quick-start)
  keeps the verified image pair for that release. Use it only for new installations.
