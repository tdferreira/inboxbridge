package dev.inboxbridge.service.polling;

import java.time.Instant;
import java.util.Optional;

import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.MailDestinationTarget;
import dev.inboxbridge.dto.MailImportResponse;
import dev.inboxbridge.persistence.ImportedMessage;
import dev.inboxbridge.persistence.ImportedMessageRepository;
import dev.inboxbridge.service.destination.DestinationIdentityKeys;
import dev.inboxbridge.service.mail.MimeHashService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

@ApplicationScoped
public class ImportDeduplicationService {

    @Inject
    ImportedMessageRepository importedMessageRepository;

    @Inject
    MimeHashService mimeHashService;

    public ImportDeduplicationService() {
    }

    public ImportDeduplicationService(
            ImportedMessageRepository importedMessageRepository,
            MimeHashService mimeHashService) {
        this.importedMessageRepository = importedMessageRepository;
        this.mimeHashService = mimeHashService;
    }

    @Transactional
    public boolean alreadyImported(FetchedMessage message, MailDestinationTarget target) {
        return findMatchingImport(message, target, mimeHashService.sha256Hex(message.rawMessage())).isPresent();
    }

    @Transactional
    public DuplicateStatus duplicateStatus(FetchedMessage message, MailDestinationTarget target) {
        if (importedMessageRepository == null) {
            return new DuplicateStatus(alreadyImported(message, target), false);
        }
        String rawSha256 = mimeHashService.sha256Hex(message.rawMessage());
        return findMatchingImport(message, target, rawSha256)
                .map(imported -> new DuplicateStatus(true, imported.contentSanitized
                        || !rawSha256.equals(imported.rawSha256)))
                .orElseGet(() -> new DuplicateStatus(false, false));
    }

    @Transactional
    public void recordImport(FetchedMessage message, MailDestinationTarget target, MailImportResponse importResponse) {
        ImportedMessage entity = new ImportedMessage();
        entity.sourceAccountId = message.sourceAccountId();
        entity.sourceMessageKey = message.sourceMessageKey();
        entity.messageIdHeader = normalizeMessageIdHeader(message.messageIdHeader().orElse(null));
        entity.rawSha256 = mimeHashService.sha256Hex(message.rawMessage());
        entity.destinationKey = target.subjectKey();
        entity.destinationIdentityKey = DestinationIdentityKeys.forTarget(target);
        entity.gmailMessageId = importResponse.destinationMessageId();
        entity.gmailThreadId = importResponse.destinationThreadId();
        entity.contentSanitized = importResponse.sanitized();
        entity.importedAt = Instant.now();
        importedMessageRepository.persist(entity);
    }

    // A sender can reuse a Message-ID for different content. Only the two database
    // uniqueness keys establish delivery, including when a message moves folders.
    private Optional<ImportedMessage> findMatchingImport(
            FetchedMessage message, MailDestinationTarget target, String rawSha256) {
        String destinationIdentityKey = DestinationIdentityKeys.forTarget(target);
        return importedMessageRepository.findBySourceMessageKey(
                destinationIdentityKey, message.sourceAccountId(), message.sourceMessageKey())
                .or(() -> importedMessageRepository.findByRawSha256(destinationIdentityKey, rawSha256));
    }

    private String normalizeMessageIdHeader(String messageIdHeader) {
        if (messageIdHeader == null) {
            return null;
        }
        String trimmed = messageIdHeader.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.length() > 2) {
            String unwrapped = trimmed.substring(1, trimmed.length() - 1).trim();
            return unwrapped.isEmpty() ? null : unwrapped;
        }
        return trimmed;
    }

    public record DuplicateStatus(
            boolean alreadyImported,
            boolean preserveSourceOriginal) {
    }
}
