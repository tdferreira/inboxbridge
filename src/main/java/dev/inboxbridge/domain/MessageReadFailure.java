package dev.inboxbridge.domain;

/**
 * Explains why a source message could not be downloaded completely.
 *
 * @param reason technical reason without message content
 * @param connectionLost whether the mailbox connection was gone, so the message itself may be fine
 */
public record MessageReadFailure(String reason, boolean connectionLost) {
}
