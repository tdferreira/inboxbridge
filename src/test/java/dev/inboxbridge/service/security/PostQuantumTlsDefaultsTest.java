package dev.inboxbridge.service.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.util.Arrays;

import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.Test;

/** Guard the JSSE defaults inherited by Jakarta Mail, JDBC and HTTPS clients. */
class PostQuantumTlsDefaultsTest {
    @Test
    void jsseAndHttpClientsPreferHybridKeyExchangeWithClassicalCompatibility() throws Exception {
        var defaults = SSLContext.getDefault().getDefaultSSLParameters();
        var groups = Arrays.asList(defaults.getNamedGroups());
        assertEquals("X25519MLKEM768", groups.getFirst());
        assertTrue(groups.contains("x25519"));
        assertTrue(groups.contains("secp256r1"));
        assertTrue(Arrays.asList(defaults.getProtocols()).contains("TLSv1.3"));
        try (var client = HttpClient.newHttpClient()) {
            // null means HttpClient inherits the provider's default groups;
            // an explicit classical-only list here would suppress hybrid TLS.
            String[] explicit = client.sslParameters().getNamedGroups();
            if (explicit != null) {
                assertEquals("X25519MLKEM768", explicit[0]);
                assertTrue(Arrays.asList(explicit).contains("x25519"));
            }
        }
    }
}
