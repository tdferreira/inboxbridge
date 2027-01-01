package dev.inboxbridge.service.oauth;

import static org.junit.jupiter.api.Assertions.*;

import dev.inboxbridge.config.InboxBridgeConfig.OAuthProvider;
import dev.inboxbridge.config.InboxBridgeConfig.Protocol;
import dev.inboxbridge.persistence.UserEmailAccount;
import dev.inboxbridge.config.InboxBridgeConfig.AuthMethod;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.service.user.UserEmailAccountService;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class SourceGrantTest {
    @Test
    void workersRequireCurrentOwnerBeforeReadingEitherProvidersCredentials() {
        for (var provider : new OAuthProvider[]{OAuthProvider.GOOGLE, OAuthProvider.MICROSOFT}) {
            var saved = new UserEmailAccount();
            saved.id = 42L;
            saved.userId = 7L;
            saved.emailAccountId = "shared-id";
            saved.protocol = Protocol.IMAP;
            saved.authMethod = AuthMethod.OAUTH2;
            saved.host = provider == OAuthProvider.GOOGLE ? "imap.gmail.com" : "outlook.office365.com";
            saved.port = 993;
            saved.tls = true;
            saved.username = "test@example.test";
            saved.oauthProvider = provider;

            var source = new RuntimeEmailAccount(saved.emailAccountId, "USER", 7L, "owner", true, saved.protocol,
                    saved.host, 993, true, saved.authMethod, provider, saved.username, "", "stale-snapshot",
                    Optional.of("INBOX"), false, Optional.empty(), null);
            var users = mock(UserEmailAccountService.class);
            when(users.checkedSource(source)).thenAnswer(call -> {
                SourceGrant.requireOwner(source, saved);
                return saved;
            });
            when(users.decryptRefreshToken(saved)).thenReturn("");
            var app = mock(SystemOAuthAppSettingsService.class);
            when(app.microsoftClientId()).thenReturn("client");
            when(app.microsoftClientSecret()).thenReturn("synthetic");
            when(app.googleClientId()).thenReturn("client");
            when(app.googleClientSecret()).thenReturn("synthetic");
            when(app.googleRedirectUri()).thenReturn("https://example.test/callback");
            var credentials = mock(OAuthCredentialService.class);
            when(credentials.secureStorageConfigured()).thenReturn(true);
            var google = new GoogleOAuthService();
            google.userEmailAccountService = users;
            google.systemOAuthAppSettingsService = app;
            google.oAuthCredentialService = credentials;
            var microsoft = new MicrosoftOAuthService();
            microsoft.userEmailAccountService = users;
            microsoft.systemOAuthAppSettingsService = app;
            microsoft.oAuthCredentialService = credentials;
            java.util.function.Supplier<String> lookup = provider == OAuthProvider.GOOGLE
                    ? () -> google.getAccessToken(source) : () -> microsoft.getAccessToken(source);

            var subject = SourceGrant.subject(saved);
            var stored = new OAuthCredentialService.StoredOAuthCredential(provider.name(), subject,
                    "synthetic-refresh", "synthetic-access", Instant.MAX, "scope", "Bearer", Instant.EPOCH);
            when(credentials.findMicrosoftCredential(subject)).thenReturn(Optional.of(stored), Optional.empty());
            when(credentials.findGoogleCredential(subject)).thenReturn(Optional.of(stored), Optional.empty());
            assertEquals("synthetic-access", lookup.get());
            // A successful lookup must not keep an independent cache after revocation.
            assertThrows(IllegalStateException.class, lookup::get);
            clearInvocations(credentials);
            saved.userId = 8L;
            assertThrows(IllegalArgumentException.class, lookup::get);
            verifyNoInteractions(credentials);
            saved.userId = 7L;
            saved.emailAccountId = "renamed";
            assertThrows(IllegalArgumentException.class, lookup::get);
            verifyNoInteractions(credentials);
        }
    }

    @Test
    void scopesSurviveRenameButNotReuseOrEndpointChange() {
        var source = new UserEmailAccount();
        source.id = 42L;
        source.userId = 7L;
        source.emailAccountId = "label";
        source.host = "imap.gmail.com";
        source.username = "test@example.test";
        source.oauthProvider = OAuthProvider.GOOGLE;
        String subject = SourceGrant.subject(source);
        assertTrue(subject.length() > 120 && subject.length() <= 200);
        assertNotEquals(subject, SourceGrant.system("label"));
        source.emailAccountId = "renamed";
        assertEquals(subject, SourceGrant.subject(source));
        source.userId = 8L;
        assertNotEquals(subject, SourceGrant.subject(source));
        source.userId = 7L;
        source.id = 43L;
        assertNotEquals(subject, SourceGrant.subject(source));
        source.id = 42L;
        source.host = "other.example.test";
        assertNotEquals(subject, SourceGrant.subject(source));
    }

    @Test
    void oauthRequiresExactProviderHostProtocolPortAndTls() {
        for (var provider : new OAuthProvider[]{OAuthProvider.GOOGLE, OAuthProvider.MICROSOFT}) {
            String host = provider == OAuthProvider.GOOGLE ? "imap.gmail.com" : "outlook.office365.com";
            SourceGrant.requireEndpoint(provider, Protocol.IMAP, host, 993, true);
            SourceGrant.requireEndpoint(provider, Protocol.POP3,
                    provider == OAuthProvider.GOOGLE ? "pop.gmail.com" : host, 995, true);
            assertThrows(IllegalArgumentException.class, () ->
                    SourceGrant.requireEndpoint(provider, Protocol.IMAP, host + ".example.test", 993, true));
            assertThrows(IllegalArgumentException.class, () ->
                    SourceGrant.requireEndpoint(provider, Protocol.IMAP, host, 993, false));
            assertThrows(IllegalArgumentException.class, () ->
                    SourceGrant.requireEndpoint(provider, Protocol.IMAP, host, 143, true));
        }
    }
}
