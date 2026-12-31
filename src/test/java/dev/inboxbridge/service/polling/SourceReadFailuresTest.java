package dev.inboxbridge.service.polling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.MessageReadFailure;

class SourceReadFailuresTest {

    private static final MessageReadFailure REFUSED = new MessageReadFailure("refused", false);
    private static final MessageReadFailure LOST = new MessageReadFailure("lost", true);

    @Test
    void fewFailuresInAWorkingFolderCountAtTheNormalPace() {
        List<FetchedMessage> messages = new ArrayList<>(failed("INBOX", 3));
        messages.add(message("INBOX", null));
        SourceReadFailures failures = new SourceReadFailures(messages);

        assertEquals(Optional.of(SourceReadFailures.ATTEMPT_SPACING), failures.attemptSpacing(messages.getFirst()));
        assertFalse(failures.serverFailing());
    }

    @Test
    void manyFailuresInAWorkingFolderCountSlowlyWithoutDelayingNewMail() {
        List<FetchedMessage> messages = new ArrayList<>(failed("INBOX", 4));
        messages.add(message("INBOX", null));
        SourceReadFailures failures = new SourceReadFailures(messages);

        assertEquals(Optional.of(SourceReadFailures.ATTEMPT_SPACING_FOR_MANY), failures.attemptSpacing(messages.getFirst()));
        assertFalse(failures.serverFailing());
    }

    @Test
    void nothingCountsWhenNoDownloadWorks() {
        List<FetchedMessage> few = failed("INBOX", 3);
        SourceReadFailures fewFailures = new SourceReadFailures(few);
        assertEquals(Optional.empty(), fewFailures.attemptSpacing(few.getFirst()));
        assertFalse(fewFailures.serverFailing(), "A few waiting messages keep the normal poll interval");

        List<FetchedMessage> many = failed("INBOX", 4);
        SourceReadFailures manyFailures = new SourceReadFailures(many);
        assertEquals(Optional.empty(), manyFailures.attemptSpacing(many.getFirst()));
        assertTrue(manyFailures.serverFailing());
    }

    @Test
    void foldersAreJudgedSeparatelyAndLostConnectionsAreNotCounted() {
        FetchedMessage archive = message("Archive", REFUSED);
        FetchedMessage inbox = message("INBOX", REFUSED);
        FetchedMessage withoutFolder = new FetchedMessage("source", "key", Optional.empty(), Instant.EPOCH, new byte[0]);
        List<FetchedMessage> messages = new ArrayList<>(List.of(message("INBOX", null), inbox, archive, withoutFolder));
        messages.addAll(java.util.Collections.nCopies(5, message("INBOX", LOST)));
        SourceReadFailures failures = new SourceReadFailures(messages);

        assertEquals(Optional.empty(), failures.attemptSpacing(archive));
        assertEquals(Optional.of(SourceReadFailures.ATTEMPT_SPACING), failures.attemptSpacing(inbox));
        assertFalse(failures.serverFailing());
    }

    private static List<FetchedMessage> failed(String folder, int count) {
        return java.util.stream.IntStream.range(0, count).mapToObj(ignored -> message(folder, REFUSED)).toList();
    }

    private static FetchedMessage message(String folder, MessageReadFailure failure) {
        return new FetchedMessage("source", "key", Optional.empty(), Instant.EPOCH, Optional.of(folder), 1L, 1L, null, new byte[0], failure);
    }
}
