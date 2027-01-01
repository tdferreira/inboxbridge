package dev.inboxbridge.service.polling;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.ImapAppendDestinationTarget;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.service.destination.DestinationIdentityKeys;
import org.junit.jupiter.api.Test;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import dev.inboxbridge.service.mail.MailSourceClient;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.inject.Inject;

@QuarkusTest
class MailRecoveryQuarkusTest {
    @Inject MailRecoveryService recovery;
    @Inject SourcePollingStateService state;
    @Inject MailSourceClient mail;

    @Test
    void greenMailRetriesFirstUidAcrossCommittedPagesWithoutReplayingDeliveredMail() throws Exception {
        String id = "mail-" + UUID.randomUUID();
        String login = "source@example.test";
        GreenMail server = new GreenMail(new ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP));
        server.start();
        try (var proxy = new FaultyImapProxy(server.getImap().getPort(),
                FaultyImapProxy.Fault.REFUSE_DOWNLOAD, 1, 0, Integer.MAX_VALUE, 0)) {
            var user = server.setUser(login, "synthetic");
            var target = account(id, 1, "one", InboxBridgeConfig.Protocol.IMAP).destination();
            var source = new RuntimeEmailAccount(id, "USER", 1L, "owner", true, InboxBridgeConfig.Protocol.IMAP,
                    "127.0.0.1", proxy.port(), false, InboxBridgeConfig.AuthMethod.PASSWORD,
                    InboxBridgeConfig.OAuthProvider.NONE, login, "synthetic", "", Optional.of("INBOX"), false,
                    Optional.empty(), target);

            for (int i = 1; i <= 3; i++) {
                MimeMessage message = new MimeMessage(Session.getInstance(new java.util.Properties()));
                message.setFrom("sender@example.test");
                message.setRecipients(Message.RecipientType.TO, login);
                message.setSubject("page-" + i);
                message.setText("body-" + i);
                message.saveChanges();
                user.deliver(message);
                if (i == 1) {
                    var first = mail.fetch(source, 1).getFirst();
                    assertFalse(first.readable());
                    assertEquals(1L, first.uid());
                    assertThrows(IllegalArgumentException.class, () -> recovery.complete(source, first));
                    assertEquals(1, recovery.count(source));
                }
            }

            // The first UID is now outside the most recent window. Process a newer page
            // independently and then retry the original alongside the last page.
            var second = mail.fetch(source, 1);
            assertEquals(List.of(2L), second.stream().map(FetchedMessage::uid).toList());
            recovery.complete(source, second.getFirst());
            assertTrue(recovery.due(source, Instant.now()));
            assertEquals(1, recovery.count(source));

            proxy.recover();
            recovery.retryNow(source);
            var finalBatch = mail.fetch(source, 1);
            assertEquals(List.of(1L, 3L), finalBatch.stream().map(FetchedMessage::uid).sorted().toList());
            for (var item : finalBatch) {
                assertTrue(item.readable());
                assertTrue(new String(item.rawMessage(), java.nio.charset.StandardCharsets.US_ASCII)
                        .contains("body-" + item.uid()));
                recovery.complete(source, item);
            }
            assertEquals(0, recovery.count(source));
            assertFalse(recovery.due(source, Instant.now()));
            assertTrue(mail.fetch(source, 1).isEmpty());
        } finally {
            server.stop();
            recovery.remove(id);
        }
    }

    static RuntimeEmailAccount account(String id, long owner, String target, InboxBridgeConfig.Protocol protocol) {
        var destination = new ImapAppendDestinationTarget("target", owner, "test", "CUSTOM",
                "dest.example.test", 993, true, InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE, target, "synthetic", "INBOX");
        return new RuntimeEmailAccount(id, "USER", owner, "test", true, protocol, "source.example.test",
                993, true, InboxBridgeConfig.AuthMethod.PASSWORD, InboxBridgeConfig.OAuthProvider.NONE,
                "source@example.test", "synthetic", "", Optional.of("INBOX"), false, Optional.empty(), destination);
    }

    @Test
    void reservationsSurviveIndependentTransactionsAndStayScoped() {
        exercise(recovery, state);
    }

    // The PostgreSQL suite runs this same contract against the migrated schema.
    static void exercise(MailRecoveryService recovery, SourcePollingStateService state) {
        String id = "recovery-" + UUID.randomUUID();
        var source = account(id, 1, "one", InboxBridgeConfig.Protocol.IMAP);
        var now = Instant.now();
        try {
            assertEquals(List.of("1", "7"), recovery.reserve(source, "INBOX", 42, List.of("1", "7"), 2, now));
            assertEquals(7L, state.imapCheckpoint(id, DestinationIdentityKeys.forTarget(source.destination()),
                    "INBOX").orElseThrow().lastSeenUid());
            recovery.complete(source, new FetchedMessage(id, "item", Optional.empty(), now,
                    Optional.of("INBOX"), 42L, 7L, null, new byte[]{1}));
            assertEquals(1, recovery.count(source));
            assertEquals(0, recovery.count(account(id, 2, "one", InboxBridgeConfig.Protocol.IMAP)));
            assertEquals(0, recovery.count(account(id, 1, "two", InboxBridgeConfig.Protocol.IMAP)));
            assertEquals(0, recovery.count(account(id, 1, "one", InboxBridgeConfig.Protocol.POP3)));
            assertFalse(recovery.due(source, now));
            assertTrue(recovery.due(source, now.plusSeconds(241)));
            assertEquals(List.of(), recovery.reserve(source, "INBOX", 43, List.of(), 2, now.plusSeconds(241)));
            assertFalse(recovery.due(source, now.plusSeconds(242)));
            assertEquals(List.of(), recovery.reserve(source, "Archive", 42, List.of(), 2, now.plusSeconds(241)));
            for (int attempt = 1; attempt <= 8; attempt++) {
                assertEquals(List.of("1"), recovery.reserve(source, "INBOX", 42, List.of(), 2,
                        now.plusSeconds(241L + attempt * 21601L)));
            }
            recovery.retryNow(source);
            assertTrue(recovery.due(source, Instant.now().plusSeconds(1)));
            recovery.complete(source, new FetchedMessage(id, "item", Optional.empty(), now,
                    Optional.of("INBOX"), 42L, 1L, null, new byte[]{1}));
            assertEquals(0, recovery.count(source));
            var pop = account(id, 1, "one", InboxBridgeConfig.Protocol.POP3);
            recovery.reserve(pop, "INBOX", 0, List.of("uidl-a", "uidl-b"), 2, now);
            assertEquals(List.of("uidl-a", "uidl-b"), recovery.reserve(pop, "INBOX", 0,
                    List.of(), 2, now.plusSeconds(300)));
            recovery.rename(id, id + "-new");
            assertEquals(0, recovery.count(pop));
            assertEquals(2, recovery.count(account(id + "-new", 1, "one", InboxBridgeConfig.Protocol.POP3)));
        } finally {
            recovery.remove(id);
            recovery.remove(id + "-new");
        }
    }

    @Test
    void anotherPageWakesIdleEvenAfterSuccessfulDelivery() {
        String id = "page-" + UUID.randomUUID();
        var source = account(id, 1, "one", InboxBridgeConfig.Protocol.IMAP);
        var now = Instant.now();
        try {
            recovery.reserve(source, "INBOX", 42, List.of("1"), 1, now, true);
            recovery.complete(source, new FetchedMessage(id, "item", Optional.empty(), now,
                    Optional.of("INBOX"), 42L, 1L, null, new byte[]{1}));
            assertEquals(0, recovery.count(source));
            assertTrue(recovery.due(source, now));
            assertFalse(recovery.due(account(id, 2, "one", InboxBridgeConfig.Protocol.IMAP), now));
            assertFalse(recovery.due(account(id, 1, "two", InboxBridgeConfig.Protocol.IMAP), now));
            recovery.reserve(source, "INBOX", 42, List.of("2"), 1, now, false);
            assertFalse(recovery.due(source, now));
            assertTrue(recovery.due(source, now.plusSeconds(241)));
        } finally {
            recovery.remove(id);
        }
    }

    @Test
    void invalidBatchRollsBackWithoutAdvancingCursor() {
        var source = account("rollback-" + UUID.randomUUID(), 1, "one", InboxBridgeConfig.Protocol.IMAP);
        assertThrows(IllegalStateException.class, () -> recovery.reserve(source, "INBOX", 42,
                List.of("1", ""), 2, Instant.now()));
        assertEquals(0, recovery.count(source));
        assertTrue(state.imapCheckpoint(source.id(), DestinationIdentityKeys.forTarget(source.destination()), "INBOX").isEmpty());
    }
}
