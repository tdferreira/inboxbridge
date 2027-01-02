package dev.inboxbridge.service.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExternalJsonClientTest {
    private final ExternalJsonClient transport = new ExternalJsonClient();
    private final HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/"))
            .timeout(Duration.ofSeconds(5)).build();

    @Test
    @SuppressWarnings("unchecked")
    void onlyAcceptsBoundedSuccessfulJsonObjects() throws Exception {
        assertEquals(HttpClient.Redirect.NEVER, transport.client.followRedirects());
        assertTrue(transport.client.cookieHandler().isEmpty());
        assertTrue(transport.client.authenticator().isEmpty());
        assertTrue(transport.client.connectTimeout().isPresent());
        transport.mapper = new ObjectMapper();
        transport.client = mock(HttpClient.class);
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(transport.client.send(eq(request), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"ok\":true}".getBytes());
        when(response.headers()).thenReturn(headers("text/plain"));
        assertTrue(transport.get(request, 32).isEmpty());
        when(response.headers()).thenReturn(headers("application/json; charset=utf-8"));
        assertTrue(transport.get(request, 32).orElseThrow().get("ok").asBoolean());
        assertTrue(transport.get(request, 5).isEmpty());
        for (String invalid : List.of("[]", "", "{", "{} {}", "{\"a\":1,\"a\":2}")) {
            when(response.body()).thenReturn(invalid.getBytes());
            assertTrue(transport.get(request, 32).isEmpty());
        }
        when(response.body()).thenReturn("{}".getBytes());
        for (int status : List.of(302, 307, 400, 429, 500)) {
            when(response.statusCode()).thenReturn(status);
            assertTrue(transport.get(request, 32).isEmpty());
        }
        when(transport.client.send(eq(request), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new IOException()).thenThrow(new InterruptedException());
        assertTrue(transport.get(request, 32).isEmpty());
        assertTrue(transport.get(request, 32).isEmpty());
        assertTrue(Thread.interrupted());
    }

    private HttpHeaders headers(String type) {
        return HttpHeaders.of(Map.of("Content-Type", List.of(type)), (k, v) -> true);
    }
}
