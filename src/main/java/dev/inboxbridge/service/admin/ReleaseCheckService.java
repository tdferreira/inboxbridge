package dev.inboxbridge.service.admin;

import com.fasterxml.jackson.databind.JsonNode;
import dev.inboxbridge.persistence.SystemReleaseCheckRepository;
import dev.inboxbridge.service.http.ExternalJsonClient;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;

@ApplicationScoped
public class ReleaseCheckService {
    private static final HttpRequest LATEST = HttpRequest.newBuilder(
                    URI.create("https://api.github.com/repos/tdferreira/inboxbridge/releases/latest"))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "InboxBridge")
            .timeout(Duration.ofSeconds(6))
            .GET().build();
    private static final String PART = "(?:0|[1-9][0-9]{0,8})";
    private static final Pattern VERSION = Pattern.compile(PART + "[.]" + PART + "[.]" + PART);

    @Inject
    SystemReleaseCheckRepository repository;

    @Inject
    ExternalJsonClient client;

    Clock clock = Clock.systemUTC();

    public record Status(boolean automatic, String latestVersion, Instant checkedAt, Instant retryAt) {}

    /** Reading status can never trigger a request, even on a cache miss. */
    public Status status() {
        var row = repository.read();
        if (row == null) return new Status(false, null, null, null);
        if (row.fresh(clock.instant()) && VERSION.matcher(row.latestVersion).matches()) {
            return new Status(row.automatic, row.latestVersion, row.checkedAt, null);
        }
        return new Status(row.automatic, null, null, row.retryAt);
    }

    public Status setAutomatic(boolean enabled) {
        repository.setAutomatic(enabled);
        return status();
    }

    @Scheduled(every = "15m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        check(false);
    }

    public Status checkNow() {
        check(true);
        return status();
    }

    private void check(boolean manual) {
        // Both paths share the database reservation. Never hold a row lock during network I/O.
        if (!repository.reserve(manual, clock.instant())) return;
        client.get(LATEST, 256 * 1024).flatMap(ReleaseCheckService::stableVersion)
                .ifPresent(version -> repository.succeeded(version, clock.instant()));
    }

    static Optional<String> stableVersion(JsonNode release) {
        String tag = release.path("tag_name").textValue();
        if (!release.path("draft").isBoolean() || release.path("draft").booleanValue()
                || !release.path("prerelease").isBoolean() || release.path("prerelease").booleanValue()
                || tag == null || !tag.startsWith("v") || !VERSION.matcher(tag.substring(1)).matches()) {
            return Optional.empty();
        }
        return Optional.of(tag.substring(1));
    }
}
