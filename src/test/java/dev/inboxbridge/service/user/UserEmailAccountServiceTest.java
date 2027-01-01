package dev.inboxbridge.service.user;

import dev.inboxbridge.service.mail.EnvSourceService;
import dev.inboxbridge.service.security.SecretEncryptionService;
import dev.inboxbridge.service.oauth.OAuthCredentialService;
import dev.inboxbridge.service.destination.*;
import dev.inboxbridge.service.mail.SourceDiagnosticsService;
import dev.inboxbridge.service.mail.SourceMailboxConfigurationChanged;
import dev.inboxbridge.service.mail.SourceTransportSecurityService;
import dev.inboxbridge.service.polling.PollingSettingsService;
import dev.inboxbridge.service.polling.SourcePollEventService;
import dev.inboxbridge.service.polling.SourcePollingSettingsService;
import dev.inboxbridge.service.polling.SourcePollingStateService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import java.lang.annotation.Annotation;

import org.junit.jupiter.api.Test;

import dev.inboxbridge.dto.AdminPollEventSummary;
import dev.inboxbridge.dto.EmailAccountConnectionTestResult;
import dev.inboxbridge.dto.SourceDiagnosticsView;
import dev.inboxbridge.dto.UpdateUserEmailAccountRequest;
import dev.inboxbridge.dto.UserEmailAccountView;
import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.ImapAppendDestinationTarget;
import dev.inboxbridge.domain.MailDestinationTarget;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourceFetchMode;
import dev.inboxbridge.persistence.AppUser;
import dev.inboxbridge.persistence.AppUserRepository;
import dev.inboxbridge.persistence.ImportedMessageRepository;
import dev.inboxbridge.persistence.UserEmailAccount;
import dev.inboxbridge.persistence.UserEmailAccountRepository;
import dev.inboxbridge.persistence.UserGmailConfig;
import dev.inboxbridge.persistence.UserGmailConfigRepository;
import dev.inboxbridge.service.mail.MailSourceClient;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.NotificationOptions;
import jakarta.enterprise.util.TypeLiteral;

class UserEmailAccountServiceTest {

    @Test
    void createRejectsDuplicateMailFetcherId() {
        UserEmailAccountService service = service();
        AppUser firstUser = user(1L);
        service.upsert(firstUser, request(null, "shared-id"));

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(user(2L), request(null, "shared-id")));

        assertEquals("Mail fetcher ID already exists", error.getMessage());
    }

    @Test
    void renameRejectsDuplicateMailFetcherId() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));
        service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-b",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Different#456",
                "",
                "INBOX",
                false,
                "Imported/Test"));

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(owner, request("fetcher-a", "fetcher-b")));

        assertEquals("Mail fetcher ID already exists", error.getMessage());
    }

    @Test
    void createRejectsDuplicatePasswordSourceMailboxForSameUser() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(owner, new UpdateUserEmailAccountRequest(
                        null,
                        "fetcher-b",
                        true,
                        "IMAP",
                        "IMAP.EXAMPLE.COM",
                        993,
                        true,
                        "PASSWORD",
                        "NONE",
                        "USER@example.com",
                        "Secret#123",
                        "",
                        "Archive",
                        false,
                        "Imported/Test")));

        assertEquals("A source mailbox with the same server and credentials already exists.", error.getMessage());
    }

    @Test
    void createAllowsSameSourceServerWhenPasswordDiffers() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-b",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Different#456",
                "",
                "Archive",
                false,
                "Imported/Test"));

        assertEquals("fetcher-b", view.emailAccountId());
    }

    @Test
    void upsertPersistsFolderLabelMappings() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX, Projects/2026",
                false,
                "POLLING",
                "Imported/Test",
                "INBOX=Imported/Inbox\nProjects/2026=Imported/Projects",
                false,
                "NONE",
                ""));

        UserEmailAccount stored = service.repository.findByEmailAccountId("fetcher-a").orElseThrow();
        assertEquals("INBOX=Imported/Inbox\nProjects/2026=Imported/Projects", stored.folderLabelMappings);
        assertEquals("INBOX=Imported/Inbox\nProjects/2026=Imported/Projects", view.folderLabelMappings());
    }

    @Test
    void upsertRejectsMalformedFolderLabelMappings() {
        UserEmailAccountService service = service();

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(user(1L), new UpdateUserEmailAccountRequest(
                        null,
                        "fetcher-a",
                        true,
                        "IMAP",
                        "imap.example.com",
                        993,
                        true,
                        "PASSWORD",
                        "NONE",
                        "user@example.com",
                        "Secret#123",
                        "",
                        "INBOX",
                        false,
                        "POLLING",
                        "Imported/Test",
                        "INBOX",
                        false,
                        "NONE",
                        "")));

        assertEquals("Folder label mappings must use folder=Gmail/Label entries.", error.getMessage());
    }

    @Test
    void createRejectsDuplicateOauthSourceMailboxForSameUser() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, oauthRequest("outlook-a"));

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(owner, new UpdateUserEmailAccountRequest(
                        null,
                        "outlook-b",
                        true,
                        "IMAP",
                        "outlook.office365.com",
                        993,
                        true,
                        "OAUTH2",
                        "MICROSOFT",
                        "user@example.com",
                        "",
                        "refresh-token",
                        "Archive",
                        false,
                        "Imported/Test")));

        assertEquals("A source mailbox with the same server and credentials already exists.", error.getMessage());
    }

    @Test
    void createAllowsSameOauthMailboxForDifferentUsers() {
        UserEmailAccountService service = service();
        service.upsert(user(1L), oauthRequest("outlook-a"));

        UserEmailAccountView view = service.upsert(user(2L), oauthRequest("outlook-b"));

        assertEquals("outlook-b", view.emailAccountId());
    }

    @Test
    void listUsesStoredMicrosoftCredentialWhenBridgeRowHasNoRefreshToken() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, oauthRequest("outlook-main"));
        service.oAuthCredentialService = new FakeOAuthCredentialService(
                new OAuthCredentialService.StoredOAuthCredential(
                        OAuthCredentialService.MICROSOFT_PROVIDER,
                        dev.inboxbridge.service.oauth.SourceGrant.subject(service.repository.findByEmailAccountId("outlook-main").orElseThrow()),
                        "refresh-token",
                        "access-token",
                        Instant.parse("2026-03-27T09:28:30Z"),
                        "scope",
                        "Bearer",
                        Instant.parse("2026-03-27T09:28:30Z")));

        UserEmailAccount emailAccount = service.repository.findByEmailAccountId("outlook-main").orElseThrow();
        emailAccount.oauthRefreshTokenCiphertext = null;
        emailAccount.oauthRefreshTokenNonce = null;

        UserEmailAccountView view = service.listForUser(owner.id).getFirst();

        assertTrue(view.oauthRefreshTokenConfigured());
        assertEquals("DATABASE", view.tokenStorageMode());
        assertEquals("refresh-token", service.decryptRefreshToken(emailAccount));
        assertNotNull(view.diagnostics());
    }

    @Test
    void listHidesStaleMissingRefreshTokenErrorWhenNewerCredentialExists() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, oauthRequest("outlook-main"));
        service.oAuthCredentialService = new FakeOAuthCredentialService(
                new OAuthCredentialService.StoredOAuthCredential(
                        OAuthCredentialService.MICROSOFT_PROVIDER,
                        dev.inboxbridge.service.oauth.SourceGrant.subject(service.repository.findByEmailAccountId("outlook-main").orElseThrow()),
                        "refresh-token",
                        "access-token",
                        Instant.parse("2026-03-27T09:28:30Z"),
                        "scope",
                        "Bearer",
                        Instant.parse("2026-03-27T09:28:30Z")));
        service.sourcePollEventService = new StaticSourcePollEventService(
                new AdminPollEventSummary(
                        "outlook-main",
                        "scheduler",
                        "ERROR",
                        Instant.parse("2026-03-26T17:45:00Z"),
                        Instant.parse("2026-03-26T17:45:07Z"),
                        0,
                        0,
                        0L,
                        0,
                        0,
                        null,
                        null,
                        "Source outlook-main failed: Source outlook-main is configured for OAuth2 but has no refresh token",
                        null, null, null, null, null, null, null, null, null));

        UserEmailAccountView view = service.listForUser(owner.id).getFirst();

        assertEquals(null, view.lastEvent());
    }

    @Test
    void listReplacesStaleGmail401ErrorAfterLinkedAccountWasCleared() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "gmail-source"));
        service.userGmailConfigRepository = new FakeUserGmailConfigRepository(
                gmailConfig(owner.id, Instant.parse("2026-03-28T08:00:00Z"), false));
        service.sourcePollEventService = new StaticSourcePollEventService(
                new AdminPollEventSummary(
                        "gmail-source",
                        "scheduler",
                        "ERROR",
                        Instant.parse("2026-03-28T07:00:00Z"),
                        Instant.parse("2026-03-28T07:00:05Z"),
                        0,
                        0,
                        0L,
                        0,
                        0,
                        null,
                        null,
                        "Source gmail-source failed: Failed to list Gmail labels: 401 - {\"error\":{\"message\":\"Invalid authentication credentials\"}}",
                        null, null, null, null, null, null, null, null, null));
        service.sourcePollingStateService = new StaticSourcePollingStateService(
                new dev.inboxbridge.dto.SourcePollingStateView(
                        Instant.parse("2026-03-28T08:30:00Z"),
                        Instant.parse("2026-03-28T08:30:00Z"),
                        1,
                        "Source gmail-source failed: Failed to list Gmail labels: 401 - {\"error\":{\"message\":\"Invalid authentication credentials\"}}",
                        Instant.parse("2026-03-28T07:00:05Z"),
                        null));

        UserEmailAccountView view = service.listForUser(owner.id).getFirst();

        assertNotNull(view.lastEvent());
        assertEquals(
                "Source gmail-source failed: The linked Gmail account no longer grants InboxBridge access. The saved Gmail OAuth link was cleared. Reconnect it from My Destination Mailbox.",
                view.lastEvent().error());
        assertNotNull(view.pollingState());
        assertEquals(
                "Source gmail-source failed: The linked Gmail account no longer grants InboxBridge access. The saved Gmail OAuth link was cleared. Reconnect it from My Destination Mailbox.",
                view.pollingState().lastFailureReason());
    }

    @Test
    void listExposesSpamJunkMessageCountInLastEvent() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));
        service.sourcePollEventService = new StaticSourcePollEventService(
                new AdminPollEventSummary(
                        "fetcher-a",
                        "manual",
                        "SUCCESS",
                        Instant.parse("2026-03-28T10:00:00Z"),
                        Instant.parse("2026-03-28T10:00:05Z"),
                        12,
                        3,
                        2048L,
                        9,
                        6,
                        "admin",
                        "ADMINISTRATION",
                        null,
                        null, null, null, null, null, null, null, null, null));

        UserEmailAccountView view = service.listForUser(owner.id).getFirst();

        assertNotNull(view.lastEvent());
        assertEquals(6, view.lastEvent().spamJunkMessageCount());
    }

    @Test
    void testConnectionUsesStoredPasswordWhenEditingWithoutReenteringIt() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));

        EmailAccountConnectionTestResult result = service.testConnection(owner, request("fetcher-a", "fetcher-a"));

        assertTrue(result.success());
        assertEquals("IMAP", result.protocol());
        assertTrue(result.authenticated());
        assertTrue(result.folderAccessible());
        assertEquals(Boolean.FALSE, result.sampleMessageAvailable());
        assertEquals("Secret#123", ((FakeMailSourceClient) service.mailSourceClient).lastBridge.password());
    }

    @Test
    void upsertRejectsNonTlsSourceConnections() {
        UserEmailAccountService service = service();
        ((FakeSourceTransportSecurityService) service.sourceTransportSecurityService).supportedTlsPort = 993;

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(user(1L), new UpdateUserEmailAccountRequest(
                        null,
                        "fetcher-a",
                        true,
                        "IMAP",
                        "imap.example.com",
                        143,
                        false,
                        "PASSWORD",
                        "NONE",
                        "user@example.com",
                        "Secret#123",
                        "",
                        "INBOX",
                        false,
                        "Imported/Test")));

        assertEquals(
                "This source mail server supports TLS on port 993 for IMAP. Enable TLS instead of saving an unsafe plain-text connection.",
                error.getMessage());
    }

    @Test
    void upsertRejectsNonTlsSourceConnectionsWhenStartTlsIsAvailableOnSamePort() {
        UserEmailAccountService service = service();
        ((FakeSourceTransportSecurityService) service.sourceTransportSecurityService).supportedTlsPort = 143;

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(user(1L), new UpdateUserEmailAccountRequest(
                        null,
                        "fetcher-a",
                        true,
                        "IMAP",
                        "imap.example.com",
                        143,
                        false,
                        "PASSWORD",
                        "NONE",
                        "user@example.com",
                        "Secret#123",
                        "",
                        "INBOX",
                        false,
                        "Imported/Test")));

        assertEquals(
                "This source mail server supports TLS on port 143 for IMAP. Enable TLS instead of saving an unsafe plain-text connection.",
                error.getMessage());
    }

    @Test
    void upsertAllowsNonTlsSourceConnectionsWhenNoSecureEndpointIsAvailable() {
        UserEmailAccountService service = service();

        UserEmailAccountView view = service.upsert(user(1L), new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                143,
                false,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test"));

        assertEquals("fetcher-a", view.emailAccountId());
        assertFalse(service.repository.findByEmailAccountId("fetcher-a").orElseThrow().tls);
    }

    @Test
    void testConnectionAutoUpgradesToTlsWhenSecureEndpointExists() {
        UserEmailAccountService service = service();
        ((FakeSourceTransportSecurityService) service.sourceTransportSecurityService).supportedTlsPort = 993;

        EmailAccountConnectionTestResult result = service.testConnection(user(1L), new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                143,
                false,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test"));

        assertTrue(result.tls());
        assertEquals(993, result.port());
        assertEquals(Boolean.TRUE, result.tlsAvailable());
        assertEquals(Boolean.TRUE, result.tlsRecommended());
        assertEquals(993, result.recommendedTlsPort());
        assertEquals(993, ((FakeMailSourceClient) service.mailSourceClient).lastBridge.port());
        assertTrue(((FakeMailSourceClient) service.mailSourceClient).lastBridge.tls());
    }

    @Test
    void listFoldersUsesTlsUpgradeWhenSecureEndpointExists() {
        UserEmailAccountService service = service();
        ((FakeSourceTransportSecurityService) service.sourceTransportSecurityService).supportedTlsPort = 993;

        service.listFolders(user(1L), new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                143,
                false,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test"));

        assertEquals(993, ((FakeMailSourceClient) service.mailSourceClient).lastBridge.port());
        assertTrue(((FakeMailSourceClient) service.mailSourceClient).lastBridge.tls());
    }

    @Test
    void testConnectionReportsTlsAvailabilityWhenTlsIsAlreadyEnabled() {
        UserEmailAccountService service = service();
        ((FakeSourceTransportSecurityService) service.sourceTransportSecurityService).supportedTlsPort = 993;

        EmailAccountConnectionTestResult result = service.testConnection(user(1L), new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test"));

        assertTrue(result.tls());
        assertEquals(Boolean.TRUE, result.tlsAvailable());
        assertEquals(Boolean.TRUE, result.tlsRecommended());
        assertEquals(993, result.recommendedTlsPort());
        assertEquals(993, ((FakeMailSourceClient) service.mailSourceClient).lastBridge.port());
        assertTrue(((FakeMailSourceClient) service.mailSourceClient).lastBridge.tls());
    }

    @Test
    void listFoldersUsesStoredPasswordWhenEditingWithoutReenteringIt() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));

        var response = service.listFolders(owner, request("fetcher-a", "fetcher-a"));

        assertEquals(List.of("INBOX", "Archive"), response.folders());
        assertEquals("Secret#123", ((FakeMailSourceClient) service.mailSourceClient).lastBridge.password());
    }

    @Test
    void upsertForcesOutlookHostsToMicrosoftOAuth() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "outlook-main",
                true,
                "IMAP",
                "outlook.office365.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "refresh-token",
                "INBOX",
                false,
                "Imported/Test"));

        UserEmailAccount stored = service.repository.findByEmailAccountId("outlook-main").orElseThrow();
        assertEquals(InboxBridgeConfig.AuthMethod.OAUTH2, stored.authMethod);
        assertEquals(InboxBridgeConfig.OAuthProvider.MICROSOFT, stored.oauthProvider);
        assertTrue(stored.enabled);
        assertFalse(stored.enableAfterOauthConnect);
    }

    @Test
    void oauthUpsertWithoutRefreshTokenStoresDisabledUntilOauthCompletes() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "google-source",
                true,
                "IMAP",
                "imap.gmail.com",
                993,
                true,
                "OAUTH2",
                "GOOGLE",
                "user@example.com",
                "",
                "",
                "INBOX",
                false,
                "Imported/Test"));

        UserEmailAccount stored = service.repository.findByEmailAccountId("google-source").orElseThrow();
        assertFalse(stored.enabled);
        assertTrue(stored.enableAfterOauthConnect);
        assertFalse(view.enabled());
    }

    @Test
    void successfulOauthCompletionEnablesPendingOauthSource() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "google-source",
                true,
                "IMAP",
                "imap.gmail.com",
                993,
                true,
                "OAUTH2",
                "GOOGLE",
                "user@example.com",
                "",
                "",
                "INBOX",
                false,
                "Imported/Test"));
        service.oAuthCredentialService = new FakeOAuthCredentialService(
                null,
                new OAuthCredentialService.StoredOAuthCredential(
                        OAuthCredentialService.GOOGLE_PROVIDER,
                        dev.inboxbridge.service.oauth.SourceGrant.subject(service.repository.findByEmailAccountId("google-source").orElseThrow()),
                        "refresh-token",
                        "access-token",
                        Instant.parse("2026-03-27T09:28:30Z"),
                        "scope",
                        "Bearer",
                        Instant.parse("2026-03-27T09:28:30Z")));

        boolean enabled = service.enableAfterSuccessfulOauthConnection("google-source");

        UserEmailAccount stored = service.repository.findByEmailAccountId("google-source").orElseThrow();
        assertTrue(enabled);
        assertTrue(stored.enabled);
        assertFalse(stored.enableAfterOauthConnect);
    }

    @Test
    void failedOauthValidationLeavesPendingOauthSourceDisabled() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);
        service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "google-source",
                true,
                "IMAP",
                "imap.gmail.com",
                993,
                true,
                "OAUTH2",
                "GOOGLE",
                "user@example.com",
                "",
                "",
                "INBOX",
                false,
                "Imported/Test"));
        service.oAuthCredentialService = new FakeOAuthCredentialService(
                null,
                new OAuthCredentialService.StoredOAuthCredential(
                        OAuthCredentialService.GOOGLE_PROVIDER,
                        dev.inboxbridge.service.oauth.SourceGrant.subject(service.repository.findByEmailAccountId("google-source").orElseThrow()),
                        "refresh-token",
                        "access-token",
                        Instant.parse("2026-03-27T09:28:30Z"),
                        "scope",
                        "Bearer",
                        Instant.parse("2026-03-27T09:28:30Z")));
        ((FakeMailSourceClient) service.mailSourceClient).nextTestConnectionResult = new EmailAccountConnectionTestResult(
                false,
                "Authentication failed",
                "IMAP",
                "imap.gmail.com",
                993,
                true,
                "OAUTH2",
                "GOOGLE",
                false,
                "INBOX",
                false,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                null);

        boolean enabled = service.enableAfterSuccessfulOauthConnection("google-source");

        UserEmailAccount stored = service.repository.findByEmailAccountId("google-source").orElseThrow();
        assertFalse(enabled);
        assertFalse(stored.enabled);
        assertTrue(stored.enableAfterOauthConnect);
    }

    @Test
    void previewRejectsOutlookPasswordFlowWithoutOAuthToken() {
        UserEmailAccountService service = service();

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.preview(user(1L), new UpdateUserEmailAccountRequest(
                        null,
                        "outlook-main",
                        true,
                        "IMAP",
                        "outlook.office365.com",
                        993,
                        true,
                        "PASSWORD",
                        "NONE",
                        "user@example.com",
                        "Secret#123",
                        "",
                        "INBOX",
                        false,
                        "Imported/Test")));

        assertEquals("OAuth refresh token is required or connect provider OAuth first", error.getMessage());
    }

    @Test
    void upsertRejectsSourceMailboxThatMatchesCurrentDestination() {
        UserEmailAccountService service = service();
        service.mailboxConflictService = new MailboxConflictService() {
            @Override
            public boolean conflictsWithCurrentDestination(Long userId, RuntimeEmailAccount source) {
                return true;
            }
        };

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.upsert(user(1L), request(null, "fetcher-a")));

        assertEquals(MailboxConflictService.SOURCE_DESTINATION_CONFLICT_MESSAGE, error.getMessage());
    }

    @Test
    void upsertPersistsConfiguredPostPollActions() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test",
                true,
                "MOVE",
                "Archive"));

        UserEmailAccount stored = service.repository.findByEmailAccountId("fetcher-a").orElseThrow();
        assertTrue(stored.markReadAfterPoll);
        assertEquals(dev.inboxbridge.domain.SourcePostPollAction.MOVE, stored.postPollAction);
        assertEquals("Archive", stored.postPollTargetFolder);
        assertTrue(view.markReadAfterPoll());
        assertEquals("MOVE", view.postPollAction());
        assertEquals("Archive", view.postPollTargetFolder());
    }

    @Test
    void upsertPersistsForwardedPostPollAction() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test",
                false,
                "FORWARDED",
                ""));

        UserEmailAccount stored = service.repository.findByEmailAccountId("fetcher-a").orElseThrow();
        assertEquals(dev.inboxbridge.domain.SourcePostPollAction.FORWARDED, stored.postPollAction);
        assertEquals("FORWARDED", view.postPollAction());
    }

    @Test
    void upsertPersistsIdleFetchModeForImapAccounts() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "IDLE",
                "Imported/Test"));

        UserEmailAccount stored = service.repository.findByEmailAccountId("fetcher-a").orElseThrow();
        assertEquals(SourceFetchMode.IDLE, stored.fetchMode);
        assertEquals("IDLE", view.fetchMode());
    }

    @Test
    void upsertForcesPollingFetchModeForPop3Accounts() {
        UserEmailAccountService service = service();
        AppUser owner = user(1L);

        UserEmailAccountView view = service.upsert(owner, new UpdateUserEmailAccountRequest(
                null,
                "fetcher-a",
                true,
                "POP3",
                "pop.example.com",
                995,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "IDLE",
                "Imported/Test"));

        UserEmailAccount stored = service.repository.findByEmailAccountId("fetcher-a").orElseThrow();
        assertEquals(SourceFetchMode.POLLING, stored.fetchMode);
        assertEquals("POLLING", view.fetchMode());
    }

    @Test
    void previewRejectsPostPollActionsForPop3Accounts() {
        UserEmailAccountService service = service();

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> service.preview(user(1L), new UpdateUserEmailAccountRequest(
                        null,
                        "fetcher-a",
                        true,
                        "POP3",
                        "pop.example.com",
                        995,
                        true,
                        "PASSWORD",
                        "NONE",
                        "user@example.com",
                        "Secret#123",
                        "",
                        "INBOX",
                        false,
                        "Imported/Test",
                        true,
                        "DELETE",
                        "")));

        assertEquals("Source-side message actions are only supported for IMAP accounts", error.getMessage());
    }

    @Test
    void upsertFiresSourceMailboxConfigurationChangedEvent() {
        UserEmailAccountService service = service();
        FakeSourceMailboxConfigurationChangedEvent event = (FakeSourceMailboxConfigurationChangedEvent) service.sourceMailboxConfigurationChangedEvent;

        service.upsert(user(1L), request(null, "fetcher-a"));

        assertEquals(1, event.events.size());
        assertEquals("fetcher-a", event.events.getFirst().sourceId());
    }

    @Test
    void deleteFiresSourceMailboxConfigurationChangedEvent() {
        UserEmailAccountService service = service();
        FakeSourceMailboxConfigurationChangedEvent event = (FakeSourceMailboxConfigurationChangedEvent) service.sourceMailboxConfigurationChangedEvent;
        AppUser owner = user(1L);
        service.upsert(owner, request(null, "fetcher-a"));
        event.events.clear();

        service.delete(owner, "fetcher-a");

        assertEquals(1, event.events.size());
        assertEquals("fetcher-a", event.events.getFirst().sourceId());
    }

    @Test
    void previewsRejectForeignSystemAndReservedIdsBeforeConnecting() {
        var service = service();
        service.upsert(user(1L), oauthRequest("private-source"));
        for (String id : List.of("private-source", "destination-microsoft:1")) {
            assertThrows(IllegalArgumentException.class, () -> service.testConnection(user(2L), oauthRequest(id)));
            assertThrows(IllegalArgumentException.class, () -> service.listFolders(user(2L), oauthRequest(id)));
        }
        assertThrows(IllegalArgumentException.class, () -> service.upsert(user(2L), oauthRequest("destination-microsoft:1")));
        var system = org.mockito.Mockito.mock(InboxBridgeConfig.Source.class);
        org.mockito.Mockito.when(system.id()).thenReturn("system-mail");
        service.envSourceService = org.mockito.Mockito.mock(EnvSourceService.class);
        org.mockito.Mockito.when(service.envSourceService.configuredSources())
                .thenReturn(List.of(new EnvSourceService.IndexedSource(0, system)));
        assertThrows(IllegalArgumentException.class, () -> service.preview(user(1L), request(null, "system-mail")));
    }

    @Test
    void reusedIdHasNoRunHistoryButKeepsDestinationCheckpoints() {
        var service = service();
        var state = new dev.inboxbridge.persistence.SourcePollingState();
        state.sourceId = "shared-id";
        state.consecutiveFailures = 4;
        state.lastFailureReason = "old error";
        state.cooldownUntil = state.nextPollAt = state.lastFailureAt = state.lastSuccessAt = Instant.now();
        state.popLastSeenUidl = "old-uidl";
        state.popCheckpointDestinationKey = "old-destination";
        service.states = org.mockito.Mockito.mock(dev.inboxbridge.persistence.SourcePollingStateRepository.class);
        org.mockito.Mockito.when(service.states.findBySourceId(state.sourceId)).thenReturn(Optional.of(state));
        service.events = org.mockito.Mockito.mock(dev.inboxbridge.persistence.SourcePollEventRepository.class);
        service.overrides = org.mockito.Mockito.mock(dev.inboxbridge.persistence.SourcePollingSettingRepository.class);
        service.upsert(user(2L), oauthRequest(state.sourceId));
        assertEquals(0, state.consecutiveFailures);
        assertTrue(state.cooldownUntil == null && state.nextPollAt == null && state.lastFailureAt == null
                && state.lastSuccessAt == null && state.lastFailureReason == null);
        assertEquals("old-uidl", state.popLastSeenUidl);
        assertEquals("old-destination", state.popCheckpointDestinationKey);
        org.mockito.Mockito.verify(service.events).deleteBySourceIds(List.of(state.sourceId));
        org.mockito.Mockito.verify(service.overrides).deleteBySourceIds(List.of(state.sourceId));
    }

    @Test
    void deletedSourceCannotLendEitherProviderGrantToTheNextOwner() {
        for (String provider : List.of("MICROSOFT", "GOOGLE")) {
            var service = service();
            var credentials = org.mockito.Mockito.mock(OAuthCredentialService.class);
            service.oAuthCredentialService = credentials;
            org.mockito.Mockito.when(credentials.secureStorageConfigured()).thenReturn(true);
            var request = new UpdateUserEmailAccountRequest(null, "shared-id", true, "IMAP",
                    provider.equals("GOOGLE") ? "imap.gmail.com" : "outlook.office365.com",
                    993, true, "OAUTH2", provider, "owner@example.test", "", "", "INBOX", false, "");
            service.upsert(user(1L), request);
            var first = service.repository.findByEmailAccountId("shared-id").orElseThrow();
            var subject = dev.inboxbridge.service.oauth.SourceGrant.subject(first);
            var old = new OAuthCredentialService.StoredOAuthCredential(provider, subject, "synthetic-refresh",
                    "synthetic-access", Instant.MAX, "scope", "Bearer", Instant.EPOCH);
            org.mockito.Mockito.when(credentials.findGoogleCredential(subject)).thenReturn(Optional.of(old));
            org.mockito.Mockito.when(credentials.findMicrosoftCredential(subject)).thenReturn(Optional.of(old));
            assertEquals("synthetic-refresh", service.decryptRefreshToken(first));
            service.delete(user(1L), "shared-id");
            org.mockito.Mockito.verify(credentials).deleteGoogleCredential(subject);
            org.mockito.Mockito.verify(credentials).deleteMicrosoftCredential(subject);
            var view = service.upsert(user(2L), request);
            assertFalse(view.enabled());
            assertFalse(view.oauthRefreshTokenConfigured());
            var second = service.repository.findByEmailAccountId("shared-id").orElseThrow();
            assertFalse(subject.equals(dev.inboxbridge.service.oauth.SourceGrant.subject(second)));
            assertEquals("", service.decryptRefreshToken(second));
        }
    }

    @Test
    void renameKeepsGrantButStaleRuntimeCannotUseIt() {
        var service = service();
        var owner = user(1L);
        service.upsert(owner, oauthRequest("old"));
        var before = service.repository.findByEmailAccountId("old").orElseThrow();
        var snapshot = service.preview(owner, new UpdateUserEmailAccountRequest("old", "old", true,
                "IMAP", "outlook.office365.com", 993, true, "OAUTH2", "MICROSOFT", "user@example.com",
                "", "", "INBOX", false, ""));
        assertEquals(before, service.checkedSource(snapshot));
        String key = dev.inboxbridge.service.oauth.SourceGrant.subject(before);
        var edit = new UpdateUserEmailAccountRequest("old", "new", true, "IMAP", "outlook.office365.com",
                993, true, "OAUTH2", "MICROSOFT", "user@example.com", "", "", "INBOX", false, "");
        service.upsert(owner, edit);
        var after = service.repository.findByEmailAccountId("new").orElseThrow();
        assertEquals(key, dev.inboxbridge.service.oauth.SourceGrant.subject(after));
        assertEquals("refresh-token", service.decryptRefreshToken(after));
        assertThrows(IllegalArgumentException.class, () -> service.preview(owner, edit));
        assertThrows(IllegalArgumentException.class, () -> service.checkedSource(snapshot));
    }

    private UserEmailAccountService service() {
        UserEmailAccountService service = new UserEmailAccountService();
        service.repository = new InMemoryUserEmailAccountRepository();
        service.userGmailConfigRepository = new FakeUserGmailConfigRepository(null);
        service.secretEncryptionService = new FakeSecretEncryptionService();
        service.sourcePollEventService = new NoopSourcePollEventService();
        service.importedMessageRepository = new EmptyImportedMessageRepository();
        service.userPollingSettingsService = new FakeUserPollingSettingsService();
        service.sourcePollingSettingsService = new FakeSourcePollingSettingsService();
        service.sourcePollingStateService = new NoopSourcePollingStateService();
        service.oAuthCredentialService = new FakeOAuthCredentialService(null);
        service.envSourceService = new FakeEnvSourceService();
        service.mailSourceClient = new FakeMailSourceClient();
        service.sourceTransportSecurityService = new FakeSourceTransportSecurityService();
        service.sourceMailboxConfigurationChangedEvent = new FakeSourceMailboxConfigurationChangedEvent();
        service.appUserRepository = new FakeAppUserRepository();
        service.userMailDestinationConfigService = new FakeUserMailDestinationConfigService();
        service.sourceDiagnosticsService = new FakeSourceDiagnosticsService();
        service.mailboxConflictService = new MailboxConflictService() {
            @Override
            public boolean conflictsWithCurrentDestination(Long userId, RuntimeEmailAccount source) {
                return false;
            }
        };
        return service;
    }

    private AppUser user(Long id) {
        AppUser user = new AppUser();
        user.id = id;
        user.username = "user-" + id;
        return user;
    }

    private UpdateUserEmailAccountRequest request(String originalEmailAccountId, String emailAccountId) {
        return new UpdateUserEmailAccountRequest(
                originalEmailAccountId,
                emailAccountId,
                true,
                "IMAP",
                "imap.example.com",
                993,
                true,
                "PASSWORD",
                "NONE",
                "user@example.com",
                "Secret#123",
                "",
                "INBOX",
                false,
                "Imported/Test");
    }

    private UpdateUserEmailAccountRequest oauthRequest(String emailAccountId) {
        return new UpdateUserEmailAccountRequest(
                null,
                emailAccountId,
                true,
                "IMAP",
                "outlook.office365.com",
                993,
                true,
                "OAUTH2",
                "MICROSOFT",
                "user@example.com",
                "",
                "refresh-token",
                "INBOX",
                false,
                "Imported/Test");
    }

    private static final class FakeSecretEncryptionService extends SecretEncryptionService {
        private FakeSecretEncryptionService() {
            setTokenEncryptionKey(Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes()));
            setTokenEncryptionKeyId("v1");
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public String keyVersion() {
            return "v1";
        }

        @Override
        public EncryptedValue encrypt(String value, String context) {
            return new EncryptedValue("cipher:" + value, "nonce");
        }

        @Override
        public String decrypt(String ciphertextBase64, String nonceBase64, String keyVersion, String context) {
            return ciphertextBase64.replaceFirst("^cipher:", "");
        }
    }

    private static final class InMemoryUserEmailAccountRepository extends UserEmailAccountRepository {
        private final List<UserEmailAccount> emailAccounts = new ArrayList<>();
        private long sequence = 1L;

        @Override
        public Optional<UserEmailAccount> findByEmailAccountId(String emailAccountId) {
            return emailAccounts.stream().filter(emailAccount -> emailAccount.emailAccountId.equals(emailAccountId)).findFirst();
        }

        @Override
        public List<UserEmailAccount> listByUserId(Long userId) {
            return emailAccounts.stream()
                    .filter(emailAccount -> emailAccount.userId.equals(userId))
                    .sorted((left, right) -> left.emailAccountId.compareTo(right.emailAccountId))
                    .toList();
        }

        @Override
        public void persist(UserEmailAccount emailAccount) {
            if (emailAccount.id == null) {
                emailAccount.id = sequence++;
                if (emailAccount.createdAt == null) {
                    emailAccount.createdAt = Instant.now();
                }
                emailAccounts.add(emailAccount);
            }
            if (emailAccount.updatedAt == null) {
                emailAccount.updatedAt = Instant.now();
            }
        }

        @Override
        public void delete(UserEmailAccount entity) {
            emailAccounts.remove(entity);
        }
    }

    private static final class NoopSourcePollEventService extends SourcePollEventService {
        @Override
        public Optional<AdminPollEventSummary> latestForSource(String sourceId) {
            return Optional.empty();
        }
    }

    private static final class EmptyImportedMessageRepository extends ImportedMessageRepository {
        @Override
        public List<Object[]> summarizeBySource() {
            return List.of();
        }
    }

    private static final class StaticSourcePollEventService extends SourcePollEventService {
        private final AdminPollEventSummary event;

        private StaticSourcePollEventService(AdminPollEventSummary event) {
            this.event = event;
        }

        @Override
        public Optional<AdminPollEventSummary> latestForSource(String sourceId) {
            return Optional.ofNullable(event);
        }
    }

    private static final class FakeUserPollingSettingsService extends UserPollingSettingsService {
        @Override
        public PollingSettingsService.EffectivePollingSettings effectiveSettingsForUser(Long userId) {
            return new PollingSettingsService.EffectivePollingSettings(true, "5m", java.time.Duration.ofMinutes(5), 50);
        }
    }

    private static final class FakeSourcePollingSettingsService extends SourcePollingSettingsService {
        @Override
        public PollingSettingsService.EffectivePollingSettings effectiveSettingsFor(dev.inboxbridge.domain.RuntimeEmailAccount bridge) {
            return new PollingSettingsService.EffectivePollingSettings(true, "5m", java.time.Duration.ofMinutes(5), 50);
        }
    }

    private static final class NoopSourcePollingStateService extends SourcePollingStateService {
        @Override
        public Optional<dev.inboxbridge.dto.SourcePollingStateView> viewForSource(String sourceId) {
            return Optional.empty();
        }

        @Override
        public java.util.Map<String, dev.inboxbridge.dto.SourcePollingStateView> viewBySourceIds(List<String> sourceIds) {
            return java.util.Map.of();
        }
    }

    private static final class StaticSourcePollingStateService extends SourcePollingStateService {
        private final dev.inboxbridge.dto.SourcePollingStateView state;

        private StaticSourcePollingStateService(dev.inboxbridge.dto.SourcePollingStateView state) {
            this.state = state;
        }

        @Override
        public Optional<dev.inboxbridge.dto.SourcePollingStateView> viewForSource(String sourceId) {
            return Optional.ofNullable(state);
        }

        @Override
        public java.util.Map<String, dev.inboxbridge.dto.SourcePollingStateView> viewBySourceIds(List<String> sourceIds) {
            if (state == null || sourceIds.isEmpty()) {
                return java.util.Map.of();
            }
            return java.util.Map.of(sourceIds.getFirst(), state);
        }
    }

    private static final class FakeOAuthCredentialService extends OAuthCredentialService {
        private final StoredOAuthCredential microsoftCredential;
        private final StoredOAuthCredential googleCredential;

        private FakeOAuthCredentialService(StoredOAuthCredential credential) {
            this(credential, null);
        }

        private FakeOAuthCredentialService(StoredOAuthCredential microsoftCredential, StoredOAuthCredential googleCredential) {
            this.microsoftCredential = microsoftCredential;
            this.googleCredential = googleCredential;
        }

        @Override
        public boolean secureStorageConfigured() {
            return microsoftCredential != null || googleCredential != null;
        }

        @Override
        public Optional<StoredOAuthCredential> findMicrosoftCredential(String sourceId) {
            if (microsoftCredential == null || !microsoftCredential.subjectKey().equals(sourceId)) {
                return Optional.empty();
            }
            return Optional.of(microsoftCredential);
        }

        @Override
        public Optional<StoredOAuthCredential> findGoogleCredential(String subjectKey) {
            if (googleCredential == null || !googleCredential.subjectKey().equals(subjectKey)) {
                return Optional.empty();
            }
            return Optional.of(googleCredential);
        }
    }

    private static final class FakeEnvSourceService extends EnvSourceService {
        @Override
        public List<IndexedSource> configuredSources() {
            return List.of();
        }
    }

    private static final class FakeAppUserRepository extends AppUserRepository {
        @Override
        public Optional<AppUser> findByIdOptional(Long userId) {
            if (userId == null) {
                return Optional.empty();
            }
            AppUser user = new AppUser();
            user.id = userId;
            user.username = "user-" + userId;
            user.active = true;
            user.approved = true;
            return Optional.of(user);
        }
    }

    private static final class FakeUserMailDestinationConfigService extends UserMailDestinationConfigService {
        @Override
        public Optional<MailDestinationTarget> resolveForUser(Long userId, String username) {
            return Optional.of(new ImapAppendDestinationTarget(
                    "user-destination:" + userId,
                    userId,
                    username,
                    "OUTLOOK_IMAP",
                    "outlook.office365.com",
                    993,
                    true,
                    InboxBridgeConfig.AuthMethod.OAUTH2,
                    InboxBridgeConfig.OAuthProvider.MICROSOFT,
                    username + "@example.com",
                    "",
                    "INBOX"));
        }
    }

    private static final class FakeSourceDiagnosticsService extends SourceDiagnosticsService {
        @Override
        public java.util.Map<String, SourceDiagnosticsView> viewByRuntimeAccounts(List<RuntimeEmailAccount> accounts) {
            if (accounts == null || accounts.isEmpty()) {
                return java.util.Map.of();
            }
            return accounts.stream().collect(java.util.stream.Collectors.toMap(
                    RuntimeEmailAccount::id,
                    account -> new SourceDiagnosticsView(
                            "imap-append:demo",
                            null,
                            List.of(),
                            null,
                            null,
                            false,
                            false,
                            false,
                            List.of())));
        }
    }

    private static final class FakeUserGmailConfigRepository extends UserGmailConfigRepository {
        private final UserGmailConfig config;

        private FakeUserGmailConfigRepository(UserGmailConfig config) {
            this.config = config;
        }

        @Override
        public Optional<UserGmailConfig> findByUserId(Long userId) {
            if (config == null || !config.userId.equals(userId)) {
                return Optional.empty();
            }
            return Optional.of(config);
        }
    }

    private UserGmailConfig gmailConfig(Long userId, Instant updatedAt, boolean hasRefreshToken) {
        UserGmailConfig config = new UserGmailConfig();
        config.userId = userId;
        config.destinationUser = "me";
        config.redirectUri = "https://localhost:3000/api/google-oauth/callback";
        config.createMissingLabels = true;
        config.neverMarkSpam = false;
        config.processForCalendar = false;
        config.updatedAt = updatedAt;
        if (hasRefreshToken) {
            config.refreshTokenCiphertext = "cipher:refresh";
            config.refreshTokenNonce = "nonce";
        }
        return config;
    }

    private static final class FakeMailSourceClient extends MailSourceClient {
        private RuntimeEmailAccount lastBridge;
        private EmailAccountConnectionTestResult nextTestConnectionResult;

        @Override
        public dev.inboxbridge.dto.EmailAccountConnectionTestResult testConnection(RuntimeEmailAccount bridge) {
            this.lastBridge = bridge;
            if (nextTestConnectionResult != null) {
                return nextTestConnectionResult;
            }
            return new dev.inboxbridge.dto.EmailAccountConnectionTestResult(
                    true,
                    "Connection test succeeded.",
                    bridge.protocol().name(),
                    bridge.host(),
                    bridge.port(),
                    bridge.tls(),
                    bridge.authMethod().name(),
                    bridge.oauthProvider().name(),
                    true,
                    bridge.folder().orElse("INBOX"),
                    true,
                    bridge.unreadOnly(),
                    Boolean.TRUE,
                    bridge.unreadOnly() ? Boolean.TRUE : null,
                    0,
                    0,
                    Boolean.FALSE,
                    null,
                    null);
        }

        @Override
        public List<String> listFolders(RuntimeEmailAccount bridge) {
            this.lastBridge = bridge;
            return List.of("INBOX", "Archive");
        }
    }

    private static final class FakeSourceTransportSecurityService extends SourceTransportSecurityService {
        private Integer supportedTlsPort;

        @Override
        public Optional<Integer> detectImplicitTlsPort(InboxBridgeConfig.Protocol protocol, String host) {
            return Optional.ofNullable(supportedTlsPort);
        }
    }

    private static final class FakeSourceMailboxConfigurationChangedEvent implements Event<SourceMailboxConfigurationChanged> {
        private final List<SourceMailboxConfigurationChanged> events = new ArrayList<>();

        @Override
        public void fire(SourceMailboxConfigurationChanged event) {
            events.add(event);
        }

        @Override
        public <U extends SourceMailboxConfigurationChanged> Event<U> select(Class<U> subtype, Annotation... qualifiers) {
            @SuppressWarnings("unchecked")
            Event<U> self = (Event<U>) this;
            return self;
        }

        @Override
        public <U extends SourceMailboxConfigurationChanged> Event<U> select(TypeLiteral<U> subtype, Annotation... qualifiers) {
            @SuppressWarnings("unchecked")
            Event<U> self = (Event<U>) this;
            return self;
        }

        @Override
        public Event<SourceMailboxConfigurationChanged> select(Annotation... qualifiers) {
            return this;
        }

        @Override
        public <U extends SourceMailboxConfigurationChanged> CompletionStage<U> fireAsync(U event) {
            fire(event);
            return CompletableFuture.completedFuture(event);
        }

        @Override
        public <U extends SourceMailboxConfigurationChanged> CompletionStage<U> fireAsync(U event, NotificationOptions options) {
            fire(event);
            return CompletableFuture.completedFuture(event);
        }
    }
}
