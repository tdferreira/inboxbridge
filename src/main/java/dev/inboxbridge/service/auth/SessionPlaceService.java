package dev.inboxbridge.service.auth;

import com.fasterxml.jackson.databind.JsonNode;
import dev.inboxbridge.dto.AccountSessionView;
import dev.inboxbridge.service.http.ExternalJsonClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.concurrent.Semaphore;

/** Only rounded coordinates cross the provider boundary. Results live in the current view only. */
@ApplicationScoped
public class SessionPlaceService {
    private static final String ENDPOINT = "https://api-bdc.net/data/reverse-geocode";
    private final Semaphore inFlight = new Semaphore(1);
    private long windowStart = System.nanoTime();
    private int calls;

    @Inject
    @ConfigProperty(name = "bigdatacloud.api.key")
    Optional<String> key;

    @Inject
    ExternalJsonClient client;

    public boolean configured() {
        // The HTTP builder can include an invalid header value in its exception message.
        // Fail closed before construction so malformed credentials cannot reach an API error.
        return key.filter(value -> !value.isEmpty() && value.length() <= 512
                && value.chars().allMatch(c -> c >= 33 && c <= 126)).isPresent();
    }

    public record Area(int latitudeTenths, int longitudeTenths) {
        public static Optional<Area> from(AccountSessionView sample) {
            Double latitude = sample.deviceLatitude();
            Double longitude = sample.deviceLongitude();
            if (latitude == null || longitude == null || !Double.isFinite(latitude) || !Double.isFinite(longitude)
                    || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) {
                return Optional.empty();
            }
            return Optional.of(new Area((int) Math.round(latitude * 10), (int) Math.round(longitude * 10)));
        }
    }

    public Optional<String> resolve(Area area) {
        if (!configured()) return Optional.empty();
        if (!inFlight.tryAcquire()) throw new WebApplicationException(429);
        try {
            // Bound quota consumption per instance without retaining any user or location identifiers.
            long now = System.nanoTime();
            if (now - windowStart >= Duration.ofMinutes(1).toNanos()) {
                windowStart = now;
                calls = 0;
            }
            if (calls >= 30) throw new WebApplicationException(429);
            calls++;
            var uri = URI.create(ENDPOINT + "?latitude=" + area.latitudeTenths() / 10.0
                    + "&longitude=" + area.longitudeTenths() / 10.0);
            var request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .header("x-bdc-key", key.orElseThrow())
                    .GET().build();
            return client.get(request, 65536).flatMap(SessionPlaceService::placeName);
        } finally {
            inFlight.release();
        }
    }

    private static Optional<String> placeName(JsonNode payload) {
        if (payload.has("error")) return Optional.empty();
        var parts = new LinkedHashSet<String>();
        for (String field : new String[] { "city", "principalSubdivision", "countryName" }) {
            String name = payload.path(field).textValue();
            if (name == null || name.isBlank()) continue;
            if (name.length() > 100 || name.codePoints().anyMatch(c ->
                    Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) {
                return Optional.empty();
            }
            parts.add(name.strip());
        }
        return parts.isEmpty() ? Optional.empty() : Optional.of(String.join(", ", parts));
    }
}
