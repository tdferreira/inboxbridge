package dev.inboxbridge.service.destination;

import dev.inboxbridge.service.oauth.GoogleOAuthService;
import dev.inboxbridge.service.oauth.SystemOAuthAppSettingsService;
import dev.inboxbridge.service.oauth.UserGmailConfigService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.inboxbridge.domain.GmailApiDestinationTarget;
import dev.inboxbridge.domain.GmailTarget;

class GmailLabelServiceTest {

    @Test
    void resolveLabelIdsRetriesOnceAfterUnauthorizedResponse() {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("stale-token", "fresh-token");
        service.objectMapper = new ObjectMapper();
        service.userGmailConfigService = new FakeUserGmailConfigService();
        service.httpClient = new FakeHttpClient(
                new FakeHttpResponse(401, "{\"error\":\"expired\"}"),
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/IMAP\",\"id\":\"Label_1\"}]}"));

        List<String> labels = service.resolveLabelIds(
                new GmailTarget(
                        "user-gmail:7",
                        7L,
                        "john-doe",
                        "me",
                        "client",
                        "secret",
                        "",
                        "https://localhost:3000/api/google-oauth/callback",
                        true,
                        false,
                        false),
                Optional.of("Imported/IMAP"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_1"), labels);
        assertEquals("user-gmail:7", ((FakeGoogleOAuthService) service.googleOAuthService).clearedSubjectKey);
    }

    @Test
    void resolveLabelIdsAddsFolderSpecificLabelForMatchedSourceFolder() {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("token", "token");
        service.objectMapper = new ObjectMapper();
        service.userGmailConfigService = new FakeUserGmailConfigService();
        service.httpClient = new FakeHttpClient(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Default\",\"id\":\"Label_Default\"},{\"name\":\"Imported/Projects\",\"id\":\"Label_Projects\"}]}"),
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Default\",\"id\":\"Label_Default\"},{\"name\":\"Imported/Projects\",\"id\":\"Label_Projects\"}]}"));

        List<String> labels = service.resolveLabelIds(
                new GmailTarget(
                        "user-gmail:12",
                        12L,
                        "john-doe",
                        "me",
                        "client",
                        "secret",
                        "",
                        "https://localhost:3000/api/google-oauth/callback",
                        true,
                        false,
                        false),
                Optional.of("Imported/Default"),
                Optional.of("Projects/2026=Imported/Projects"),
                Optional.of("projects/2026"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_Default", "Label_Projects"), labels);
    }

    @Test
    void resolveLabelIdsDoesNotDuplicateFolderSpecificLabel() {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("token", "token");
        service.objectMapper = new ObjectMapper();
        service.userGmailConfigService = new FakeUserGmailConfigService();
        service.httpClient = new FakeHttpClient(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Inbox\",\"id\":\"Label_1\"}]}"),
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Inbox\",\"id\":\"Label_1\"}]}"));

        List<String> labels = service.resolveLabelIds(
                new GmailTarget(
                        "user-gmail:13",
                        13L,
                        "john-doe",
                        "me",
                        "client",
                        "secret",
                        "",
                        "https://localhost:3000/api/google-oauth/callback",
                        true,
                        false,
                        false),
                Optional.of("Imported/Inbox"),
                Optional.of("INBOX=Imported/Inbox"),
                Optional.of("INBOX"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_1"), labels);
    }

    @Test
    void resolveLabelIdsUsesSpamSystemLabelInsteadOfInboxWhenRoutingSpamJunk() {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("token", "token");
        service.objectMapper = new ObjectMapper();
        service.userGmailConfigService = new FakeUserGmailConfigService();
        service.httpClient = new FakeHttpClient(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Default\",\"id\":\"Label_Default\"}]}"));

        List<String> labels = service.resolveLabelIds(
                new GmailTarget(
                        "user-gmail:13",
                        13L,
                        "john-doe",
                        "me",
                        "client",
                        "secret",
                        "",
                        "https://localhost:3000/api/google-oauth/callback",
                        true,
                        false,
                        false),
                Optional.of("Imported/Default"),
                Optional.empty(),
                Optional.of("Junk"),
                true);

        assertIterableEquals(List.of("SPAM", "UNREAD", "Label_Default"), labels);
    }

    @Test
    void resolveLabelIdsUsesDefaultLabelSavedAsGmailLabelId() {
        // The only response is the label list: creating a label would fail the test.
        GmailLabelService service = serviceWithResponses(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Projects\",\"id\":\"Label_12\"}]}"));

        List<String> labels = service.resolveLabelIds(targetWithCreateMissingLabels(true), Optional.of("Label_12"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_12"), labels);
    }

    @Test
    void resolveLabelIdsUsesFolderLabelSavedAsGmailLabelId() {
        GmailLabelService service = serviceWithResponses(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Projects\",\"id\":\"Label_12\"}]}"));

        List<String> labels = service.resolveLabelIds(
                targetWithCreateMissingLabels(true),
                Optional.empty(),
                Optional.of("Projects/2026=Label_12"),
                Optional.of("Projects/2026"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_12"), labels);
    }

    @Test
    void resolveLabelIdsAcceptsGmailLabelIdWhenAutoCreateIsDisabled() {
        GmailLabelService service = serviceWithResponses(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Projects\",\"id\":\"Label_12\"}]}"));

        List<String> labels = service.resolveLabelIds(targetWithCreateMissingLabels(false), Optional.of("Label_12"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_12"), labels);
    }

    @Test
    void resolveLabelIdsPrefersGmailLabelIdOverLabelNamedAfterThatId() {
        // Earlier versions created a label named "Label_12" when that ID was picked.
        GmailLabelService service = serviceWithResponses(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Label_12\",\"id\":\"Label_40\"},{\"name\":\"Imported/Projects\",\"id\":\"Label_12\"}]}"));

        List<String> labels = service.resolveLabelIds(targetWithCreateMissingLabels(true), Optional.of("Label_12"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_12"), labels);
    }

    @Test
    void resolveLabelIdsCreatesLabelWhenNeitherIdNorNameExists() {
        GmailLabelService service = serviceWithResponses(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Projects\",\"id\":\"Label_12\"}]}"),
                new FakeHttpResponse(200, "{\"name\":\"Imported/New\",\"id\":\"Label_13\"}"));

        List<String> labels = service.resolveLabelIds(targetWithCreateMissingLabels(true), Optional.of("Imported/New"));

        assertIterableEquals(List.of("INBOX", "UNREAD", "Label_13"), labels);
    }

    @Test
    void resolveLabelIdsRejectsUnknownLabelWhenAutoCreateIsDisabled() {
        GmailLabelService service = serviceWithResponses(
                new FakeHttpResponse(200, "{\"labels\":[{\"name\":\"Imported/Projects\",\"id\":\"Label_12\"}]}"));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> service.resolveLabelIds(
                targetWithCreateMissingLabels(false),
                Optional.of("Imported/New")));

        assertEquals("Custom label does not exist and auto-create is disabled: Imported/New", error.getMessage());
    }

    @Test
    void resolveLabelIdsMarksUserGmailLinkRevokedAfterRepeatedUnauthorizedResponses() {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("stale-token", "fresh-token");
        service.objectMapper = new ObjectMapper();
        FakeUserGmailConfigService userGmailConfigService = new FakeUserGmailConfigService();
        service.userGmailConfigService = userGmailConfigService;
        service.httpClient = new FakeHttpClient(
                new FakeHttpResponse(401, "{\"error\":\"expired\"}"),
                new FakeHttpResponse(401, "{\"error\":\"revoked\"}"));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> service.resolveLabelIds(
                new GmailTarget(
                        "user-gmail:9",
                        9L,
                        "john-doe",
                        "me",
                        "client",
                        "secret",
                        "",
                        "https://localhost:3000/api/google-oauth/callback",
                        true,
                        false,
                        false),
                Optional.of("Imported/IMAP")));

        assertEquals("The linked Gmail account no longer grants InboxBridge access. The saved Gmail OAuth link was cleared. Reconnect it from My Destination Mailbox.", error.getMessage());
        assertEquals("user-gmail:9", userGmailConfigService.lastRevokedSubjectKey);
    }

    @Test
    void resolveLabelIdsForSystemTargetFailsClearlyWhenEnvRefreshTokenIsBlockedByPolicy() {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("stale-token");
        service.objectMapper = new ObjectMapper();
        service.userGmailConfigService = new FakeUserGmailConfigService();
        service.config = new TestConfig();
        service.systemOAuthAppSettingsService = new SystemOAuthAppSettingsService() {
            @Override
            public String googleDestinationUser() {
                return "me";
            }

            @Override
            public String googleClientId() {
                return "client";
            }

            @Override
            public String googleClientSecret() {
                return "secret";
            }

            @Override
            public String googleRefreshToken() {
                return "";
            }

            @Override
            public String googleRedirectUri() {
                return "https://localhost:3000/api/google-oauth/callback";
            }

            @Override
            public boolean envManagedGoogleRefreshTokenBlockedByPolicy() {
                return true;
            }
        };

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> service.resolveLabelIds(Optional.of("Imported/IMAP")));

        assertEquals(
                "InboxBridge is configured to block env-managed mailbox secrets. Save the Gmail destination refresh token in the admin UI instead of using GMAIL_REFRESH_TOKEN.",
                error.getMessage());
    }

    private static GmailLabelService serviceWithResponses(FakeHttpResponse... responses) {
        GmailLabelService service = new GmailLabelService();
        service.googleOAuthService = new FakeGoogleOAuthService("token", "token");
        service.objectMapper = new ObjectMapper();
        service.userGmailConfigService = new FakeUserGmailConfigService();
        service.httpClient = new FakeHttpClient(responses);
        return service;
    }

    private static GmailTarget targetWithCreateMissingLabels(boolean createMissingLabels) {
        return new GmailTarget(
                "user-gmail:14",
                14L,
                "john-doe",
                "me",
                "client",
                "secret",
                "",
                "https://localhost:3000/api/google-oauth/callback",
                createMissingLabels,
                false,
                false);
    }

    private static final class TestConfig implements dev.inboxbridge.config.InboxBridgeConfig {
        @Override
        public boolean pollEnabled() { return true; }
        @Override
        public String pollInterval() { return "5m"; }
        @Override
        public int fetchWindow() { return 50; }
        @Override
        public Duration sourceHostMinSpacing() { return Duration.ofSeconds(1); }
        @Override
        public int sourceHostMaxConcurrency() { return 2; }
        @Override
        public Duration destinationProviderMinSpacing() { return Duration.ofMillis(250); }
        @Override
        public int destinationProviderMaxConcurrency() { return 1; }
        @Override
        public Duration throttleLeaseTtl() { return Duration.ofMinutes(2); }
        @Override
        public int adaptiveThrottleMaxMultiplier() { return 6; }
        @Override
        public double successJitterRatio() { return 0.2d; }
        @Override
        public Duration maxSuccessJitter() { return Duration.ofSeconds(30); }
        @Override
        public boolean multiUserEnabled() { return true; }
        @Override
        public dev.inboxbridge.config.InboxBridgeConfig.Security security() { return null; }
        @Override
        public Gmail gmail() {
            return new Gmail() {
                @Override
                public String destinationUser() { return "me"; }
                @Override
                public String clientId() { return "client"; }
                @Override
                public String clientSecret() { return "secret"; }
                @Override
                public String refreshToken() { return ""; }
                @Override
                public String redirectUri() { return "https://localhost:3000/api/google-oauth/callback"; }
                @Override
                public boolean createMissingLabels() { return true; }
                @Override
                public boolean neverMarkSpam() { return false; }
                @Override
                public boolean processForCalendar() { return false; }
            };
        }
        @Override
        public Microsoft microsoft() { return null; }
        @Override
        public List<Source> sources() { return List.of(); }
    }

    private static final class FakeGoogleOAuthService extends GoogleOAuthService {
        private final Queue<String> accessTokens = new ConcurrentLinkedQueue<>();
        private String clearedSubjectKey;

        private FakeGoogleOAuthService(String... accessTokens) {
            this.accessTokens.addAll(List.of(accessTokens));
        }

        @Override
        public String getAccessToken(GoogleOAuthProfile profile) {
            String token = accessTokens.poll();
            return token == null ? "fallback-token" : token;
        }

        @Override
        public void clearCachedToken(String subjectKey) {
            this.clearedSubjectKey = subjectKey;
        }
    }

    private static final class FakeUserGmailConfigService extends UserGmailConfigService {
        private String lastRevokedSubjectKey;

        @Override
        public boolean markGoogleAccessRevoked(GmailApiDestinationTarget target) {
            this.lastRevokedSubjectKey = target.subjectKey();
            return true;
        }
    }

    private static final class FakeHttpClient extends HttpClient {
        private final Queue<HttpResponse<String>> responses = new ConcurrentLinkedQueue<>();

        private FakeHttpClient(HttpResponse<String>... responses) {
            this.responses.addAll(List.of(responses));
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.of(Duration.ofSeconds(1));
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<java.net.Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
                throws IOException, InterruptedException {
            @SuppressWarnings("unchecked")
            HttpResponse<T> response = (HttpResponse<T>) responses.poll();
            if (response == null) {
                throw new IOException("No fake response configured for " + request.uri());
            }
            return response;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            throw new UnsupportedOperationException();
        }
    }

    private record FakeHttpResponse(int statusCode, String body) implements HttpResponse<String> {

        @Override
        public int statusCode() {
            return statusCode;
        }

        @Override
        public HttpRequest request() {
            return HttpRequest.newBuilder(URI.create("https://gmail.googleapis.com")).build();
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(java.util.Map.of(), (a, b) -> true);
        }

        @Override
        public String body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return URI.create("https://gmail.googleapis.com");
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
