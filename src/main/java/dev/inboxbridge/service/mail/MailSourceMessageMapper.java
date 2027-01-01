package dev.inboxbridge.service.mail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.eclipse.angus.mail.iap.Response;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.BODY;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.pop3.POP3Folder;
import org.jboss.logging.Logger;

import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.MessageReadFailure;
import dev.inboxbridge.service.polling.PollCancellationService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.Folder;
import jakarta.mail.FolderClosedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.UIDFolder;
import org.eclipse.angus.mail.imap.protocol.UID;

/**
 * Materializes fetched source messages and keeps source-identity key handling
 * in one place so polling code does not need to know mail-protocol details.
 */
@ApplicationScoped
public class MailSourceMessageMapper {

    private static final Logger LOG = Logger.getLogger(MailSourceMessageMapper.class);

    @Inject
    MimeHashService mimeHashService;

    @Inject
    PollCancellationService pollCancellationService;

    /**
     * Downloads the messages. A message that cannot be downloaded completely stays in the result with a read
     * failure, so callers can see the gap and never move a checkpoint past it.
     */
    public List<FetchedMessage> toFetchedMessages(String sourceId, Folder folder, Message[] messages) {
        return toFetchedMessages(sourceId, folder, messages, MAX_BATCH_BYTES);
    }

    static final int MAX_BATCH_BYTES = 64 * 1024 * 1024;
    private static final int MAX_MESSAGE_BYTES = 32 * 1024 * 1024;

    List<FetchedMessage> toFetchedMessages(String sourceId, Folder folder, Message[] messages, int budget) {
        List<Message> sorted = new ArrayList<>(Arrays.asList(messages));
        if (!(folder instanceof POP3Folder)) {
            sorted.sort(Comparator.comparing(this::messageInstant));
        }

        String folderName = safeFolderName(folder);
        Long uidValidity = resolveUidValidity(folder);
        // Capture every identity first: message numbers are not reliable anymore after a reconnect.
        List<MessageMetadata> metadata = sorted.stream().map(this::captureMetadata).toList();
        if (folder instanceof IMAPFolder && !folder.isOpen()) {
            throw new IllegalStateException(
                    "Connection closed while listing messages from source " + sourceId,
                    new FolderClosedException(folder, "Connection closed while listing messages"));
        }

        List<FetchedMessage> fetchedMessages = new ArrayList<>();
        Exception firstFailure = null;
        int failedMessages = 0;
        boolean reopened = false;
        boolean connectionLost = false;
        boolean previousFailed = false;
        for (int index = 0; index < sorted.size(); index++) {
            Message message = sorted.get(index);
            MessageMetadata identity = metadata.get(index);
            Exception failure;
            if (connectionLost) {
                failure = firstFailure;
            } else {
                try {
                    if (folder != null && !folder.isOpen()) {
                        reopened = true;
                        connectionLost = !reopen(folder);
                        if (connectionLost) {
                            throw new FolderClosedException(folder, "Connection to the mailbox was lost");
                        }
                    }
                    byte[] raw = null;
                    Message current = reopened ? findAgain(folder, identity) : message;
                    if (current != null) {
                        try {
                            raw = downloadCompletely(folder, current, identity, budget);
                        } catch (MessagingException | IOException firstAttempt) {
                            LOG.debugf("Downloading message %s from source %s again", safeMessageNumber(message), sourceId);
                            if (previousFailed) {
                                // Two bad messages in a row point to the server: do not double its load.
                                throw firstAttempt;
                            }
                            if (folder != null && !folder.isOpen()) {
                                reopened = true;
                                connectionLost = !reopen(folder);
                            }
                            if (folder == null || connectionLost) {
                                throw firstAttempt;
                            }
                            current = findAgain(folder, identity);
                            raw = current == null ? null : downloadCompletely(folder, current, identity, budget);
                        }
                    }
                    if (raw == null) {
                        throw new MessagingException("Source identity unavailable");
                    }
                    budget -= raw.length;
                    String sha = mimeHashService().sha256Hex(raw);
                    fetchedMessages.add(fetchedMessage(sourceId, folderName, uidValidity, identity, sha, raw, null));
                    previousFailed = false;
                    continue;
                } catch (MessagingException | IOException e) {
                    failure = e;
                    previousFailed = true;
                    LOG.warnf("Skipping message %s from source %s after materialization failure",
                            safeMessageNumber(message),
                            sourceId);
                }
            }
            failedMessages++;
            if (firstFailure == null) {
                firstFailure = failure;
            }
            String reason = connectionLost ? "connection_lost" : "incomplete_message";
            byte[] nothing = new byte[0];
            fetchedMessages.add(fetchedMessage(sourceId, folderName, uidValidity, identity,
                    mimeHashService().sha256Hex(nothing), nothing, new MessageReadFailure(reason, connectionLost)));
        }
        if (connectionLost && failedMessages == fetchedMessages.size()) {
            throw new IllegalStateException("I/O error while downloading source mail");
        }
        if (failedMessages > 0) {
            LOG.warnf(
                    "Skipped %d message(s) from source %s because they could not be materialized",
                    failedMessages,
                    sourceId);
        }
        return fetchedMessages;
    }

    private FetchedMessage fetchedMessage(
            String sourceId,
            String folderName,
            Long uidValidity,
            MessageMetadata identity,
            String sha,
            byte[] raw,
            MessageReadFailure readFailure) {
        return new FetchedMessage(
                sourceId,
                resolveSourceMessageKey(sourceId, identity, sha),
                Optional.ofNullable(identity.messageId()),
                identity.instant(),
                Optional.ofNullable(folderName),
                uidValidity,
                identity.uid(),
                identity.popUidl(),
                raw,
                readFailure);
    }

    public List<FetchedMessage> toFetchedMessages(String sourceId, Message[] messages) {
        return toFetchedMessages(sourceId, inferredFolder(messages), messages);
    }

    public Message resolveSourceMessage(Folder folder, FetchedMessage message) throws MessagingException {
        if (!message.readable() || !(folder instanceof UIDFolder ids)
                || message.uid() == null || message.uid() <= 0 || message.uidValidity() == null
                || message.uidValidity() <= 0 || ids.getUIDValidity() != message.uidValidity()
                || !message.folderName().filter(folder.getFullName()::equals).isPresent()
                || !imapSourceMessageKey(message.sourceAccountId(), folder.getFullName(), message.uidValidity(),
                        message.uid()).equals(message.sourceMessageKey())) {
            return null;
        }
        Message current = ids.getMessageByUID(message.uid());
        return current != null && !current.isExpunged() && ids.getUID(current) == message.uid() ? current : null;
    }

    String imapSourceMessageKey(String sourceId, String folderName, Long uidValidity, long uid) {
        if (folderName != null && !folderName.isBlank() && uidValidity != null && uidValidity > 0L) {
            return sourceId + ":imap-folder-uid:" + encodeFolderName(folderName) + ":" + uidValidity + ":" + uid;
        }
        if (uidValidity != null && uidValidity > 0L) {
            return sourceId + ":imap-uid:" + uidValidity + ":" + uid;
        }
        return sourceId + ":uid:" + uid;
    }

    Long extractImapUidFromSourceKey(FetchedMessage message) {
        String sourceMessageKey = message.sourceMessageKey();
        if (sourceMessageKey == null) {
            return null;
        }
        String imapFolderUidPrefix = message.sourceAccountId() + ":imap-folder-uid:";
        if (sourceMessageKey.startsWith(imapFolderUidPrefix)) {
            int separatorIndex = sourceMessageKey.lastIndexOf(':');
            if (separatorIndex > imapFolderUidPrefix.length()) {
                try {
                    return Long.parseLong(sourceMessageKey.substring(separatorIndex + 1));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
        String imapUidPrefix = message.sourceAccountId() + ":imap-uid:";
        if (sourceMessageKey.startsWith(imapUidPrefix)) {
            int separatorIndex = sourceMessageKey.lastIndexOf(':');
            if (separatorIndex > imapUidPrefix.length()) {
                try {
                    return Long.parseLong(sourceMessageKey.substring(separatorIndex + 1));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
        String legacyUidPrefix = message.sourceAccountId() + ":uid:";
        if (!sourceMessageKey.startsWith(legacyUidPrefix)) {
            return null;
        }
        try {
            return Long.parseLong(sourceMessageKey.substring(legacyUidPrefix.length()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private MessageMetadata captureMetadata(Message message) {
        Long uid = null;
        String popUidl = null;
        String messageId = null;
        try {
            if (message.getFolder() instanceof UIDFolder uidFolder) {
                long resolved = uidFolder.getUID(message);
                if (resolved > 0) {
                    uid = resolved;
                }
            }
        } catch (MessagingException e) {
            LOG.debugf("Unable to resolve UID for message %s", safeMessageNumber(message));
        }
        try {
            if (message.getFolder() instanceof POP3Folder pop3Folder) {
                popUidl = pop3Folder.getUID(message);
            }
        } catch (MessagingException e) {
            LOG.debugf("Unable to resolve POP UIDL for message %s", safeMessageNumber(message));
        }
        try {
            messageId = firstHeader(message, "Message-ID");
        } catch (MessagingException e) {
            LOG.debugf("Unable to resolve Message-ID for message %s", safeMessageNumber(message));
        }
        return new MessageMetadata(uid, resolveUidValidity(message.getFolder()), popUidl, messageId, messageInstant(message), safeFolderName(message.getFolder()));
    }

    private String resolveSourceMessageKey(String sourceId, MessageMetadata metadata, String sha) {
        if (metadata.uid() != null && metadata.uid() > 0) {
            return imapSourceMessageKey(sourceId, metadata.folderName(), metadata.uidValidity(), metadata.uid());
        }
        if (metadata.popUidl() != null && !metadata.popUidl().isBlank()) {
            return sourceId + ":uidl:" + metadata.popUidl();
        }
        if (metadata.messageId() != null && !metadata.messageId().isBlank()) {
            return sourceId + ":message-id:" + metadata.messageId();
        }
        return mimeHashService().fallbackMessageKey(sourceId, sha);
    }

    private String encodeFolderName(String folderName) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(folderName.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] downloadCompletely(Folder folder, Message message, MessageMetadata identity, int budget)
            throws MessagingException, IOException {
        if (folder instanceof IMAPFolder imap && (identity.uid() == null || identity.uidValidity() == null
                || identity.uidValidity() <= 0 || identity.uidValidity() != imap.getUIDValidity()
                || identity.uid() != imap.getUID(message))) {
            throw new MessagingException("Unverified IMAP identity");
        }
        if (folder instanceof POP3Folder pop && (identity.popUidl() == null || identity.popUidl().isBlank()
                || !identity.popUidl().equals(pop.getUID(message)))) {
            throw new MessagingException("Unverified POP3 identity");
        }
        int limit = Math.min(budget, MAX_MESSAGE_BYTES);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        message.writeTo(new java.io.OutputStream() {
            @Override
            public void write(int value) throws IOException {
                if (bytes.size() >= limit) throw new IOException("Message limit");
                bytes.write(value);
            }

            @Override
            public void write(byte[] buffer, int offset, int length) throws IOException {
                if (length > limit - bytes.size()) throw new IOException("Message limit");
                bytes.write(buffer, offset, length);
            }
        });
        byte[] raw = bytes.toByteArray();
        if (raw.length == 0) throw new IOException("Empty message");
        if (folder instanceof IMAPFolder imap) {
            requireComplete(imap, identity.uid(), raw);
        }
        return raw;
    }

    // Even an exact RFC822.SIZE may coincide with the last successful partial read.
    private void requireComplete(IMAPFolder folder, long uid, byte[] raw) throws MessagingException, IOException {
        boolean complete = Boolean.TRUE.equals(folder.doCommand(protocol -> {
            Response[] responses = protocol.command("UID FETCH " + uid + " (BODY.PEEK[]<" + raw.length + ".1>)", null);
            if (responses == null || responses.length == 0) return false;
            protocol.notifyResponseHandlers(responses);
            protocol.handleResult(responses[responses.length - 1]);
            boolean found = false;
            for (Response response : responses) {
                if (!(response instanceof FetchResponse fetch)) continue;
                UID returned = null;
                for (int i = 0; i < fetch.getItemCount(); i++) {
                    if (fetch.getItem(i) instanceof UID item) {
                        if (returned != null) return false;
                        returned = item;
                    }
                }
                for (int i = 0; i < fetch.getItemCount(); i++) {
                    if (!(fetch.getItem(i) instanceof BODY body)) continue;
                    if (found || returned == null || returned.uid != uid || !"".equals(body.getSection())
                            || body.getByteArray() == null) return false;
                    var data = body.getByteArray();
                    // A server ignoring the offset must return exactly the original bytes.
                    if (body.getOrigin() == -1) {
                        if (data.getCount() != raw.length || !Arrays.equals(raw, 0, raw.length,
                                data.getBytes(), data.getStart(), data.getStart() + data.getCount())) return false;
                    } else if (body.getOrigin() != raw.length || data.getCount() != 0) {
                        return false;
                    }
                    found = true;
                }
            }
            return found;
        }));
        if (!complete) throw new IOException("Incomplete IMAP download");
    }

    private boolean reopen(Folder folder) {
        if (pollStopped()) {
            return false;
        }
        try {
            folder.open(Folder.READ_ONLY);
            return !pollStopped();
        } catch (MessagingException | IllegalStateException reopenFailure) {
            LOG.warn("Unable to reopen source folder");
            return false;
        }
    }

    /** A stopped poll closed the folder on purpose. */
    private boolean pollStopped() {
        return pollCancellationService != null && pollCancellationService.isCurrentPollCancelled();
    }

    private Message findAgain(Folder folder, MessageMetadata identity) throws MessagingException {
        if (pollStopped()) throw new MessagingException("Poll cancelled");
        if (folder instanceof IMAPFolder imap && identity.uid() != null && identity.uidValidity() != null
                && identity.uidValidity() > 0 && identity.uidValidity() == imap.getUIDValidity()) {
            return imap.getMessageByUID(identity.uid());
        }
        if (folder instanceof POP3Folder pop && identity.popUidl() != null && !identity.popUidl().isBlank()) {
            Message found = null;
            int count = pop.getMessageCount();
            for (int i = 1; i <= count; i++) {
                Message candidate = pop.getMessage(i);
                if (identity.popUidl().equals(pop.getUID(candidate))) {
                    if (found != null) throw new MessagingException("Ambiguous UIDL");
                    found = candidate;
                }
            }
            return found;
        }
        throw new MessagingException("Source identity unavailable");
    }

    private Folder inferredFolder(Message[] messages) {
        if (messages == null || messages.length == 0) {
            return null;
        }
        return messages[0].getFolder();
    }

    private String firstHeader(Message message, String name) throws MessagingException {
        String[] values = message.getHeader(name);
        if (values == null || values.length == 0) {
            return null;
        }
        return values[0];
    }

    private String safeFolderName(Folder folder) {
        return folder == null ? null : folder.getFullName();
    }

    private Long resolveUidValidity(Folder folder) {
        if (folder instanceof IMAPFolder imapFolder) {
            try {
                return imapFolder.getUIDValidity();
            } catch (MessagingException ignored) {
                return null;
            }
        }
        return null;
    }

    private int safeMessageNumber(Message message) {
        try {
            return message.getMessageNumber();
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    private Instant messageInstant(Message message) {
        try {
            if (message.getReceivedDate() != null) {
                return message.getReceivedDate().toInstant();
            }
            if (message.getSentDate() != null) {
                return message.getSentDate().toInstant();
            }
            return Instant.EPOCH;
        } catch (MessagingException e) {
            return Instant.EPOCH;
        }
    }

    private MimeHashService mimeHashService() {
        if (mimeHashService == null) {
            mimeHashService = new MimeHashService();
        }
        return mimeHashService;
    }

    private record MessageMetadata(Long uid, Long uidValidity, String popUidl, String messageId, Instant instant, String folderName) {
    }
}
