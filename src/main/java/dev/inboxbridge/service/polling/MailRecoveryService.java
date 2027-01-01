package dev.inboxbridge.service.polling;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.persistence.PendingMail;
import dev.inboxbridge.persistence.SourceImapCheckpointRepository;
import dev.inboxbridge.service.destination.DestinationIdentityKeys;
import dev.inboxbridge.service.oauth.SourceGrant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

/** Advance the discovery cursor only in the same commit that reserves every unfinished identity. */
@ApplicationScoped
@Transactional
public class MailRecoveryService {
    private static final String SCOPE = "sourceId = ?1 and mailboxScope = ?2";
    private static final String FOLDER = SCOPE + " and folderName = ?3 and generation = ?4";
    private static final String ITEM = FOLDER + " and itemKey = ?5";

    @Inject
    SourcePollingStateService state;

    @Inject
    SourceImapCheckpointRepository checkpoints;

    static String scope(RuntimeEmailAccount source) {
        return SourceGrant.digest(source.ownerKind(), source.ownerUserId(), source.protocol(), source.host(),
                source.port(), source.username(), DestinationIdentityKeys.forTarget(source.destination()));
    }

    public long count(RuntimeEmailAccount source) {
        return source.destination() == null ? 0 : PendingMail.count(SCOPE, source.id(), scope(source));
    }

    public boolean due(RuntimeEmailAccount source, Instant now) {
        if (source.destination() == null) return false;
        String scope = scope(source);
        if (PendingMail.count(SCOPE + " and retryAt <= ?3", source.id(), scope, now) > 0) return true;
        return checkpoints.listBySourceIds(List.of(source.id())).stream()
                .anyMatch(row -> scope.equals(row.continuationScope) && source.sourceFolders().contains(row.folderName));
    }

    public void retryNow(RuntimeEmailAccount source) {
        PendingMail.update("retryAt = ?3 where " + SCOPE, source.id(), scope(source), Instant.now());
    }

    public void remove(String sourceId) {
        PendingMail.delete("sourceId", sourceId);
        checkpoints.update("continuationScope = null where sourceId = ?1", sourceId);
    }

    public void rename(String from, String to) {
        PendingMail.update("sourceId = ?1 where sourceId = ?2", to, from);
    }

    static Duration retryDelay(int attempts) {
        return Duration.ofMinutes(Math.min(360L, 4L << Math.clamp(attempts - 1, 0, 7)));
    }

    // Select a bounded retry slice alongside fresh mail. Reserve before any download or delivery.
    public List<String> reserve(RuntimeEmailAccount source, String folder, long generation,
            List<String> fresh, int limit, Instant now) {
        return reserve(source, folder, generation, fresh, limit, now, false);
    }

    public List<String> reserve(RuntimeEmailAccount source, String folder, long generation,
            List<String> fresh, int limit, Instant now, boolean more) {
        String scope = scope(source);
        List<String> selected = new ArrayList<>();
        List<PendingMail> due = PendingMail.<PendingMail>find(FOLDER
                + " and retryAt <= ?5 order by retryAt, id", source.id(), scope, folder, generation, now)
                .page(0, Math.min(16, limit)).list();
        for (PendingMail row : due) {
            row.attempts = Math.min(row.attempts + 1, 32);
            row.retryAt = now.plus(retryDelay(row.attempts));
            selected.add(row.itemKey);
        }
        for (String key : fresh) {
            if (key == null || key.isBlank() || key.length() > 255) {
                throw new IllegalStateException("Mailbox identity unavailable");
            }
            if (PendingMail.count(ITEM, source.id(), scope, folder, generation, key) > 0) continue;
            PendingMail row = new PendingMail();
            row.sourceId = source.id();
            row.mailboxScope = scope;
            row.folderName = folder;
            row.generation = generation;
            row.itemKey = key;
            row.attempts = 1;
            row.retryAt = now.plus(retryDelay(1));
            row.persist();
            selected.add(key);
        }
        if (!fresh.isEmpty()) {
            String destination = DestinationIdentityKeys.forTarget(source.destination());
            if (generation == 0) {
                state.recordPopCheckpoint(source.id(), destination, fresh.getLast(), now);
            } else {
                state.recordImapCheckpoint(source.id(), destination, folder, generation, Long.valueOf(fresh.getLast()), now);
            }
        }
        if (generation > 0) {
            checkpoints.findByScope(source.id(), DestinationIdentityKeys.forTarget(source.destination()), folder)
                    .ifPresent(row -> row.continuationScope = more ? scope : null);
            // Old UIDs can never identify mail in the new generation. Keep the pending record
            // visible but avoid triggering a poll every interval for an unreachable identity.
            PendingMail.update("retryAt = ?5 where " + SCOPE
                    + " and folderName = ?3 and generation <> ?4 and retryAt <= ?6",
                    source.id(), scope, folder, generation, now.plus(Duration.ofHours(6)), now);
        }
        return selected;
    }

    public void complete(RuntimeEmailAccount source, FetchedMessage message) {
        if (!message.readable()) throw new IllegalArgumentException("Unfinished download");
        PendingMail.delete(ITEM, source.id(), scope(source), message.folderName().orElse("INBOX"),
                message.uidValidity() == null ? 0L : message.uidValidity(),
                message.uid() == null ? message.popUidl() : message.uid().toString());
    }
}
