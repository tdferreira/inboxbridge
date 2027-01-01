package dev.inboxbridge.web.oauth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

import dev.inboxbridge.dto.GoogleTokenExchangeResponse;
import dev.inboxbridge.dto.GoogleOAuthCodeRequest;
import dev.inboxbridge.service.oauth.GoogleOAuthService;
import jakarta.ws.rs.core.Response;

class GoogleOAuthResourceTest {

    @Test
    void exchangeRejectsMissingStateInsteadOfModifyingSharedCredentials() {
        var service = org.mockito.Mockito.mock(GoogleOAuthService.class);
        var resource = newResource(service);
        for (String state : new String[] {null, "", " "}) {
            assertThrows(jakarta.ws.rs.BadRequestException.class,
                    () -> resource.exchange(new GoogleOAuthCodeRequest("attacker-code", state)));
        }
        assertThrows(jakarta.ws.rs.BadRequestException.class, () -> resource.exchange(null));
        org.mockito.Mockito.verifyNoInteractions(service);
    }

    @Test
    void exchangeUsesOnlyTheStateBoundProfile() {
        var resource = newResource(new FakeGoogleOAuthService() {
            @Override
            public GoogleTokenExchangeResponse exchangeAuthorizationCode(String state, String code) {
                assertEquals("state-1", state);
                assertEquals("code-1", code);
                return super.exchangeAuthorizationCode(code);
            }
        });
        assertTrue(resource.exchange(new GoogleOAuthCodeRequest("code-1", "state-1")).storedInDatabase());
    }

    @Test
    void startSelfExplainsMissingClientBeforeContactingGoogle() {
        var google = org.mockito.Mockito.mock(GoogleOAuthService.class);
        var resource = newResource(google);
        resource.currentUserContext = new dev.inboxbridge.security.CurrentUserContext();
        var user = new dev.inboxbridge.persistence.AppUser();
        user.id = 9L;
        resource.currentUserContext.setUser(user);
        resource.userGmailConfigService = org.mockito.Mockito.mock(dev.inboxbridge.service.oauth.UserGmailConfigService.class);
        var error = assertThrows(jakarta.ws.rs.BadRequestException.class, () -> resource.startSelf("en"));
        assertTrue(error.getMessage().contains("Client ID and Client Secret"));
        assertTrue(error.getMessage().contains("Administration > OAuth Apps"));
        org.mockito.Mockito.verifyNoInteractions(google);
    }

    @Test
    void startRedirectsBrowserToGoogleAuthorizationUrl() {
        GoogleOAuthResource resource = newResource(new FakeGoogleOAuthService());

        Response response = resource.startSystem(null);

        assertEquals(303, response.getStatus());
        assertEquals(URI.create("https://accounts.google.com/o/oauth2/v2/auth?client_id=demo"), response.getLocation());
    }

    @Test
    void callbackRedirectsBrowserToFrontendCallbackRoute() {
        GoogleOAuthResource resource = newResource(new FakeGoogleOAuthService());

        Response response = resource.callback("code-123", "state-1", null, null);

        assertEquals(303, response.getStatus());
        assertEquals(
                URI.create("/oauth/google/callback?lang=en&code=code-123&state=state-1"),
                response.getLocation());
    }

    @Test
    void callbackRedirectsProviderErrorsToFrontendRoute() {
        GoogleOAuthResource resource = newResource(new FakeGoogleOAuthService());

        Response response = resource.callback(null, null, "access_denied", "user denied");

        assertEquals(303, response.getStatus());
        assertEquals(
                URI.create("/oauth/google/callback?lang=en&error=access_denied&error_description=user+denied"),
                response.getLocation());
    }

    @ParameterizedTest
    @CsvFileSource(resources = "/oauth-languages.csv")
    void callbackRedirectsInStateLanguage(String input, String expected) {
        GoogleOAuthResource resource = newResource(new FakeGoogleOAuthService() {
            @Override
            public CallbackValidation validateCallback(String state) {
                return new CallbackValidation(
                        "gmail-destination",
                        "Conta Gmail",
                        "https://localhost:3000/api/google-oauth/callback",
                        input);
            }
        });

        Response response = resource.callback("code-123", "state-1", null, null);

        assertEquals(303, response.getStatus());
        assertEquals(
                URI.create("/oauth/google/callback?lang=" + expected + "&code=code-123&state=state-1"),
                response.getLocation());
        Response denied = resource.callback(null, "state-1", "access_denied", null);
        assertEquals(URI.create("/oauth/google/callback?lang=" + expected + "&error=access_denied"),
                denied.getLocation());
    }

    private GoogleOAuthResource newResource(GoogleOAuthService oauthService) {
        GoogleOAuthResource resource = new GoogleOAuthResource();
        resource.googleOAuthService = oauthService;
        return resource;
    }

    private static class FakeGoogleOAuthService extends GoogleOAuthService {
        @Override
        public String buildAuthorizationUrl() {
            return "https://accounts.google.com/o/oauth2/v2/auth?client_id=demo";
        }

        @Override
        public GoogleOAuthProfile systemProfileForCallbacks() {
            return new GoogleOAuthProfile(
                    "gmail-destination",
                    "client-id",
                    "client-secret",
                    "refresh-token",
                    "https://localhost:3000/api/google-oauth/callback",
                    GoogleOAuthService.GMAIL_TARGET_SCOPE);
        }

        @Override
        public String buildAuthorizationUrlWithState(GoogleOAuthProfile profile, String targetLabel, String language) {
            return "https://accounts.google.com/o/oauth2/v2/auth?client_id=demo";
        }

        @Override
        public CallbackValidation validateCallback(String state) {
            return new CallbackValidation(
                    "gmail-destination",
                    "Shared Gmail account",
                    "https://localhost:3000/api/google-oauth/callback",
                    "en");
        }

        @Override
        public GoogleTokenExchangeResponse exchangeAuthorizationCode(String code) {
            return new GoogleTokenExchangeResponse(
                    true,
                    false,
                    false,
                    true,
                    true,
                    null,
                    "db:GOOGLE:gmail-destination",
                    "gmail.insert gmail.labels",
                    "Bearer",
                    Instant.parse("2026-03-26T11:00:00Z"),
                    "Stored securely in encrypted storage.");
        }

        @Override
        public boolean secureStorageConfigured() {
            return true;
        }
    }
}
