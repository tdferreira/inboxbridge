package dev.inboxbridge.service.auth;

import dev.inboxbridge.persistence.GeoIpCacheEntryRepository;
import dev.inboxbridge.persistence.SessionPlaceCacheRepository;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Instant;

/** Retire stale location data even when lookups have been disabled or the server is idle. */
@ApplicationScoped
public class LocationCacheCleanup {
    @Inject
    GeoIpCacheEntryRepository addresses;

    @Inject
    SessionPlaceCacheRepository places;

    @Scheduled(every = "1h", delayed = "1m")
    @Transactional
    public void purgeExpired() {
        Instant now = Instant.now();
        addresses.deleteExpired(now);
        places.deleteExpired(now);
    }
}
