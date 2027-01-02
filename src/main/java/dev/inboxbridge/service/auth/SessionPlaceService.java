package dev.inboxbridge.service.auth;

import com.fasterxml.jackson.databind.JsonNode;
import dev.inboxbridge.dto.AccountSessionView;
import dev.inboxbridge.dto.AccountSessionsResponse.CachedPlace;
import dev.inboxbridge.persistence.SessionPlaceCacheEntry.Key;
import dev.inboxbridge.persistence.SessionPlaceCacheRepository;
import dev.inboxbridge.service.http.ExternalJsonClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/** Only rounded coordinates cross the provider boundary. Labels are private to the account that confirmed the lookup. */
@ApplicationScoped
public class SessionPlaceService {
    private static final String ENDPOINT = "https://api-bdc.net/data/reverse-geocode";
    private final Semaphore inFlight = new Semaphore(1);
    private long windowStart = System.nanoTime();
    private int calls;

    private final Optional<String> key;
    private final ExternalJsonClient client;
    private final SessionPlaceCacheRepository cache;

    @Inject
    public SessionPlaceService(@ConfigProperty(name = "bigdatacloud.api.key") Optional<String> key,
            ExternalJsonClient client, SessionPlaceCacheRepository cache) {
        this.key = key;
        this.client = client;
        this.cache = cache;
    }

    public boolean configured() {
        // The HTTP builder can include an invalid header value in its exception message.
        // Fail closed before construction so malformed credentials cannot reach an API error.
        return key.filter(value -> !value.isEmpty() && value.length() <= 512
                && value.chars().allMatch(c -> c >= 33 && c <= 126)).isPresent();
    }

    public record Area(int latitudeTenths, int longitudeTenths) {
        Key cacheKey(Long userId) {
            return new Key(userId, latitudeTenths, longitudeTenths);
        }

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

    public List<CachedPlace> cached(Long userId, List<Area> visible) {
        if (!configured()) return List.of();
        var keys = visible.stream().map(area -> area.cacheKey(userId)).collect(Collectors.toSet());
        return cache.fresh(keys, Instant.now()).stream()
                .map(row -> new CachedPlace(row.id.latitudeTenths(), row.id.longitudeTenths(), row.place))
                .toList();
    }

    public Optional<String> resolve(Long userId, Area area) {
        if (!configured()) return Optional.empty();
        Key cacheKey = area.cacheKey(userId);
        var lookup = cache.readOrReserve(cacheKey, Instant.now()).orElseThrow(() -> new WebApplicationException(429));
        if (lookup.place() != null) return Optional.of(lookup.place());
        Optional<String> result = Optional.empty();
        try {
            result = requestPlace(area);
            return result;
        } finally {
            cache.finish(cacheKey, lookup.reservedUntil(), result, Instant.now());
        }
    }

    private Optional<String> requestPlace(Area area) {
        if (!inFlight.tryAcquire()) throw new WebApplicationException(429);
        try {
            // Cached results never consume the outbound request budget.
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
