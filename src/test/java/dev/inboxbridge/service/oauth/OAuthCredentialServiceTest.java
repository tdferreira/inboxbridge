package dev.inboxbridge.service.oauth;

import dev.inboxbridge.service.security.SecretEncryptionService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import dev.inboxbridge.persistence.OAuthCredential;
import dev.inboxbridge.persistence.OAuthCredentialRepository;
import dev.inboxbridge.dto.GoogleTokenResponse;

class OAuthCredentialServiceTest {

    @Test
    void retiringLegacySourceCredentialsPreservesDestinationsAndScopedKeys() {
        var service = configuredService(new InMemoryOAuthCredentialRepository());
        Instant expiry = Instant.now().plusSeconds(3600);
        String destination = "destination-microsoft:7";
        String current = SourceGrant.system("shared-id");
        for (String id : java.util.List.of(destination, current, "shared-id")) {
            service.storeMicrosoftCredential(id, "synthetic", "access", expiry, "scope", "Bearer");
            service.deleteLegacySourceCredentials(id);
        }
        service.storeGoogleCredential("source-google:shared-id", "synthetic", "access", expiry, "scope", "Bearer");
        service.deleteLegacySourceCredentials("shared-id");
        assertTrue(service.findMicrosoftCredential(destination).isPresent());
        assertTrue(service.findMicrosoftCredential(current).isPresent());
        assertTrue(service.findMicrosoftCredential("shared-id").isEmpty());
        assertTrue(service.findGoogleCredential("source-google:shared-id").isEmpty());
    }

    @Test
    void storesAndLoadsEncryptedMicrosoftCredentials() {
        InMemoryOAuthCredentialRepository repository = new InMemoryOAuthCredentialRepository();
        OAuthCredentialService service = configuredService(repository);

        Instant expiresAt = Instant.parse("2026-03-26T13:00:00Z");
        OAuthCredentialService.StoredOAuthCredential stored = service.storeMicrosoftCredential(
                "outlook-main-imap",
                "refresh-token-1",
                "access-token-1",
                expiresAt,
                "offline_access imap",
                "Bearer");

        OAuthCredential persisted = repository.get("MICROSOFT", "outlook-main-imap");
        OAuthCredentialService.StoredOAuthCredential loaded = service.findMicrosoftCredential("outlook-main-imap").orElseThrow();

        assertEquals("refresh-token-1", stored.refreshToken());
        assertNotEquals("refresh-token-1", persisted.refreshTokenCiphertext);
        assertNotEquals("access-token-1", persisted.accessTokenCiphertext);
        assertEquals("LOCAL:v1", persisted.keyVersion);
        assertEquals("refresh-token-1", loaded.refreshToken());
        assertEquals("access-token-1", loaded.accessToken());
        assertEquals(expiresAt, loaded.accessExpiresAt());
    }

    @Test
    void expiredGoogleSourceRefreshesOnlyItsOwnGrantAndReusesTheNewAccessToken() {
        var repository = new InMemoryOAuthCredentialRepository();
        var credentials = configuredService(repository);
        String source = SourceGrant.system("test-source");
        String other = SourceGrant.system("other-source");
        String scope = GoogleOAuthService.GMAIL_SOURCE_SCOPE;
        credentials.storeGoogleCredential(source, "source-refresh", "expired", Instant.EPOCH, scope, "Bearer");
        credentials.storeGoogleCredential(other, "other-refresh", "other-access",
                Instant.now().plusSeconds(3600), scope, "Bearer");
        var otherBefore = credentials.findGoogleCredential(other).orElseThrow();

        // Simulate only the provider response. Keep expiry checks, encryption and storage in the real services.
        var google = new GoogleOAuthService() {
            int requests;

            @Override
            protected GoogleTokenResponse executeTokenRequest(GoogleOAuthProfile profile, String body, boolean refreshFlow) {
                assertTrue(refreshFlow);
                assertEquals(source, profile.subjectKey());
                var fields = java.util.List.of(body.split("&"));
                assertTrue(fields.contains("grant_type=refresh_token"));
                assertTrue(fields.contains("refresh_token=source-refresh"));
                return new GoogleTokenResponse("renewed-" + ++requests, null, 3600L, scope, "Bearer");
            }
        };
        google.oAuthCredentialService = credentials;
        var profile = new GoogleOAuthService.GoogleOAuthProfile(source, "test-client", "synthetic",
                "stale-snapshot", "https://example.test/callback", scope);
        assertEquals("renewed-1", google.getAccessToken(profile));
        assertEquals("renewed-1", google.getAccessToken(profile));
        assertEquals(1, google.requests);
        var saved = credentials.findGoogleCredential(source).orElseThrow();
        assertEquals("source-refresh", saved.refreshToken());
        assertEquals("renewed-1", saved.accessToken());
        assertTrue(saved.accessExpiresAt().isAfter(Instant.now().plusSeconds(3000)));
        assertNotEquals(saved.accessToken(), repository.get("GOOGLE", source).accessTokenCiphertext);

        google.clearCachedToken(source);
        assertEquals("renewed-2", google.getAccessToken(profile));
        assertEquals(2, google.requests);
        assertEquals(otherBefore, credentials.findGoogleCredential(other).orElseThrow());
    }

    @Test
    void preservesExistingRefreshTokenWhenProviderOnlyReturnsNewAccessToken() {
        InMemoryOAuthCredentialRepository repository = new InMemoryOAuthCredentialRepository();
        OAuthCredentialService service = configuredService(repository);

        service.storeGoogleCredential(
                "google-refresh-1",
                "google-access-1",
                Instant.parse("2026-03-26T13:00:00Z"),
                "gmail.insert",
                "Bearer");

        service.storeGoogleCredential(
                null,
                "google-access-2",
                Instant.parse("2026-03-26T14:00:00Z"),
                "gmail.insert",
                "Bearer");

        OAuthCredentialService.StoredOAuthCredential loaded = service.findGoogleCredential().orElseThrow();

        assertEquals("google-refresh-1", loaded.refreshToken());
        assertEquals("google-access-2", loaded.accessToken());
        assertEquals(Instant.parse("2026-03-26T14:00:00Z"), loaded.accessExpiresAt());
    }

    @Test
    void reportsSecureStorageConfiguredWhenEncryptionKeyExists() {
        OAuthCredentialService service = configuredService(new InMemoryOAuthCredentialRepository());

        assertTrue(service.secureStorageConfigured());
    }

    @Test
    void clearAllAccessTokensRemovesOnlyCachedAccessTokens() {
        InMemoryOAuthCredentialRepository repository = new InMemoryOAuthCredentialRepository();
        OAuthCredentialService service = configuredService(repository);

        service.storeGoogleCredential(
                "gmail-destination",
                "google-refresh-1",
                "google-access-1",
                Instant.parse("2026-03-26T13:00:00Z"),
                "gmail.insert",
                "Bearer");
        service.storeMicrosoftCredential(
                "outlook-main-imap",
                "refresh-token-1",
                null,
                null,
                "offline_access imap",
                "Bearer");

        int cleared = service.clearAllAccessTokens();
        OAuthCredential google = repository.get("GOOGLE", "gmail-destination");
        OAuthCredential microsoft = repository.get("MICROSOFT", "outlook-main-imap");

        assertEquals(1, cleared);
        assertEquals("google-refresh-1", service.findGoogleCredential("gmail-destination").orElseThrow().refreshToken());
        assertEquals(null, service.findGoogleCredential("gmail-destination").orElseThrow().accessToken());
        assertEquals(null, google.accessTokenCiphertext);
        assertEquals(null, google.accessTokenNonce);
        assertEquals(null, google.accessExpiresAt);
        assertEquals(null, microsoft.accessTokenCiphertext);
    }

    private OAuthCredentialService configuredService(InMemoryOAuthCredentialRepository repository) {
        OAuthCredentialService service = new OAuthCredentialService();
        service.repository = repository;
        service.secretEncryptionService = configuredEncryptionService();
        return service;
    }

    private SecretEncryptionService configuredEncryptionService() {
        SecretEncryptionService service = new SecretEncryptionService();
        service.setTokenEncryptionKey(Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes()));
        service.setTokenEncryptionKeyId("v1");
        return service;
    }

    private static class InMemoryOAuthCredentialRepository extends OAuthCredentialRepository {
        private final Map<String, OAuthCredential> store = new HashMap<>();
        private long sequence = 1L;

        @Override
        public Optional<OAuthCredential> findByProviderAndSubject(String provider, String subjectKey) {
            return Optional.ofNullable(store.get(key(provider, subjectKey)));
        }

        @Override
        public void delete(OAuthCredential credential) {
            store.remove(key(credential.provider, credential.subjectKey));
        }

        @Override
        public void persist(OAuthCredential credential) {
            if (credential.id == null) {
                credential.id = sequence++;
            }
            store.put(key(credential.provider, credential.subjectKey), copyOf(credential));
        }

        @Override
        public java.util.List<OAuthCredential> listAll() {
            return store.values().stream().map(this::copyOf).toList();
        }

        OAuthCredential get(String provider, String subjectKey) {
            return store.get(key(provider, subjectKey));
        }

        private String key(String provider, String subjectKey) {
            return provider + "::" + subjectKey;
        }

        private OAuthCredential copyOf(OAuthCredential credential) {
            OAuthCredential copy = new OAuthCredential();
            copy.id = credential.id;
            copy.provider = credential.provider;
            copy.subjectKey = credential.subjectKey;
            copy.keyVersion = credential.keyVersion;
            copy.refreshTokenCiphertext = credential.refreshTokenCiphertext;
            copy.refreshTokenNonce = credential.refreshTokenNonce;
            copy.accessTokenCiphertext = credential.accessTokenCiphertext;
            copy.accessTokenNonce = credential.accessTokenNonce;
            copy.accessExpiresAt = credential.accessExpiresAt;
            copy.tokenScope = credential.tokenScope;
            copy.tokenType = credential.tokenType;
            copy.createdAt = credential.createdAt;
            copy.updatedAt = credential.updatedAt;
            copy.lastRefreshedAt = credential.lastRefreshedAt;
            return copy;
        }
    }
}
