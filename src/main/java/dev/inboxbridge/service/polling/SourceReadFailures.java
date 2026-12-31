package dev.inboxbridge.service.polling;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import dev.inboxbridge.domain.FetchedMessage;

/**
 * Decides how fast failed downloads use up the attempts of a message. A few failures in a folder that delivers other
 * messages are caused by those messages. More failures can be a server problem, so giving up then takes a day.
 */
final class SourceReadFailures {

    /** More failures than this in one folder point to the server. */
    static final int MAX_MESSAGE_FAILURES = 3;
    static final Duration ATTEMPT_SPACING = Duration.ofMinutes(4);
    static final Duration ATTEMPT_SPACING_FOR_MANY = Duration.ofHours(6);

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

    /** The minimum time between two attempts that count, or empty when the folder delivered nothing and none count. */
    Optional<Duration> attemptSpacing(FetchedMessage message) {
        FolderDownloads folder = folders.get(folderName(message));
        if (!folder.works) {
            return Optional.empty();
        }
        return Optional.of(folder.failures > MAX_MESSAGE_FAILURES ? ATTEMPT_SPACING_FOR_MANY : ATTEMPT_SPACING);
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
