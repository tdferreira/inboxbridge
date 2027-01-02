package dev.inboxbridge.service.http;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/** For fixed HTTPS provider endpoints only. Never relay an inbound request or log provider data. */
@ApplicationScoped
public class ExternalJsonClient {
    @Inject
    ObjectMapper mapper;

    HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public Optional<JsonNode> get(HttpRequest request, int maxBytes) {
        if (!"https".equals(request.uri().getScheme()) || !"GET".equals(request.method())
                || request.timeout().isEmpty()) {
            throw new IllegalArgumentException("Expected a time-limited HTTPS GET");
        }
        try {
            var response = client.send(request,
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), maxBytes));
            String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
            if (response.statusCode() != 200 || !type.equalsIgnoreCase("application/json")
                    || response.body().length > maxBytes) {
                return Optional.empty();
            }
            JsonNode json = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(response.body());
            return Optional.ofNullable(json).filter(JsonNode::isObject);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Diagnostics may contain a URI, credentials, or the provider's raw response.
        }
        return Optional.empty();
    }
}
