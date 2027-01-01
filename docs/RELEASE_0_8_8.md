# InboxBridge 0.8.8

**Security update.** Upgrade promptly, especially on shared installations.
InboxBridge now checks that a Google or Microsoft source authorization belongs
to the saved account, its owner and the configured mail server. Source and
destination credentials are kept separate.

## Before resuming polling

1. Pause polling and back up the database, configuration and encryption keys
   before upgrading. Flyway migration V76 records pending imports and IMAP
   progress. Keep a tested backup of the previous schema for rollback.
2. Review each Google and Microsoft source account and its owner. Revoke
   obsolete grants at the provider, then [reconnect sources](OAUTH_SETUP.md#upgrading-existing-source-connections)
   that used credentials stored by source ID alone. Removing local credentials
   does not revoke access at the provider.
3. Check each source and destination with a test message before resuming
   scheduled imports. For a new Gmail destination, [configure the OAuth client](OAUTH_SETUP.md#gmail-destination-setup-on-a-new-installation)
   before starting consent.

## What changed

- Incomplete IMAP and POP3 imports stay pending across restarts. InboxBridge
  checks message identity and completeness before deleting a source message.
  Unreadable messages remain on the server. Messages over 32 MiB need separate handling.
- IMAP IDLE and scheduled polls share a cooldown after refused logins. The
  admin UI shows pending imports in all 28 supported languages.
- The Quick Setup Guide improves contrast and keyboard focus in dark themes.

Thanks to Michiel (@mickeybyte) for the private report and the mail recovery
and IMAP IDLE contributions.
