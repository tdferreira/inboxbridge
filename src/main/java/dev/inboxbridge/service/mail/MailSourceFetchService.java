package dev.inboxbridge.service.mail;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourceMailboxFolders;
import dev.inboxbridge.service.destination.DestinationIdentityKeys;
import dev.inboxbridge.service.polling.PollCancellationService;
import dev.inboxbridge.service.polling.SourcePollingStateService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.FetchProfile;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;

/**
 * Owns source mailbox fetch execution so MailSourceClient can stay focused on
 * high-level coordination while protocol fetch details evolve independently.
 */
@ApplicationScoped
public class MailSourceFetchService {

    @Inject
    dev.inboxbridge.service.polling.MailRecoveryService recovery;

    private final MailSessionFactory mailSessionFactory;
    private final MailSourceConnectionService mailSourceConnectionService;
    private final MailSourceCheckpointSelector mailSourceCheckpointSelector;
    private final MailSourceMessageMapper mailSourceMessageMapper;
    private final SourcePollingStateService sourcePollingStateService;
    private final PollCancellationService pollCancellationService;

    @Inject
    MailSourceFetchService(
            MailSessionFactory mailSessionFactory,
            MailSourceConnectionService mailSourceConnectionService,
            MailSourceCheckpointSelector mailSourceCheckpointSelector,
            MailSourceMessageMapper mailSourceMessageMapper,
            SourcePollingStateService sourcePollingStateService,
            PollCancellationService pollCancellationService) {
        this.mailSessionFactory = mailSessionFactory;
        this.mailSourceConnectionService = mailSourceConnectionService;
        this.mailSourceCheckpointSelector = mailSourceCheckpointSelector;
        this.mailSourceMessageMapper = mailSourceMessageMapper;
        this.sourcePollingStateService = sourcePollingStateService;
        this.pollCancellationService = pollCancellationService;
    }

    public List<FetchedMessage> fetch(InboxBridgeConfig.Source source, int fetchWindow) {
        return switch (source.protocol()) {
            case IMAP -> fetchImap(source, fetchWindow);
            case POP3 -> fetchPop3(source, fetchWindow);
        };
    }

    public List<FetchedMessage> fetch(RuntimeEmailAccount bridge, int fetchWindow) {
        return switch (bridge.protocol()) {
            case IMAP -> fetchImap(bridge, fetchWindow);
            case POP3 -> fetchPop3(bridge, fetchWindow);
        };
    }

    private List<FetchedMessage> fetchImap(InboxBridgeConfig.Source source, int fetchWindow) {
        requireSupportedAuth(source);
        Session session = mailSessionFactory.sourceImapSession(source);
        Store store = null;
        try {
            store = session.getStore(mailSessionFactory.imapStoreProtocol(source.tls()));
            registerStore(store);
            mailSourceConnectionService.connectStore(store, source);
            return fetchImapMessages(
                    null, source.id(),
                    null,
                    SourceMailboxFolders.forSource(source.protocol(), source.folder()),
                    source.unreadOnly(),
                    fetchWindow,
                    store);
        } catch (MessagingException e) {
            throw new IllegalStateException("Failed to fetch IMAP mail for source " + source.id(), e);
        } finally {
            closeQuietly(store);
        }
    }

    private List<FetchedMessage> fetchImap(RuntimeEmailAccount bridge, int fetchWindow) {
        requireSupportedAuth(bridge);
        Session session = mailSessionFactory.sourceImapSession(bridge);
        Store store = null;
        try {
            store = session.getStore(mailSessionFactory.imapStoreProtocol(bridge.tls()));
            registerStore(store);
            mailSourceConnectionService.connectStore(store, bridge);
            return fetchImapMessages(
                    bridge, bridge.id(),
                    destinationKeyFor(bridge),
                    bridge.sourceFolders(),
                    bridge.unreadOnly(),
                    fetchWindow,
                    store);
        } catch (MessagingException e) {
            throw new IllegalStateException("Failed to fetch IMAP mail for source " + bridge.id(), e);
        } finally {
            closeQuietly(store);
        }
    }

    private List<FetchedMessage> fetchImapMessages(
            RuntimeEmailAccount account, String sourceId,
            String destinationKey,
            List<String> folderNames,
            boolean unreadOnly,
            int fetchWindow,
            Store store) throws MessagingException {
        List<FetchedMessage> fetchedMessages = new ArrayList<>();
        int budget = MailSourceMessageMapper.MAX_BATCH_BYTES;
        for (String folderName : folderNames) {
            Folder folder = null;
            try {
                folder = store.getFolder(folderName);
                registerFolder(folder);
                if (!folder.exists()) {
                    throw new IllegalStateException("The mailbox path " + folderName + " does not exist on " + store.getURLName().getHost() + ".");
                }
                folder.open(Folder.READ_ONLY);
                Message[] candidateMessages = mailSourceCheckpointSelector.selectImapCandidateMessages(
                        sourcePollingStateService == null
                                ? Optional.empty()
                                : sourcePollingStateService.imapCheckpoint(sourceId, destinationKey, folderName),
                        unreadOnly,
                        fetchWindow,
                        folder);
                prefetchMessageMetadata(folder, candidateMessages);
                if (recovery != null && account != null && destinationKey != null) {
                    candidateMessages = reserve(account, folder, candidateMessages, fetchWindow);
                }
                List<FetchedMessage> batch = mailSourceMessageMapper.toFetchedMessages(sourceId, folder, candidateMessages, budget);
                fetchedMessages.addAll(batch);
                for (FetchedMessage item : batch) budget -= item.rawMessage().length;
            } finally {
                closeQuietly(folder);
            }
        }
        fetchedMessages.sort(Comparator.comparing(FetchedMessage::messageInstant));
        return fetchedMessages;
    }

    private List<FetchedMessage> fetchPop3(InboxBridgeConfig.Source source, int fetchWindow) {
        requireSupportedAuth(source);
        Session session = mailSessionFactory.sourcePop3Session(source);
        Store store = null;
        Folder folder = null;
        try {
            store = session.getStore(mailSessionFactory.pop3StoreProtocol(source.tls()));
            registerStore(store);
            mailSourceConnectionService.connectStore(store, source);
            folder = store.getFolder("INBOX");
            registerFolder(folder);
            folder.open(Folder.READ_ONLY);
            Message[] candidateMessages = mailSourceCheckpointSelector.selectPop3CandidateMessages(
                    sourcePollingStateService == null ? Optional.empty() : sourcePollingStateService.popCheckpoint(source.id(), null),
                    fetchWindow,
                    folder);
            return mailSourceMessageMapper.toFetchedMessages(source.id(), candidateMessages);
        } catch (MessagingException e) {
            throw new IllegalStateException("Failed to fetch POP3 mail for source " + source.id(), e);
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private List<FetchedMessage> fetchPop3(RuntimeEmailAccount bridge, int fetchWindow) {
        requireSupportedAuth(bridge);
        Session session = mailSessionFactory.sourcePop3Session(bridge);
        Store store = null;
        Folder folder = null;
        try {
            store = session.getStore(mailSessionFactory.pop3StoreProtocol(bridge.tls()));
            registerStore(store);
            mailSourceConnectionService.connectStore(store, bridge);
            folder = store.getFolder("INBOX");
            registerFolder(folder);
            folder.open(Folder.READ_ONLY);
            Message[] candidateMessages = mailSourceCheckpointSelector.selectPop3CandidateMessages(
                    sourcePollingStateService == null
                            ? Optional.empty()
                            : sourcePollingStateService.popCheckpoint(bridge.id(), destinationKeyFor(bridge)),
                    fetchWindow,
                    folder);
            if (recovery != null && bridge.destination() != null) {
                candidateMessages = reserve(bridge, folder, candidateMessages, fetchWindow);
            }
            return mailSourceMessageMapper.toFetchedMessages(bridge.id(), candidateMessages);
        } catch (MessagingException e) {
            throw new IllegalStateException("Failed to fetch POP3 mail for source " + bridge.id(), e);
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private Message[] reserve(RuntimeEmailAccount source, Folder folder, Message[] fresh, int limit)
            throws MessagingException {
        UIDFolder imap = folder instanceof UIDFolder ids ? ids : null;
        var pop = folder instanceof org.eclipse.angus.mail.pop3.POP3Folder p ? p : null;
        long generation = imap == null ? 0 : imap.getUIDValidity();
        if (imap != null && generation <= 0) throw new MessagingException("Missing UIDVALIDITY");
        var candidates = new java.util.LinkedHashMap<String, Message>();
        for (Message message : fresh) {
            String key;
            if (imap != null) {
                long uid = imap.getUID(message);
                if (uid <= 0) throw new MessagingException("Missing UID");
                key = Long.toString(uid);
            } else {
                if (pop == null) throw new MessagingException("Missing UIDL support");
                key = pop.getUID(message);
            }
            if (key == null || key.isBlank() || candidates.put(key, message) != null) {
                throw new MessagingException("Ambiguous mailbox identity");
            }
        }
        boolean more = imap != null && fresh.length > 0
                && fresh[fresh.length - 1].getMessageNumber() < folder.getMessageCount();
        List<String> selected = recovery.reserve(source, folder.getFullName(), generation,
                List.copyOf(candidates.keySet()), Math.max(1, limit), java.time.Instant.now(), more);
        if (pop != null && !candidates.keySet().containsAll(selected)) {
            var missing = new java.util.HashSet<>(selected);
            missing.removeAll(candidates.keySet());
            for (int i = 1; i <= pop.getMessageCount(); i++) {
                Message message = pop.getMessage(i);
                String uidl = pop.getUID(message);
                if (missing.contains(uidl) && candidates.put(uidl, message) != null) {
                    throw new MessagingException("Ambiguous UIDL");
                }
            }
        }
        List<Message> batch = new ArrayList<>();
        for (String key : selected) {
            Message message = candidates.get(key);
            if (message == null && imap != null) {
                message = imap.getMessageByUID(Long.parseLong(key));
                if (message != null && imap.getUID(message) != Long.parseLong(key)) {
                    throw new MessagingException("Unexpected UID");
                }
            }
            if (message != null) batch.add(message);
        }
        return batch.toArray(Message[]::new);
    }

    private String destinationKeyFor(RuntimeEmailAccount bridge) {
        return bridge == null ? null : DestinationIdentityKeys.forTarget(bridge.destination());
    }

    private void prefetchMessageMetadata(Folder folder, Message[] messages) throws MessagingException {
        if (messages.length == 0) {
            return;
        }
        FetchProfile fetchProfile = new FetchProfile();
        fetchProfile.add(FetchProfile.Item.ENVELOPE);
        fetchProfile.add(FetchProfile.Item.FLAGS);
        fetchProfile.add(UIDFolder.FetchProfileItem.UID);
        fetchProfile.add("Message-ID");
        folder.fetch(messages, fetchProfile);
    }

    private void closeQuietly(Folder folder) {
        if (folder == null) {
            return;
        }
        try {
            if (folder.isOpen()) {
                folder.close(false);
            }
        } catch (MessagingException ignored) {
            // ignored on shutdown
        }
    }

    private void closeQuietly(Store store) {
        if (store == null) {
            return;
        }
        try {
            store.close();
        } catch (MessagingException ignored) {
            // ignored on shutdown
        }
    }

    private void registerStore(Store store) {
        if (store == null || pollCancellationService == null) {
            return;
        }
        pollCancellationService.register(() -> closeQuietly(store));
    }

    private void registerFolder(Folder folder) {
        if (folder == null || pollCancellationService == null) {
            return;
        }
        pollCancellationService.register(() -> closeQuietly(folder));
    }

    private void requireSupportedAuth(InboxBridgeConfig.Source source) {
        if (source.authMethod() == InboxBridgeConfig.AuthMethod.OAUTH2) {
            dev.inboxbridge.service.oauth.SourceGrant.requireEndpoint(source.oauthProvider(), source.protocol(),
                    source.host(), source.port(), source.tls());
        }
    }

    private void requireSupportedAuth(RuntimeEmailAccount bridge) {
        if (bridge.authMethod() == InboxBridgeConfig.AuthMethod.OAUTH2) {
            dev.inboxbridge.service.oauth.SourceGrant.requireEndpoint(bridge.oauthProvider(), bridge.protocol(),
                    bridge.host(), bridge.port(), bridge.tls());
        }
    }

}
