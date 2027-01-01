package dev.inboxbridge.service.mail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.eclipse.angus.mail.pop3.POP3Folder;

import dev.inboxbridge.domain.ImapCheckpoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.UIDFolder;
import jakarta.mail.search.FlagTerm;

/**
 * Encapsulates checkpoint-aware candidate message selection so polling can keep
 * its folder iteration logic separate from resume-window heuristics.
 */
@ApplicationScoped
public class MailSourceCheckpointSelector {

    public Message[] selectImapCandidateMessages(
            Optional<ImapCheckpoint> checkpoint,
            boolean unreadOnly,
            int fetchWindow,
            Folder folder) throws MessagingException {
        Message[] checkpointMessages = selectMessagesFromCheckpoint(folder, checkpoint, unreadOnly, fetchWindow);
        if (checkpointMessages != null) {
            return checkpointMessages;
        }
        return unreadOnly
                ? trimTailMessages(folder.search(new FlagTerm(new Flags(Flags.Flag.SEEN), false)), fetchWindow)
                : selectTailMessages(folder, fetchWindow);
    }

    public Message[] selectPop3CandidateMessages(
            Optional<String> checkpoint,
            int fetchWindow,
            Folder folder) throws MessagingException {
        Message[] checkpointMessages = selectMessagesFromPopCheckpoint(folder, checkpoint, fetchWindow);
        if (checkpointMessages != null) {
            return checkpointMessages;
        }
        return selectTailMessages(folder, fetchWindow);
    }

    private Message[] selectMessagesFromCheckpoint(
            Folder folder,
            Optional<ImapCheckpoint> checkpoint,
            boolean unreadOnly, int fetchWindow) throws MessagingException {
        if (checkpoint.isEmpty()) {
            return null;
        }
        if (!(folder instanceof UIDFolder uidFolder)) {
            return null;
        }
        Long uidValidity = resolveUidValidity(folder);
        if (uidValidity == null || !uidValidity.equals(checkpoint.get().uidValidity())) {
            return null;
        }
        long startUid = checkpoint.get().lastSeenUid() == null ? -1L : checkpoint.get().lastSeenUid();
        if (startUid < 0L) {
            return null;
        }
        // Sequence numbers are only used to locate the lower bound within this open folder.
        // A UID range ending in "*" may return the previous final UID even when no new mail exists.
        int count = folder.getMessageCount();
        int low = 1;
        int high = count + 1;
        while (low < high) {
            int mid = low + (high - low) / 2;
            long uid = uidFolder.getUID(folder.getMessage(mid));
            if (uid <= 0) throw new MessagingException("Invalid mailbox identity");
            if (uid <= startUid) low = mid + 1;
            else high = mid;
        }
        if (low > count) return new Message[0];
        int end = Math.min(count, low + pageSize(fetchWindow) - 1);
        Message[] messages = folder.getMessages(low, end);
        if (!unreadOnly || messages.length == 0) {
            return messages;
        }
        List<Message> unreadMessages = new ArrayList<>();
        for (Message message : messages) {
            if (!message.isSet(Flags.Flag.SEEN)) {
                unreadMessages.add(message);
            }
        }
        while (end < count && unreadMessages.isEmpty()) {
            int start = end + 1;
            end = Math.min(count, end + pageSize(fetchWindow));
            for (Message message : folder.getMessages(start, end)) {
                if (!message.isSet(Flags.Flag.SEEN)) unreadMessages.add(message);
            }
        }
        return unreadMessages.toArray(Message[]::new);
    }

    private Message[] selectMessagesFromPopCheckpoint(Folder folder, Optional<String> checkpoint, int fetchWindow) throws MessagingException {
        if (checkpoint.isEmpty() || !(folder instanceof POP3Folder pop3Folder)) {
            return null;
        }
        int count = folder.getMessageCount();
        if (count <= 0) {
            return new Message[0];
        }
        for (int index = count; index > 0; index--) {
            String uidl = pop3Folder.getUID(folder.getMessage(index));
            if (uidl == null || uidl.isBlank()) throw new MessagingException("Missing UIDL");
            if (checkpoint.get().equals(uidl)) {
                return index == count ? new Message[0] : folder.getMessages(index + 1,
                        Math.min(count, index + pageSize(fetchWindow)));
            }
        }
        // A removed anchor is ambiguous. Replay from the oldest surviving item with destination dedupe.
        return folder.getMessages(1, Math.min(count, pageSize(fetchWindow)));
    }

    private int pageSize(int fetchWindow) {
        return Math.clamp(fetchWindow, 1, 200);
    }

    private Message[] selectTailMessages(Folder folder, int fetchWindow) throws MessagingException {
        int count = folder.getMessageCount();
        if (count == 0) {
            return new Message[0];
        }
        int normalizedFetchWindow = pageSize(fetchWindow);
        int start = Math.max(1, count - normalizedFetchWindow + 1);
        return folder.getMessages(start, count);
    }

    private Message[] trimTailMessages(Message[] messages, int fetchWindow) {
        int normalizedFetchWindow = pageSize(fetchWindow);
        if (messages.length <= normalizedFetchWindow) {
            return messages;
        }
        return Arrays.copyOfRange(messages, messages.length - normalizedFetchWindow, messages.length);
    }

    private Long resolveUidValidity(Folder folder) {
        if (folder instanceof UIDFolder uidFolder) {
            try {
                return uidFolder.getUIDValidity();
            } catch (MessagingException ignored) {
                return null;
            }
        }
        return null;
    }
}
