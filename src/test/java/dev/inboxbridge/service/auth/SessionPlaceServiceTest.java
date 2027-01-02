package dev.inboxbridge.service.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.inboxbridge.service.http.ExternalJsonClient;
import dev.inboxbridge.dto.AccountSessionView;
import dev.inboxbridge.persistence.SessionPlaceCacheRepository;
import dev.inboxbridge.persistence.SessionPlaceCacheRepository.Lookup;
import java.time.Instant;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.http.HttpRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionPlaceServiceTest {
    private final ExternalJsonClient client = mock(ExternalJsonClient.class);
    private final SessionPlaceCacheRepository cache = mock(SessionPlaceCacheRepository.class);
    private final SessionPlaceService service = new SessionPlaceService(Optional.of("synthetic"), client, cache);
    private final Instant reserved = Instant.parse("2026-03-30T12:00:30Z");
    private final SessionPlaceService.Area area = new SessionPlaceService.Area(13, -25);
    private final ObjectMapper mapper = new ObjectMapper();

    SessionPlaceServiceTest() {
        when(cache.readOrReserve(any(), any())).thenReturn(Optional.of(new Lookup(null, reserved)));
    }

    @Test
    void derivesOnlyValidAreasFromServerSamplesWithTheSameRoundingAsTheBrowser() {
        var sample = mock(AccountSessionView.class);
        when(sample.deviceLatitude()).thenReturn(1.25);
        when(sample.deviceLongitude()).thenReturn(-2.55);
        assertEquals(area, SessionPlaceService.Area.from(sample).orElseThrow());
        for (Double invalid : new Double[] {null, Double.NaN, Double.POSITIVE_INFINITY, -90.1, 91.0}) {
            when(sample.deviceLatitude()).thenReturn(invalid);
            assertTrue(SessionPlaceService.Area.from(sample).isEmpty());
        }
        when(sample.deviceLatitude()).thenReturn(0.0);
        when(sample.deviceLongitude()).thenReturn(-180.1);
        assertTrue(SessionPlaceService.Area.from(sample).isEmpty());
    }

    @Test
    void sendsOnlyTenthsAndServerKeyAndReturnsOnlyCoarseLabels() throws Exception {
        when(client.get(any(), eq(65536))).thenReturn(Optional.of(mapper.readTree("""
                {"city":"Example","principalSubdivision":"Example","countryName":"Country",
                 "postcode":"00000","locality":"Sensitive","latitude":1.23456}
                """)));
        assertEquals("Example, Country", service.resolve(21L, area).orElseThrow());
        verify(cache).finish(eq(area.cacheKey(21L)), eq(reserved), eq(Optional.of("Example, Country")), any());
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).get(captor.capture(), eq(65536));
        var request = captor.getValue();
        assertEquals("https://api-bdc.net/data/reverse-geocode?latitude=1.3&longitude=-2.5", request.uri().toString());
        assertEquals(Set.of("Accept", "x-bdc-key"), request.headers().map().keySet());
        assertEquals("synthetic", request.headers().firstValue("x-bdc-key").orElseThrow());
        assertTrue(request.bodyPublisher().isEmpty());
        assertTrue(request.timeout().isPresent());
    }

    @Test
    void disabledOrUnusableProviderDoesNotDiscloseDetails() throws Exception {
        var disabled = new SessionPlaceService(Optional.empty(), client, cache);
        assertTrue(disabled.resolve(21L, area).isEmpty());
        assertTrue(disabled.cached(21L, List.of(area)).isEmpty());
        verifyNoInteractions(client, cache);
        for (String json : List.of("{}", "{\"city\":123}", "{\"city\":\"a\\nb\"}",
                "{\"error\":true,\"city\":\"Example\"}", "{\"city\":\"" + "a".repeat(101) + "\"}")) {
            when(client.get(any(), anyInt())).thenReturn(Optional.of(mapper.readTree(json)));
            assertTrue(service.resolve(21L, area).isEmpty());
        }
    }

    @Test
    void rejectsMalformedCredentialsBeforeBuildingTheProviderRequest() {
        for (String invalid : List.of("", " ", "synthetic\r\nvalue", "synthetic\t", "x".repeat(513))) {
            var service = new SessionPlaceService(Optional.of(invalid), client, cache);
            assertFalse(service.configured());
            assertTrue(service.resolve(21L, area).isEmpty());
        }
        verifyNoInteractions(client);
    }

    @Test
    void cacheHitsAndBusyReservationsDoNotSpendProviderQuota() {
        when(cache.readOrReserve(eq(area.cacheKey(21L)), any())).thenReturn(Optional.of(new Lookup("Example", null)));
        for (int i = 0; i < 35; i++) assertEquals("Example", service.resolve(21L, area).orElseThrow());
        when(cache.readOrReserve(eq(area.cacheKey(22L)), any())).thenReturn(Optional.empty());
        assertEquals(429, assertThrows(WebApplicationException.class, () -> service.resolve(22L, area))
                .getResponse().getStatus());
        verifyNoInteractions(client);
        verify(cache, never()).finish(any(), any(), any(), any());
    }

    @Test
    void capsEvenUnsuccessfulRequests() {
        for (int i = 0; i < 30; i++) assertTrue(service.resolve(21L, area).isEmpty());
        assertEquals(429, assertThrows(WebApplicationException.class, () -> service.resolve(21L, area)).getResponse().getStatus());
        verify(client, times(30)).get(any(), anyInt());
    }
}
