package dev.inboxbridge.service.polling;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.inboxbridge.domain.FetchedMessage;

/** Separate a source outage from individual messages that should not delay other mail. */
final class SourceReadFailures {

    /** More failures than this in one folder point to the server. */
    static final int MAX_MESSAGE_FAILURES = 3;
    private final Map<String, FolderDownloads> folders = new HashMap<>();

    /** @param messages the fetched batch */
    SourceReadFailures(List<FetchedMessage> messages) {
        for (FetchedMessage message : messages) {
            FolderDownloads folder = folders.computeIfAbsent(folderName(message), ignored -> new FolderDownloads());
            if (message.readable()) {
                folder.works = true;
            } else if (!message.readFailure().connectionLost()) {
                folder.failures++;
            }
        }
    }

    /** Whether so many downloads failed in folders without any success that the source needs the normal cooldown. */
    boolean serverFailing() {
        return folders.values().stream().filter(folder -> !folder.works).mapToInt(folder -> folder.failures).sum()
                > MAX_MESSAGE_FAILURES;
    }

    private static String folderName(FetchedMessage message) {
        return message.folderName().orElse("");
    }

    private static final class FolderDownloads {
        private boolean works;
        private int failures;
    }
}
