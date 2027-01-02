package dev.inboxbridge.persistence;

import dev.inboxbridge.persistence.SessionPlaceCacheEntry.Key;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@ApplicationScoped
public class SessionPlaceCacheRepository implements PanacheRepositoryBase<SessionPlaceCacheEntry, Key> {
    private static final Duration LIFETIME = Duration.ofDays(365);

    public record Lookup(String place, Instant reservedUntil) {}

    public List<SessionPlaceCacheEntry> fresh(Set<Key> visible, Instant now) {
        if (visible.isEmpty()) return List.of();
        return list("id in ?1 and place is not null and expiresAt > ?2", visible, now);
    }

    /** Serialize the first insert for an account across workers. Commit before calling the provider. */
    @Transactional
    public Optional<Lookup> readOrReserve(Key key, Instant now) {
        if (getEntityManager().find(AppUser.class, key.userId(), LockModeType.PESSIMISTIC_WRITE) == null) {
            return Optional.empty();
        }
        var entry = findById(key, LockModeType.PESSIMISTIC_WRITE);
        if (entry != null && now.isBefore(entry.expiresAt)) {
            return entry.place == null ? Optional.empty() : Optional.of(new Lookup(entry.place, null));
        }
        boolean insert = entry == null;
        if (insert) {
            entry = new SessionPlaceCacheEntry();
            entry.id = key;
        }
        entry.place = null;
        entry.expiresAt = now.truncatedTo(ChronoUnit.MILLIS).plusSeconds(30);
        if (insert) persist(entry);
        return Optional.of(new Lookup(null, entry.expiresAt));
    }

    /** Never overwrite a newer reservation if this worker stalls. Failures are not cached. */
    @Transactional
    public void finish(Key key, Instant reservedUntil, Optional<String> place, Instant now) {
        if (place.isPresent()) {
            update("place = ?1, expiresAt = ?2 where id = ?3 and place is null and expiresAt = ?4",
                    place.get(), now.plus(LIFETIME), key, reservedUntil);
        } else {
            delete("id = ?1 and place is null and expiresAt = ?2", key, reservedUntil);
        }
    }

    @Transactional
    public void deleteExpired(Instant now) {
        delete("expiresAt <= ?1", now);
    }
}
