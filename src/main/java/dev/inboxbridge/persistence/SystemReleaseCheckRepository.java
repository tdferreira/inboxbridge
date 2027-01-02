package dev.inboxbridge.persistence;

import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import java.time.Instant;

@ApplicationScoped
public class SystemReleaseCheckRepository implements PanacheRepository<SystemReleaseCheck> {
    @Transactional
    public SystemReleaseCheck read() {
        return findById(SystemReleaseCheck.SINGLETON_ID);
    }

    @Transactional
    public void setAutomatic(boolean automatic) {
        locked().automatic = automatic;
    }

    @Transactional
    public boolean reserve(boolean manual, Instant now) {
        var row = locked();
        return row != null && row.reserve(manual, now);
    }

    @Transactional
    public void succeeded(String version, Instant now) {
        locked().succeeded(version, now);
    }

    private SystemReleaseCheck locked() {
        return findById(SystemReleaseCheck.SINGLETON_ID, LockModeType.PESSIMISTIC_WRITE);
    }
}
