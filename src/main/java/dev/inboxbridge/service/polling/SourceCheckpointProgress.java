package dev.inboxbridge.service.polling;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import dev.inboxbridge.domain.FetchedMessage;

/**
 * Finds how far a source checkpoint may advance. Messages are imported by date, while a checkpoint is a mailbox
 * position, so it may only move to the last message before the first unfinished one in the same folder.
 */
final class SourceCheckpointProgress {

    private final Map<String, FolderProgress> folders = new LinkedHashMap<>();
    private final Set<FetchedMessage> finished = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * @param messages the fetched batch, including messages that could not be read
     * @param orderedByUid true for IMAP; POP3 batches are already in mailbox order
     */
    SourceCheckpointProgress(List<FetchedMessage> messages, boolean orderedByUid) {
        for (FetchedMessage message : messages) {
            folders.computeIfAbsent(folderKey(message), ignored -> new FolderProgress()).messages.add(message);
        }
        if (orderedByUid) {
            folders.values().forEach(folder -> folder.messages.sort(
                    Comparator.comparing(FetchedMessage::uid, Comparator.nullsFirst(Comparator.naturalOrder()))));
        }
    }

    /** Marks a message as finished and returns the new safe checkpoint when it advanced. */
    Optional<FetchedMessage> finish(FetchedMessage message) {
        finished.add(message);
        FolderProgress folder = folders.get(folderKey(message));
        int before = folder.next;
        while (folder.next < folder.messages.size() && finished.contains(folder.messages.get(folder.next))) {
            folder.next++;
        }
        return folder.next == before ? Optional.empty() : Optional.of(folder.messages.get(folder.next - 1));
    }

    /** The first unfinished message of every folder that is not complete. */
    List<FetchedMessage> firstUnfinished() {
        List<FetchedMessage> result = new ArrayList<>();
        for (FolderProgress folder : folders.values()) {
            if (folder.next < folder.messages.size()) {
                result.add(folder.messages.get(folder.next));
            }
        }
        return result;
    }

    private String folderKey(FetchedMessage message) {
        return message.folderName().orElse("");
    }

    private static final class FolderProgress {
        private final List<FetchedMessage> messages = new ArrayList<>();
        private int next;
    }
}
