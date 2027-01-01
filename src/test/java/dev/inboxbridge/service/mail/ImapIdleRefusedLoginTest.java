package dev.inboxbridge.service.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourceFetchMode;
import dev.inboxbridge.service.user.RuntimeEmailAccountService;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;

class ImapIdleRefusedLoginTest {

    private final AtomicReference<RuntimeEmailAccount> account = new AtomicReference<>();
    private final List<Duration> pauses = new CopyOnWriteArrayList<>();

    @Test
    void refusedPasswordIsTriedWithTheSameGrowingPausesAsNormalPolls() throws Exception {
        try (FakeImapServer server = new FakeImapServer(); Watcher watcher = new Watcher(server, 7)) {
            watcher.awaitPauses();

            assertEquals(List.of(Duration.ofMinutes(1), Duration.ofMinutes(30), Duration.ofHours(1), Duration.ofHours(2),
                    Duration.ofHours(4), Duration.ofHours(6), Duration.ofHours(6)), pauses);
            assertEquals(7, server.logins.size());
            Instant now = Instant.now();
            assertFalse(watcher.imapIdleHealthService.isHealthy("idle-refused"));
            assertTrue(watcher.imapIdleHealthService.isSafetyPollDue(account.get(), now.plus(Duration.ofMinutes(30)), now),
                    "Normal checks must still look for new mail during the pause");
        }
    }

    @Test
    void newPasswordIsTriedAtOnceDuringThePause() throws Exception {
        try (FakeImapServer server = new FakeImapServer(); Watcher watcher = new Watcher(server, 2)) {
            watcher.awaitPauses();
            watcher.refreshWatches();
            assertEquals(List.of("old-password", "old-password"), server.logins, "An unchanged mailbox keeps waiting");

            account.set(account(server, "new-password"));
            watcher.refreshWatches();

            for (int wait = 0; wait < 200 && server.logins.size() < 3; wait++) {
                Thread.sleep(25);
            }
            assertEquals(List.of("old-password", "old-password", "new-password"), server.logins);
        }
    }

    @Test
    void acceptedLoginStartsWithShortPausesAgain() throws Exception {
        try (FakeImapServer server = new FakeImapServer()) {
            server.acceptedLogin = 3;
            try (Watcher watcher = new Watcher(server, 4)) {
                watcher.awaitPauses();

                // The third login works, but this server has no INBOX.
                assertEquals(List.of(Duration.ofMinutes(1), Duration.ofMinutes(30), Duration.ofSeconds(1), Duration.ofMinutes(1)), pauses);
            }
        }
    }

    @Test
    void serverWithoutWorkingLoginSystemIsTriedAgainQuickly() throws Exception {
        try (FakeImapServer server = new FakeImapServer()) {
            server.refusal = "NO [UNAVAILABLE] Temporary authentication failure";
            try (Watcher watcher = new Watcher(server, 3)) {
                watcher.awaitPauses();
                assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4)), pauses);
            }
        }
    }

    @Test
    void pauseDependsOnTheReason() {
        assertEquals(Optional.of(Duration.ofMinutes(15)), pause(new MessagingException("Too many simultaneous connections"), 1));
        assertEquals(Optional.of(Duration.ofMinutes(30)), pause(new MessagingException("Too many simultaneous connections"), 2));
        assertEquals(Optional.of(Duration.ofMinutes(30)), pause(new AuthenticationFailedException("Wachtwoord onjuist"), 2));
        assertEquals(Optional.of(Duration.ofMinutes(30)), pause(new IllegalStateException("invalid_grant"), 2));
        assertEquals(Optional.empty(), pause(new AuthenticationFailedException("[UNAVAILABLE] Login failed: backend offline"), 2));
        assertEquals(Optional.empty(), pause(new AuthenticationFailedException("[UNAVAILABLE] Try again later"), 2));
        assertEquals(Optional.of(Duration.ofHours(4)), pause(new MessagingException("Too many simultaneous connections"), 9));
        assertEquals(Optional.of(Duration.ofHours(6)), pause(new AuthenticationFailedException("[AUTHENTICATIONFAILED] Try again later"), 9));
        assertEquals(Optional.empty(), pause(new MessagingException("Connection reset"), 2));
        assertEquals(Optional.empty(), pause(new MessagingException("Something else"), 2));
        assertEquals(Optional.empty(), ImapIdleWatchService.pauseAfterRefusal(new IllegalStateException("The mailbox path does not exist"), 2));
        assertEquals(Optional.of(Duration.ofMinutes(30)), ImapIdleWatchService.pauseAfterRefusal(new IllegalStateException("invalid_grant"), 2),
                "Token errors are not always wrapped");
    }

    @Test
    void multipleFoldersAndPollsShareOneRefusalWindow() throws Exception {
        var clock = new AtomicReference<>(Instant.EPOCH);
        SourceLoginGuard guard = new SourceLoginGuard() {
            @Override Instant now() { return clock.get(); }
        };
        try (FakeImapServer server = new FakeImapServer()) {
            RuntimeEmailAccount source = account(server, "old-password");
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            SourceLoginGuard.Login refuse = () -> {
                calls.incrementAndGet();
                throw new AuthenticationFailedException("[AUTHENTICATIONFAILED]");
            };
            org.junit.jupiter.api.Assertions.assertThrows(AuthenticationFailedException.class, () -> guard.connect(source, refuse));
            for (int i = 0; i < 3; i++) {
                org.junit.jupiter.api.Assertions.assertThrows(SourceLoginGuard.Paused.class, () -> guard.connect(source, refuse));
            }
            assertEquals(1, calls.get());
            clock.set(Instant.EPOCH.plusSeconds(60));
            org.junit.jupiter.api.Assertions.assertThrows(AuthenticationFailedException.class, () -> guard.connect(source, refuse));
            guard.changed(new SourceMailboxConfigurationChanged(source.id()));
            guard.connect(account(server, "new-password"), calls::incrementAndGet);
            assertEquals(3, calls.get());
        }
    }

    private static Optional<Duration> pause(Exception cause, int refusals) {
        // The number in this source ID must not look like the HTTP status for too many requests.
        return ImapIdleWatchService.pauseAfterRefusal(new IllegalStateException("IMAP IDLE watcher failed for source 429", cause), refusals);
    }

    private static RuntimeEmailAccount account(FakeImapServer server, String password) {
        return new RuntimeEmailAccount("idle-refused", "USER", 7L, "alice", true,
                InboxBridgeConfig.Protocol.IMAP, "127.0.0.1", server.port(), false,
                InboxBridgeConfig.AuthMethod.PASSWORD, InboxBridgeConfig.OAuthProvider.NONE,
                "alice@example.com", password, "", Optional.of("INBOX"), false,
                SourceFetchMode.IDLE, Optional.empty(), null);
    }

    /** Records the pauses instead of waiting, and really waits from the last expected one. */
    private final class Watcher extends ImapIdleWatchService implements AutoCloseable {
        private final CountDownLatch expectedPauses;

        private Watcher(FakeImapServer server, int expectedPauses) {
            this.expectedPauses = new CountDownLatch(expectedPauses);
            account.set(account(server, "old-password"));
            imapIdleHealthService = new ImapIdleHealthService();
            runtimeEmailAccountService = mock(RuntimeEmailAccountService.class);
            when(runtimeEmailAccountService.listEnabledForPolling()).thenAnswer(call -> List.of(account.get()));
            mailSessionFactory = mock(MailSessionFactory.class);
            when(mailSessionFactory.idleImapSession(any())).thenReturn(Session.getInstance(new Properties()));
            when(mailSessionFactory.imapStoreProtocol(false)).thenReturn("imap");
            refreshWatches();
        }

        private void awaitPauses() throws InterruptedException {
            assertTrue(expectedPauses.await(10, TimeUnit.SECONDS), "Pauses so far: " + pauses);
        }

        @Override
        void sleep(Duration duration) {
            pauses.add(duration);
            expectedPauses.countDown();
            if (expectedPauses.getCount() == 0) {
                super.sleep(Duration.ofMinutes(1));
            }
        }

        @Override
        public void close() {
            shutdown();
        }
    }

    /** A mail server on this computer that refuses passwords and remembers them. */
    private static final class FakeImapServer implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        private final List<String> logins = new CopyOnWriteArrayList<>();
        private volatile String refusal = "NO [AUTHENTICATIONFAILED] Invalid credentials";
        private volatile int acceptedLogin;

        private FakeImapServer() throws IOException {
            Thread.startVirtualThread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        Thread.startVirtualThread(() -> answer(client));
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        private int port() {
            return server.getLocalPort();
        }

        private void answer(Socket client) {
            try (client) {
                BufferedReader commands = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                send(client, "* OK ready");
                String command;
                while ((command = commands.readLine()) != null) {
                    String[] parts = command.split(" ");
                    if (parts[1].equals("LOGIN")) {
                        logins.add(parts[3].replace("\"", ""));
                        send(client, parts[0] + " " + (logins.size() == acceptedLogin ? "OK done" : refusal));
                    } else {
                        if (parts[1].equals("CAPABILITY")) {
                            send(client, "* CAPABILITY IMAP4rev1 IDLE");
                        }
                        send(client, parts[0] + " OK done");
                    }
                }
            } catch (IOException closed) {
                // The client or the test closed the connection.
            }
        }

        private static void send(Socket client, String line) throws IOException {
            client.getOutputStream().write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
