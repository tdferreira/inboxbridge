package dev.inboxbridge.service.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.inboxbridge.persistence.SystemReleaseCheck;
import dev.inboxbridge.persistence.SystemReleaseCheckRepository;
import dev.inboxbridge.service.http.ExternalJsonClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReleaseCheckServiceTest {
    private final ReleaseCheckService service = new ReleaseCheckService();
    private final SystemReleaseCheck row = new SystemReleaseCheck();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Instant start = Instant.parse("2026-03-30T12:00:00Z");

    ReleaseCheckServiceTest() {
        service.clock = Clock.fixed(start, ZoneOffset.UTC);
        service.client = mock(ExternalJsonClient.class);
        service.repository = mock(SystemReleaseCheckRepository.class);
        when(service.repository.read()).thenReturn(row);
        when(service.repository.reserve(anyBoolean(), any())).thenAnswer(call ->
                row.reserve(call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            row.succeeded(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(service.repository).succeeded(anyString(), any());
    }

    @Test
    void disabledSchedulerAndStatusNeverConnectAndManualChecksShareTheCache() throws Exception {
        service.scheduled();
        assertFalse(service.status().automatic());
        assertNull(service.status().latestVersion());
        verifyNoInteractions(service.client);
        when(service.client.get(any(), eq(262144))).thenReturn(Optional.of(mapper.readTree("""
                {"tag_name":"v1.2.3","draft":false,"prerelease":false,"html_url":"https://example.test"}
                """)));
        var status = service.checkNow();
        assertEquals("1.2.3", status.latestVersion());
        assertEquals(start, status.checkedAt());
        assertFalse(status.automatic());
        row.automatic = true;
        service.clock = Clock.fixed(start.plusSeconds(86399), ZoneOffset.UTC);
        service.scheduled();
        assertEquals("1.2.3", service.checkNow().latestVersion());
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(service.client).get(request.capture(), eq(262144));
        assertEquals("https://api.github.com/repos/tdferreira/inboxbridge/releases/latest",
                request.getValue().uri().toString());
        assertEquals(Set.of("Accept", "User-Agent"), request.getValue().headers().map().keySet());
        assertEquals("InboxBridge", request.getValue().headers().firstValue("User-Agent").orElseThrow());
        assertTrue(request.getValue().bodyPublisher().isEmpty());
        assertTrue(request.getValue().timeout().isPresent());
        service.clock = Clock.fixed(start.plus(Duration.ofHours(24)), ZoneOffset.UTC);
        assertNull(service.status().latestVersion());
        service.scheduled();
        assertEquals(service.clock.instant(), service.status().checkedAt());
        verify(service.client, times(2)).get(any(), anyInt());
    }

    @Test
    void failuresNeverClaimFreshnessAndBackOffEvenForManualChecks() {
        row.automatic = true;
        for (long minutes : List.of(15, 30, 60, 120, 240, 360, 360)) {
            service.scheduled();
            var status = service.checkNow();
            assertNull(status.latestVersion());
            assertNull(status.checkedAt());
            assertEquals(service.clock.instant().plus(Duration.ofMinutes(minutes)), status.retryAt());
            service.clock = Clock.fixed(status.retryAt(), ZoneOffset.UTC);
        }
        verify(service.client, times(7)).get(any(), anyInt());
    }

    @Test
    void rejectsUnstableMalformedAndAmbiguousPayloads() {
        var release = mapper.createObjectNode().put("draft", false).put("prerelease", false);
        for (String tag : List.of("v1", "1.0.0", "v01.0.0", "v1.2.3-rc1", "v0.0.0\n", "v1.2.3/test",
                "v9999999999.1.1", "v1.2.3+build", "https://example.test")) {
            assertTrue(ReleaseCheckService.stableVersion(release.put("tag_name", tag)).isEmpty());
        }
        release.put("tag_name", "v2.0.0");
        assertTrue(ReleaseCheckService.stableVersion(release.put("draft", true)).isEmpty());
        assertTrue(ReleaseCheckService.stableVersion(release.put("draft", false).put("prerelease", true)).isEmpty());
        assertTrue(ReleaseCheckService.stableVersion(release.put("prerelease", "false")).isEmpty());
        release.remove("prerelease");
        assertTrue(ReleaseCheckService.stableVersion(release).isEmpty());
        row.succeeded("bad-value", start);
        assertNull(service.status().latestVersion());
        row.succeeded("2.0.0", start.plusSeconds(1));
        assertNull(service.status().latestVersion());
    }
}
