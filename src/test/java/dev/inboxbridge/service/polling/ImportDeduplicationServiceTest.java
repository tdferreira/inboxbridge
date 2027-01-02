package dev.inboxbridge.service.polling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.ImapAppendDestinationTarget;
import dev.inboxbridge.dto.MailImportResponse;
import dev.inboxbridge.persistence.ImportedMessage;
import dev.inboxbridge.persistence.ImportedMessageRepository;
import dev.inboxbridge.service.mail.MimeHashService;
import dev.inboxbridge.service.user.UserMailDestinationConfigService;

class ImportDeduplicationServiceTest {

    @Test
    void sameUserDifferentMailboxIdentityDoesNotShareDedupeState() {
        ImportDeduplicationService service = service();
        FetchedMessage message = message("source-1", "source-1:uid:10", "duplicate body");
        ImapAppendDestinationTarget firstTarget = destination("user-destination:7", "first@example.com");
        ImapAppendDestinationTarget secondTarget = destination("user-destination:7", "second@example.com");

        service.recordImport(message, firstTarget, new MailImportResponse("dest-1", "thread-1"));

        assertTrue(service.alreadyImported(message, firstTarget));
        assertFalse(service.alreadyImported(message, secondTarget));
    }

    @Test
    void differentSourcesStillShareRawMimeDedupeWithinOneDestinationIdentity() {
        ImportDeduplicationService service = service();
        ImapAppendDestinationTarget target = destination("user-destination:7", "first@example.com");
        byte[] identicalRaw = rawMessage("shared-message-id@example.com", "identical body");
        FetchedMessage first = message("source-1", "source-1:uid:10", "shared-message-id@example.com", identicalRaw);
        FetchedMessage second = message("source-2", "source-2:uid:20", "shared-message-id@example.com", identicalRaw);

        service.recordImport(first, target, new MailImportResponse("dest-1", "thread-1"));

        assertTrue(service.alreadyImported(second, target));
    }

    @Test
    void reusedMessageIdDoesNotSuppressDifferentContent() {
        ImportDeduplicationService service = service();
        ImapAppendDestinationTarget target = destination("user-destination:7", "first@example.com");
        FetchedMessage first = message(
                "source-1",
                "source-1:uid:10",
                "stable-message-id@example.com",
                rawMessage("stable-message-id@example.com", "first body"));
        FetchedMessage second = message(
                "source-1",
                "source-1:uid:11",
                " stable-message-id@example.com ",
                rawMessage("stable-message-id@example.com", "second body"));

        service.recordImport(first, target, new MailImportResponse("dest-1", "thread-1"));

        assertFalse(service.alreadyImported(second, target));
        assertFalse(service.duplicateStatus(second, target).alreadyImported());
        service.recordImport(second, target, new MailImportResponse("dest-2", "thread-1"));
        assertTrue(service.alreadyImported(second, target));
        assertFalse(service.duplicateStatus(second, target).preserveSourceOriginal());
        assertFalse(service.duplicateStatus(first, target).preserveSourceOriginal());
    }

    @Test
    void changingOnlyAttachmentBytesRequiresAnotherImport() {
        var service = service();
        var target = destination("user-destination:7", "first@example.com");
        String id = "shared@example.test";
        String headers = "Message-ID: <" + id + ">\r\nMIME-Version: 1.0\r\n"
                + "Content-Type: application/octet-stream\r\nContent-Transfer-Encoding: base64\r\n"
                + "Content-Disposition: attachment; filename=sample.bin\r\n\r\n";
        var first = message("source-1", "uid:10", id, (headers + "YQ==").getBytes(StandardCharsets.US_ASCII));
        var second = message("source-1", "uid:11", id, (headers + "Yg==").getBytes(StandardCharsets.US_ASCII));
        service.recordImport(first, target, new MailImportResponse("dest-1", "thread-1"));

        assertFalse(service.alreadyImported(second, target));
        assertFalse(service.duplicateStatus(second, target).alreadyImported());
    }

    @Test
    void exactReplayUsesItsOwnSanitizationStatusDespiteSharedHeader() {
        var service = service();
        var target = destination("user-destination:7", "first@example.com");
        String id = "shared@example.test";
        byte[] original = rawMessage(id, "original");
        byte[] changed = rawMessage(id, "changed");
        var first = message("source-1", "uid:10", id, original);
        var second = message("source-1", "uid:11", id, changed);
        service.recordImport(first, target, new MailImportResponse("dest-1", "thread", List.of("blocked.exe")));

        assertFalse(service.alreadyImported(second, target));
        assertFalse(service.duplicateStatus(second, target).alreadyImported());
        service.recordImport(second, target, new MailImportResponse("dest-2", "thread"));

        // A new UID forces both replays through the raw MIME lookup.
        assertEquals(new ImportDeduplicationService.DuplicateStatus(true, true),
                service.duplicateStatus(message("source-1", "uid:12", id, original), target));
        assertEquals(new ImportDeduplicationService.DuplicateStatus(true, false),
                service.duplicateStatus(message("source-1", "uid:13", id, changed), target));
    }

    @Test
    void nativeKeyReplayWithChangedBytesCannotAuthorizeCleanup() {
        var service = service();
        var target = destination("user-destination:7", "first@example.com");
        var first = message("source-1", "source-1:uid:10", "original");
        var changed = message("source-1", "source-1:uid:10", "changed");
        service.recordImport(first, target, new MailImportResponse("dest-1", "thread-1"));

        assertEquals(new ImportDeduplicationService.DuplicateStatus(true, true),
                service.duplicateStatus(changed, target));
    }

    @Test
    void differentSourcesDoNotShareMessageIdDedupe() {
        ImportDeduplicationService service = service();
        ImapAppendDestinationTarget target = destination("user-destination:7", "first@example.com");
        FetchedMessage first = message(
                "source-1",
                "source-1:uid:10",
                "shared-message-id@example.com",
                rawMessage("shared-message-id@example.com", "first body"));
        FetchedMessage second = message(
                "source-2",
                "source-2:uid:20",
                "shared-message-id@example.com",
                rawMessage("shared-message-id@example.com", "second body"));

        service.recordImport(first, target, new MailImportResponse("dest-1", "thread-1"));

        assertFalse(service.alreadyImported(second, target));
    }

    @Test
    void sanitizedImportKeepsOriginalMimeIdentityAndPreservesSourceOnDuplicateReplay() {
        InMemoryImportedMessageRepository repository = new InMemoryImportedMessageRepository();
        MimeHashService mimeHashService = new MimeHashService();
        ImportDeduplicationService service = new ImportDeduplicationService(repository, mimeHashService);
        ImapAppendDestinationTarget target = destination("user-destination:7", "first@example.com");
        FetchedMessage original = message("source-1", "source-1:uid:10", "original body");

        service.recordImport(
                original,
                target,
                new MailImportResponse("dest-1", "thread-1", List.of("malware.exe")));

        ImportDeduplicationService.DuplicateStatus duplicate = service.duplicateStatus(original, target);
        assertTrue(duplicate.alreadyImported());
        assertTrue(duplicate.preserveSourceOriginal());
        assertTrue(repository.importedMessages.getFirst().contentSanitized);
        assertTrue(repository.importedMessages.getFirst().rawSha256.equals(
                mimeHashService.sha256Hex(original.rawMessage())));
    }

    private ImportDeduplicationService service() {
        ImportDeduplicationService service = new ImportDeduplicationService();
        service.importedMessageRepository = new InMemoryImportedMessageRepository();
        service.mimeHashService = new MimeHashService();
        return service;
    }

    private FetchedMessage message(String sourceAccountId, String sourceMessageKey, String body) {
        byte[] raw = rawMessage(sourceMessageKey + "@example.com", body);
        return message(sourceAccountId, sourceMessageKey, sourceMessageKey + "@example.com", raw);
    }

    private FetchedMessage message(String sourceAccountId, String sourceMessageKey, String messageId, byte[] raw) {
        return new FetchedMessage(
                sourceAccountId,
                sourceMessageKey,
                Optional.of("<" + messageId + ">"),
                Instant.parse("2026-04-06T00:00:00Z"),
                raw);
    }

    private byte[] rawMessage(String messageId, String body) {
        return ("Subject: test\r\nMessage-ID: <" + messageId + ">\r\n\r\n" + body)
                .getBytes(StandardCharsets.UTF_8);
    }

    private ImapAppendDestinationTarget destination(String subjectKey, String username) {
        return new ImapAppendDestinationTarget(
                subjectKey,
                7L,
                "alice",
                UserMailDestinationConfigService.PROVIDER_CUSTOM,
                "imap.example.com",
                993,
                true,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                username,
                "secret",
                "INBOX");
    }

    private static final class InMemoryImportedMessageRepository extends ImportedMessageRepository {
        private final List<ImportedMessage> importedMessages = new ArrayList<>();

        @Override
        public Optional<ImportedMessage> findBySourceMessageKey(
                String destinationIdentityKey,
                String sourceAccountId,
                String sourceMessageKey) {
            return importedMessages.stream().filter(message ->
                    destinationIdentityKey.equals(message.destinationIdentityKey)
                            && sourceAccountId.equals(message.sourceAccountId)
                            && sourceMessageKey.equals(message.sourceMessageKey))
                    .findFirst();
        }

        @Override
        public Optional<ImportedMessage> findByRawSha256(String destinationIdentityKey, String rawSha256) {
            return importedMessages.stream().filter(message ->
                    destinationIdentityKey.equals(message.destinationIdentityKey)
                            && rawSha256.equals(message.rawSha256))
                    .findFirst();
        }

        @Override
        public void persist(ImportedMessage entity) {
            importedMessages.add(entity);
        }
    }
}
