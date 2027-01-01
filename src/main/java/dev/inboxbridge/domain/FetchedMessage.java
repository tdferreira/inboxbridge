package dev.inboxbridge.domain;

import java.time.Instant;
import java.util.Optional;

public record FetchedMessage(
        String sourceAccountId,
        String sourceMessageKey,
        Optional<String> messageIdHeader,
        Instant messageInstant,
        Optional<String> folderName,
        Long uidValidity,
        Long uid,
        String popUidl,
        byte[] rawMessage,
        MessageReadFailure readFailure) {

    public FetchedMessage(
            String sourceAccountId,
            String sourceMessageKey,
            Optional<String> messageIdHeader,
            Instant messageInstant,
            Optional<String> folderName,
            Long uidValidity,
            Long uid,
            String popUidl,
            byte[] rawMessage) {
        this(sourceAccountId, sourceMessageKey, messageIdHeader, messageInstant, folderName, uidValidity, uid, popUidl, rawMessage, null);
    }

    public FetchedMessage(
            String sourceAccountId,
            String sourceMessageKey,
            Optional<String> messageIdHeader,
            Instant messageInstant,
            byte[] rawMessage) {
        this(sourceAccountId, sourceMessageKey, messageIdHeader, messageInstant, Optional.empty(), null, null, null, rawMessage);
    }

    /** False when the message was found but could not be downloaded; it must not be imported or changed. */
    public boolean readable() {
        return readFailure == null;
    }
}
