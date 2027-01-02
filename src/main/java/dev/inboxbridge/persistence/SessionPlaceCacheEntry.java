package dev.inboxbridge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "session_place_cache")
public class SessionPlaceCacheEntry {
    @Embeddable
    public record Key(
            @Column(name = "user_id") Long userId,
            @Column(name = "latitude_tenths") int latitudeTenths,
            @Column(name = "longitude_tenths") int longitudeTenths) {}

    @EmbeddedId
    public Key id;

    @Column(length = 304)
    public String place;

    @Column(name = "expires_at", nullable = false)
    public Instant expiresAt;
}
