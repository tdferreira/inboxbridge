package dev.inboxbridge.dto;

import java.util.List;

public record AccountSessionsResponse(
        List<AccountSessionView> recentLogins,
        List<AccountSessionView> activeSessions,
        boolean geoIpConfigured,
        boolean placeLookupConfigured,
        List<CachedPlace> cachedPlaces) {
    public record CachedPlace(int latitudeTenths, int longitudeTenths, String place) {}
}
