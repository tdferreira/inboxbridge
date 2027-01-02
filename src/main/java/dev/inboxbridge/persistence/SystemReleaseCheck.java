package dev.inboxbridge.persistence;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;

@Entity
@Table(name = "system_release_check")
public class SystemReleaseCheck extends PanacheEntityBase {
    public static final long SINGLETON_ID = 1L;
    public static final Duration TTL = Duration.ofHours(24);

    @Id
    public Long id;

    public boolean automatic;

    @Column(name = "latest_version", length = 32)
    public String latestVersion;

    @Column(name = "checked_at")
    public Instant checkedAt;

    @Column(name = "retry_at")
    public Instant retryAt;

    public int failures;

    public boolean fresh(Instant now) {
        return latestVersion != null && checkedAt != null && !checkedAt.isAfter(now)
                && now.isBefore(checkedAt.plus(TTL));
    }

    /** Reserve the next attempt before leaving the transaction, including if this process crashes. */
    public boolean reserve(boolean manual, Instant now) {
        if ((!manual && !automatic) || fresh(now) || (retryAt != null && now.isBefore(retryAt))) {
            return false;
        }
        latestVersion = null;
        checkedAt = null;
        failures = Math.min(6, failures + 1);
        retryAt = now.plus(Duration.ofMinutes(Math.min(360, 15L << (failures - 1))));
        return true;
    }

    public void succeeded(String version, Instant now) {
        latestVersion = version;
        checkedAt = now;
        retryAt = null;
        failures = 0;
    }
}
