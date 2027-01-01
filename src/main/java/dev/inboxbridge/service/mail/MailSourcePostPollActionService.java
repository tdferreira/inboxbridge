package dev.inboxbridge.service.mail;

import org.jboss.logging.Logger;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourcePostPollAction;
import dev.inboxbridge.service.polling.PollCancellationService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;

/**
 * Applies source-side post-poll actions so MailSourceClient can stay focused on
 * fetch orchestration instead of IMAP mutation details.
 */
@ApplicationScoped
public class MailSourcePostPollActionService {

    private static final Logger LOG = Logger.getLogger(MailSourcePostPollActionService.class);

    private final MailSessionFactory mailSessionFactory;
    private final MailSourceConnectionService mailSourceConnectionService;
    private final MailSourceMessageMapper mailSourceMessageMapper;
    private final PollCancellationService pollCancellationService;

    @Inject
    MailSourcePostPollActionService(
            MailSessionFactory mailSessionFactory,
            MailSourceConnectionService mailSourceConnectionService,
            MailSourceMessageMapper mailSourceMessageMapper,
            PollCancellationService pollCancellationService) {
        this.mailSessionFactory = mailSessionFactory;
        this.mailSourceConnectionService = mailSourceConnectionService;
        this.mailSourceMessageMapper = mailSourceMessageMapper;
        this.pollCancellationService = pollCancellationService;
    }

    public void apply(RuntimeEmailAccount bridge, FetchedMessage message) {
        if (!bridge.postPollSettings().hasAnyAction()) {
            return;
        }
        if (bridge.protocol() != InboxBridgeConfig.Protocol.IMAP) {
            throw new IllegalStateException("Source-side message actions are only supported for IMAP accounts");
        }

        Session session = mailSessionFactory.sourceImapSession(bridge);
        Store store = null;
        Folder sourceFolder = null;
        Folder targetFolder = null;
        if (!message.readable() || !bridge.id().equals(message.sourceAccountId())
                || message.folderName().filter(bridge.sourceFolders()::contains).isEmpty()) {
            throw new IllegalStateException("Source identity mismatch");
        }
        try {
            store = session.getStore(mailSessionFactory.imapStoreProtocol(bridge.tls()));
            registerStore(store);
            mailSourceConnectionService.connectStore(store, bridge);
            sourceFolder = store.getFolder(message.folderName().orElse(bridge.primaryFolder()));
            registerFolder(sourceFolder);
            if (!sourceFolder.exists()) {
                throw new IllegalStateException("The mailbox path " + sourceFolder.getFullName() + " does not exist on " + bridge.host() + ".");
            }
            sourceFolder.open(Folder.READ_WRITE);
            Message sourceMessage = mailSourceMessageMapper.resolveSourceMessage(sourceFolder, message);
            if (sourceMessage == null) {
                throw new IllegalStateException("Unable to find the source message to apply post-poll actions for " + bridge.id());
            }

            boolean destructive = bridge.postPollSettings().action() == SourcePostPollAction.MOVE
                    || bridge.postPollSettings().action() == SourcePostPollAction.DELETE;
            if (destructive && (!(sourceFolder instanceof org.eclipse.angus.mail.imap.IMAPFolder imap)
                    || !Boolean.TRUE.equals(imap.doCommand(protocol -> protocol.hasCapability("UIDPLUS"))))) {
                throw new IllegalStateException("Selective expunge unavailable. Original retained.");
            }
            if (pollCancellationService != null && pollCancellationService.isCurrentPollCancelled()) {
                throw new IllegalStateException("Poll cancelled");
            }
            if (!destructive && bridge.postPollSettings().markAsRead()) {
                sourceMessage.setFlag(Flags.Flag.SEEN, true);
            }
            if (bridge.postPollSettings().action() == SourcePostPollAction.MOVE) {
                String targetFolderName = bridge.postPollSettings().targetFolder()
                        .orElseThrow(() -> new IllegalStateException("A target folder is required when moving source messages after polling"));
                targetFolder = store.getFolder(targetFolderName);
                registerFolder(targetFolder);
                if (!targetFolder.exists()) {
                    throw new IllegalStateException("The mailbox path " + targetFolderName + " does not exist on " + bridge.host() + ".");
                }
                if (targetFolderName.equalsIgnoreCase(sourceFolder.getFullName())) {
                    throw new IllegalStateException("Source and move target must differ");
                }
                boolean changeSeen = bridge.postPollSettings().markAsRead() && !sourceMessage.isSet(Flags.Flag.SEEN);
                if (changeSeen) sourceMessage.setFlag(Flags.Flag.SEEN, true);
                try {
                    sourceFolder.copyMessages(new Message[] { sourceMessage }, targetFolder);
                } catch (MessagingException failedCopy) {
                    if (changeSeen && !sourceMessage.isExpunged()) sourceMessage.setFlag(Flags.Flag.SEEN, false);
                    throw failedCopy;
                }
                deleteSelected(sourceFolder, sourceMessage);
            } else if (bridge.postPollSettings().action() == SourcePostPollAction.FORWARDED) {
                applyForwardedFlag(sourceMessage, bridge);
            } else if (bridge.postPollSettings().action() == SourcePostPollAction.DELETE) {
                deleteSelected(sourceFolder, sourceMessage);
            }
        } catch (MessagingException e) {
            throw new IllegalStateException("Failed to apply post-poll actions for source " + bridge.id(), e);
        } finally {
            closeQuietly(sourceFolder);
            closeQuietly(targetFolder);
            closeQuietly(store);
        }
    }

    private void deleteSelected(Folder folder, Message message) throws MessagingException {
        if (pollCancellationService != null && pollCancellationService.isCurrentPollCancelled()) {
            throw new IllegalStateException("Poll cancelled");
        }
        if (message.isExpunged() || message.isSet(Flags.Flag.DELETED)) {
            throw new MessagingException("Source changed during processing");
        }
        message.setFlag(Flags.Flag.DELETED, true);
        try {
            ((org.eclipse.angus.mail.imap.IMAPFolder) folder).expunge(new Message[] { message });
            if (!message.isExpunged()) throw new MessagingException("Selective expunge unconfirmed");
        } catch (MessagingException error) {
            if (!message.isExpunged()) message.setFlag(Flags.Flag.DELETED, false);
            throw error;
        }
    }

    private void applyForwardedFlag(Message sourceMessage, RuntimeEmailAccount bridge) throws MessagingException {
        Flags forwarded = new Flags();
        forwarded.add("$Forwarded");
        try {
            sourceMessage.setFlags(forwarded, true);
        } catch (MessagingException unsupportedFlag) {
            LOG.warnf(unsupportedFlag, "Unable to set $Forwarded on source %s; continuing without that marker", bridge.id());
        }
    }

    private void closeQuietly(Folder folder) {
        closeQuietly(folder, false);
    }

    private void closeQuietly(Folder folder, boolean expunge) {
        if (folder == null) {
            return;
        }
        try {
            if (folder.isOpen()) {
                folder.close(expunge);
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

}
