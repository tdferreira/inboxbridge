package dev.inboxbridge.service.polling;

import dev.inboxbridge.service.destination.*;

import dev.inboxbridge.service.mail.MailSourceClient;
import dev.inboxbridge.service.mail.MailSourceClient.MailboxCountProbe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.MessageReadFailure;
import dev.inboxbridge.domain.ImapAppendDestinationTarget;
import dev.inboxbridge.domain.MailDestinationTarget;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourceFetchMode;
import dev.inboxbridge.domain.SourcePostPollSettings;
import dev.inboxbridge.dto.MailImportResponse;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.util.TypeLiteral;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PollingSourceExecutionServiceTest {

    @Test
    void executeReturnsLinkErrorWithoutFetchingWhenDestinationIsNotLinked() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        PollingSourceExecutionService service = service(
                mailSourceClient,
                new LinkedDestinationService(false),
                pollingStateService,
                new NoopSourcePollEventService(),
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccount(),
                "manual-api",
                settings(),
                null,
                null,
                "MY_INBOXBRIDGE");

        assertEquals(0, outcome.fetched());
        assertEquals(0, outcome.imported());
        assertEquals("gmail_account_not_linked", outcome.error().code());
        assertFalse(mailSourceClient.fetchCalled);
        assertTrue(pollingStateService.successSourceIds.isEmpty());
    }

    @Test
    void executeRecordsDestinationMissingAsSourcePollEvent() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        RecordingSourcePollEventService sourcePollEventService = new RecordingSourcePollEventService();
        PollingSourceExecutionService service = service(
                mailSourceClient,
                new LinkedDestinationService(true),
                pollingStateService,
                sourcePollEventService,
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccountWithoutDestination(),
                "user-ui",
                settings(),
                null,
                "alice",
                "MY_INBOXBRIDGE");

        assertEquals(0, outcome.fetched());
        assertEquals(0, outcome.imported());
        assertEquals("destination_mailbox_not_configured", outcome.error().code());
        assertFalse(mailSourceClient.fetchCalled);
        assertTrue(pollingStateService.successSourceIds.isEmpty());
        assertEquals(List.of("source-pop"), pollingStateService.failureSourceIds);
        assertEquals(List.of("source-pop"), sourcePollEventService.sourceIds);
        assertEquals(List.of("user-ui"), sourcePollEventService.triggers);
        assertEquals(List.of("MY_INBOXBRIDGE"), sourcePollEventService.executionSurfaces);
        assertEquals(List.of("alice"), sourcePollEventService.actorUsernames);
        assertEquals(1, sourcePollEventService.errors.size());
        assertTrue(sourcePollEventService.errors.getFirst().contains("Destination mailbox is not configured"));
    }

    @Test
    void executeHoldsCheckpointBeforeUnreadableMessageUntilItIsGivenUp() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = List.of(
                popMessage("uidl-1", null),
                popMessage("uidl-2", new MessageReadFailure("cut off", false)),
                popMessage("uidl-3", null));
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        RecordingDestinationService destinationService = new RecordingDestinationService(true);
        PollingSourceExecutionService service = new PollingSourceExecutionService(
                mailSourceClient,
                new RecordingImportDeduplicationService(false),
                new SingleMailDestinationServices(destinationService),
                new NoopSourcePollEventService(),
                pollingStateService,
                null,
                null,
                null);

        PollingSourceExecutionService.SourceExecutionOutcome retrying = service.execute(
                runtimePopAccount(), "scheduler", settings(), null, null, "AUTOMATIC");

        assertEquals(2, retrying.imported());
        assertEquals("source_message_unreadable", retrying.error().code());
        assertTrue(retrying.error().message().contains("will be retried"));
        assertEquals(List.of("uidl-1"), pollingStateService.recordedPopCheckpoints);

        pollingStateService.recordedPopCheckpoints.clear();
        pollingStateService.giveUpUnreadable = true;
        PollingSourceExecutionService.SourceExecutionOutcome givenUp = service.execute(
                runtimePopAccount(), "scheduler", settings(), null, null, "AUTOMATIC");

        assertTrue(givenUp.error().message().contains("skipped after repeated failed downloads"));
        assertEquals("uidl-3", pollingStateService.recordedPopCheckpoints.getLast());
    }

    @Test
    void executeReportsServerFailureWithCooldownWhenAFolderDeliversNothing() {
        RecordingSourcePollingStateService states = new RecordingSourcePollingStateService();
        states.giveUpUnreadable = true;
        MessageReadFailure refused = new MessageReadFailure("refused", false);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = execute(states, runtimeImapAccount(), List.of(
                imapMessage("Archive", 5, refused), imapMessage("Archive", 6, null),
                imapMessage("INBOX", 7, refused), imapMessage("INBOX", 8, refused),
                imapMessage("INBOX", 9, refused), imapMessage("INBOX", 10, refused)));

        assertEquals(1, outcome.imported());
        assertEquals(1, states.failureSourceIds.size());
        assertTrue(states.successSourceIds.isEmpty());
        assertTrue(outcome.error().message().contains("did not deliver 4 message(s)"));
        assertTrue(outcome.error().message().contains("1 message was skipped"));
        assertTrue(states.recordedImapCheckpoints.contains("Archive:6"));
        assertEquals("INBOX:6", states.recordedImapCheckpoints.getLast(), "Waiting mail must stay in reach");
    }

    @Test
    void executeKeepsNormalIntervalWhenAFewMessagesFail() {
        RecordingSourcePollingStateService states = new RecordingSourcePollingStateService();
        states.giveUpUnreadable = true;
        MessageReadFailure refused = new MessageReadFailure("refused", false);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = execute(states, runtimeImapAccount(), List.of(
                imapMessage("INBOX", 5, refused), imapMessage("INBOX", 6, refused)));

        assertEquals("source_message_unreadable", outcome.error().code());
        assertTrue(outcome.error().message().contains("2 messages could not be downloaded"));
        assertEquals(1, states.successSourceIds.size());
        assertEquals(List.of("INBOX:4"), states.recordedImapCheckpoints);
    }

    @Test
    void executeReportsLostConnectionAndHoldsOnlyUsableCheckpoints() {
        RecordingSourcePollingStateService states = new RecordingSourcePollingStateService();
        MessageReadFailure lost = new MessageReadFailure("lost", true);
        List<FetchedMessage> messages = List.of(
                imapMessage("First", 1, lost), imapMessage("NoUid", null, lost), imapMessage("INBOX", 5, lost));

        PollingSourceExecutionService.SourceExecutionOutcome outcome = execute(states, runtimeImapAccount(), messages);
        assertTrue(outcome.error().message().contains("did not deliver 3 message(s)"));
        assertEquals(List.of("INBOX:4"), states.recordedImapCheckpoints);

        states.failImapCheckpoint = true;
        assertEquals(outcome.error().message(), execute(states, runtimeImapAccount(), messages).error().message(),
                "A checkpoint that cannot be stored must not hide the real error");
    }

    @Test
    void executeCombinesSkippedAndRetriedMessagesInOneError() {
        RecordingSourcePollingStateService states = new RecordingSourcePollingStateService() {
            @Override
            public UnreadableDecision recordUnreadable(String sourceId, String messageKey, Instant now, Optional<Duration> attemptSpacing) {
                return messageKey.endsWith(":5") || messageKey.endsWith(":6") ? UnreadableDecision.SKIP : UnreadableDecision.RETRY;
            }
        };
        MessageReadFailure refused = new MessageReadFailure("refused", false);

        String error = execute(states, runtimeImapAccount(), List.of(
                imapMessage("INBOX", 5, refused), imapMessage("INBOX", 6, refused),
                imapMessage("INBOX", 7, refused), imapMessage("INBOX", 8, null))).error().message();

        assertTrue(error.contains("2 messages were skipped"));
        assertTrue(error.contains("1 message could not be downloaded"));
    }

    @Test
    void executeReportsASkippedMessageOnlyOnce() {
        RecordingSourcePollingStateService states = new RecordingSourcePollingStateService() {
            @Override
            public UnreadableDecision recordUnreadable(String sourceId, String messageKey, Instant now, Optional<Duration> attemptSpacing) {
                return UnreadableDecision.ALREADY_SKIPPED;
            }
        };

        PollingSourceExecutionService.SourceExecutionOutcome outcome = execute(states, runtimeImapAccount(), List.of(
                imapMessage("INBOX", 5, new MessageReadFailure("refused", false))));

        assertEquals(null, outcome.error());
        assertEquals(1, states.successSourceIds.size());
        assertEquals("INBOX:5", states.recordedImapCheckpoints.getLast());
    }

    private static PollingSourceExecutionService.SourceExecutionOutcome execute(
            SourcePollingStateService states, RuntimeEmailAccount account, List<FetchedMessage> messages) {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = messages;
        return new PollingSourceExecutionService(
                mailSourceClient,
                new RecordingImportDeduplicationService(false),
                new SingleMailDestinationServices(new RecordingDestinationService(true)),
                new NoopSourcePollEventService(),
                states,
                null,
                null,
                null).execute(account, "scheduler", settings(), null, null, "AUTOMATIC");
    }

    private static RuntimeEmailAccount runtimeImapAccount() {
        RuntimeEmailAccount pop = runtimePopAccount();
        return new RuntimeEmailAccount(
                pop.id(), pop.ownerKind(), pop.ownerUserId(), pop.ownerUsername(), pop.enabled(), InboxBridgeConfig.Protocol.IMAP,
                pop.host(), 993, pop.tls(), pop.authMethod(), pop.oauthProvider(), pop.username(), pop.password(),
                pop.oauthRefreshToken(), pop.folder(), pop.unreadOnly(), pop.fetchMode(), pop.customLabel(),
                pop.postPollSettings(), pop.destination());
    }

    private static FetchedMessage imapMessage(String folder, Integer uid, MessageReadFailure failure) {
        return new FetchedMessage("source-1", "source-1:" + folder + ":" + uid, Optional.empty(), Instant.parse("2026-04-07T10:00:00Z"),
                Optional.of(folder), 7L, uid == null ? null : uid.longValue(), null, new byte[] {1}, failure);
    }

    private static FetchedMessage popMessage(String uidl, MessageReadFailure failure) {
        return new FetchedMessage("source-pop", "source-pop:uidl:" + uidl, Optional.of("<" + uidl + "@example.com>"),
                Instant.parse("2026-04-07T10:00:00Z"), Optional.empty(), null, null, uidl, uidl.getBytes(), failure);
    }

    @Test
    void executeTreatsAlreadyImportedMessagesAsDuplicatesAndRecordsPopCheckpoint() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = List.of(new FetchedMessage(
                "source-pop",
                "source-pop:uidl:message-1",
                Optional.of("<message-1@example.com>"),
                Instant.parse("2026-04-07T10:00:00Z"),
                Optional.empty(),
                null,
                null,
                "uidl-1",
                "raw-1".getBytes()));
        mailSourceClient.spamProbe = Optional.of(new MailSourceClient.MailboxCountProbe("Junk", 3));
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        RecordingImportDeduplicationService deduplicationService = new RecordingImportDeduplicationService(true);
        RecordingDestinationService destinationService = new RecordingDestinationService(true);
        PollingSourceExecutionService service = new PollingSourceExecutionService(
                mailSourceClient,
                deduplicationService,
                new SingleMailDestinationServices(destinationService),
                new NoopSourcePollEventService(),
                pollingStateService,
                null,
                null,
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccount(),
                "manual-api",
                settings(),
                null,
                "alice",
                "MY_INBOXBRIDGE");

        assertEquals(1, outcome.fetched());
        assertEquals(0, outcome.imported());
        assertEquals(1, outcome.duplicates());
        assertEquals(3, outcome.spamJunkMessageCount());
        assertEquals(List.of("source-pop -> Junk (3)"), outcome.spamJunkFolderSummaries());
        assertEquals(1, mailSourceClient.postPollApplied);
        assertEquals(List.of("uidl-1"), pollingStateService.recordedPopCheckpoints);
        assertEquals(List.of("source-pop"), pollingStateService.successSourceIds);
        assertEquals(0, destinationService.importCalls);
        assertEquals(0, deduplicationService.recordImportCalls);
    }

    @Test
    void executePreservesOriginalSourceWhenSanitizedImportIsSeenAgainAsDuplicate() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = List.of(fetchedPopMessage("uidl-sanitized-duplicate", "original raw message"));
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        RecordingImportDeduplicationService deduplicationService =
                new RecordingImportDeduplicationService(true, true);
        PollingSourceExecutionService service = new PollingSourceExecutionService(
                mailSourceClient,
                deduplicationService,
                new SingleMailDestinationServices(new RecordingDestinationService(true)),
                new NoopSourcePollEventService(),
                pollingStateService,
                null,
                null,
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccount(),
                "manual-api",
                settings(),
                null,
                "alice",
                "MY_INBOXBRIDGE");

        assertEquals(1, outcome.duplicates());
        assertEquals(0, mailSourceClient.postPollApplied);
        assertEquals(List.of("uidl-sanitized-duplicate"), pollingStateService.recordedPopCheckpoints);
    }

    @Test
    void executeSkipsGmailInvalidAttachmentAndRecordsCheckpointWithoutApplyingSourceAction() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = List.of(fetchedPopMessage("uidl-invalid", "invalid"));
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        PollingSourceExecutionService service = service(
                mailSourceClient,
                new InvalidAttachmentDestinationService(),
                pollingStateService,
                new NoopSourcePollEventService(),
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccount(),
                "manual-api",
                settings(),
                null,
                "alice",
                "MY_INBOXBRIDGE");

        assertEquals(1, outcome.fetched());
        assertEquals(0, outcome.imported());
        assertEquals("gmail_invalid_attachment", outcome.error().code());
        assertEquals(List.of("uidl-invalid"), pollingStateService.recordedPopCheckpoints);
        assertEquals(List.of("source-pop"), pollingStateService.successSourceIds);
        assertTrue(pollingStateService.failureSourceIds.isEmpty());
        assertEquals(0, mailSourceClient.postPollApplied);
    }

    @Test
    void executeRecordsSanitizedImportWithoutApplyingSourceAction() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = List.of(fetchedPopMessage("uidl-sanitized", "original raw message"));
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        PollingSourceExecutionService service = service(
                mailSourceClient,
                new SanitizedDestinationService(),
                pollingStateService,
                new NoopSourcePollEventService(),
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccount(),
                "manual-api",
                settings(),
                null,
                "alice",
                "MY_INBOXBRIDGE");

        assertEquals(1, outcome.fetched());
        assertEquals(1, outcome.imported());
        assertEquals(List.of("uidl-sanitized"), pollingStateService.recordedPopCheckpoints);
        assertEquals(List.of("source-pop"), pollingStateService.successSourceIds);
        assertEquals(0, mailSourceClient.postPollApplied);
    }

    @Test
    void executeKeepsTransientDestinationFailureRetriable() {
        RecordingMailSourceClient mailSourceClient = new RecordingMailSourceClient();
        mailSourceClient.messages = List.of(
                fetchedPopMessage("uidl-first", "first"),
                fetchedPopMessage("uidl-second", "second"));
        RecordingSourcePollingStateService pollingStateService = new RecordingSourcePollingStateService();
        PollingSourceExecutionService service = service(
                mailSourceClient,
                new TransientlyFailingDestinationService(),
                pollingStateService,
                new NoopSourcePollEventService(),
                null);

        PollingSourceExecutionService.SourceExecutionOutcome outcome = service.execute(
                runtimePopAccount(),
                "manual-api",
                settings(),
                null,
                "alice",
                "MY_INBOXBRIDGE");

        assertEquals(1, outcome.fetched());
        assertEquals(0, outcome.imported());
        assertEquals("generic", outcome.error().code());
        assertTrue(pollingStateService.recordedPopCheckpoints.isEmpty());
        assertTrue(pollingStateService.successSourceIds.isEmpty());
        assertEquals(List.of("source-pop"), pollingStateService.failureSourceIds);
    }

    private static PollingSourceExecutionService service(
            RecordingMailSourceClient mailSourceClient,
            MailDestinationService destinationService,
            RecordingSourcePollingStateService pollingStateService,
            SourcePollEventService sourcePollEventService,
            PollThrottleService pollThrottleService) {
        return new PollingSourceExecutionService(
                mailSourceClient,
                new RecordingImportDeduplicationService(false),
                new SingleMailDestinationServices(destinationService),
                sourcePollEventService,
                pollingStateService,
                pollThrottleService,
                null,
                null);
    }

    private static PollingSettingsService.EffectivePollingSettings settings() {
        return new PollingSettingsService.EffectivePollingSettings(true, "PT5M", Duration.ofMinutes(5), 25);
    }

    private static FetchedMessage fetchedPopMessage(String uidl, String body) {
        return new FetchedMessage(
                "source-pop",
                "source-pop:uidl:" + uidl,
                Optional.of("<" + uidl + "@example.com>"),
                Instant.parse("2026-04-07T10:00:00Z"),
                Optional.empty(),
                null,
                null,
                uidl,
                body.getBytes());
    }

    private static RuntimeEmailAccount runtimePopAccount() {
        return new RuntimeEmailAccount(
                "source-pop",
                "USER",
                7L,
                "alice",
                true,
                InboxBridgeConfig.Protocol.POP3,
                "pop.example.test",
                995,
                true,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                "alice@example.test",
                "secret",
                "",
                Optional.of("INBOX"),
                false,
                SourceFetchMode.POLLING,
                Optional.empty(),
                SourcePostPollSettings.none(),
                destinationTarget());
    }

    private static RuntimeEmailAccount runtimePopAccountWithoutDestination() {
        return new RuntimeEmailAccount(
                "source-pop",
                "USER",
                7L,
                "alice",
                true,
                InboxBridgeConfig.Protocol.POP3,
                "pop.example.test",
                995,
                true,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                "alice@example.test",
                "secret",
                "",
                Optional.of("INBOX"),
                false,
                SourceFetchMode.POLLING,
                Optional.empty(),
                SourcePostPollSettings.none(),
                null);
    }

    private static ImapAppendDestinationTarget destinationTarget() {
        return new ImapAppendDestinationTarget(
                "destination-key",
                99L,
                "alice",
                "provider",
                "imap.destination.test",
                993,
                true,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                "destination@example.test",
                "secret",
                "Imported");
    }

    private static final class RecordingMailSourceClient extends MailSourceClient {
        private List<FetchedMessage> messages = List.of();
        private Optional<MailboxCountProbe> spamProbe = Optional.empty();
        private boolean fetchCalled;
        private int postPollApplied;

        @Override
        public List<FetchedMessage> fetch(RuntimeEmailAccount bridge, int fetchWindow) {
            fetchCalled = true;
            return messages;
        }

        @Override
        public Optional<MailboxCountProbe> probeSpamOrJunkFolder(RuntimeEmailAccount bridge) {
            return spamProbe;
        }

        @Override
        public void applyPostPollSettings(RuntimeEmailAccount bridge, FetchedMessage message) {
            postPollApplied++;
        }
    }

    private static final class RecordingImportDeduplicationService extends ImportDeduplicationService {
        private final boolean alreadyImported;
        private final boolean preserveSourceOriginal;
        private int recordImportCalls;

        private RecordingImportDeduplicationService(boolean alreadyImported) {
            this(alreadyImported, false);
        }

        private RecordingImportDeduplicationService(boolean alreadyImported, boolean preserveSourceOriginal) {
            this.alreadyImported = alreadyImported;
            this.preserveSourceOriginal = preserveSourceOriginal;
        }

        @Override
        public boolean alreadyImported(FetchedMessage fetchedMessage, MailDestinationTarget destinationTarget) {
            return alreadyImported;
        }

        @Override
        public DuplicateStatus duplicateStatus(FetchedMessage fetchedMessage, MailDestinationTarget destinationTarget) {
            return new DuplicateStatus(alreadyImported, preserveSourceOriginal);
        }

        @Override
        public void recordImport(FetchedMessage fetchedMessage, MailDestinationTarget destinationTarget, MailImportResponse response) {
            recordImportCalls++;
        }
    }

    private static class LinkedDestinationService implements MailDestinationService {
        private final boolean linked;

        private LinkedDestinationService(boolean linked) {
            this.linked = linked;
        }

        @Override
        public boolean supports(MailDestinationTarget target) {
            return true;
        }

        @Override
        public boolean isLinked(MailDestinationTarget target) {
            return linked;
        }

        @Override
        public String notLinkedMessage(MailDestinationTarget target) {
            return "the destination mailbox is not linked";
        }

        @Override
        public MailImportResponse importMessage(MailDestinationTarget target, RuntimeEmailAccount bridge, FetchedMessage message) {
            return new MailImportResponse("destination-message", "thread-1");
        }
    }

    private static final class RecordingDestinationService extends LinkedDestinationService {
        private int importCalls;

        private RecordingDestinationService(boolean linked) {
            super(linked);
        }

        @Override
        public MailImportResponse importMessage(MailDestinationTarget target, RuntimeEmailAccount bridge, FetchedMessage message) {
            importCalls++;
            return super.importMessage(target, bridge, message);
        }
    }

    private static final class InvalidAttachmentDestinationService extends LinkedDestinationService {
        private InvalidAttachmentDestinationService() {
            super(true);
        }

        @Override
        public MailImportResponse importMessage(
                MailDestinationTarget target,
                RuntimeEmailAccount bridge,
                FetchedMessage message) {
            throw new GmailInvalidAttachmentException(
                    400,
                    "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"Invalid attachment. Please check https://support.google.com/mail/answer/6590.\"}}");
        }
    }

    private static final class SanitizedDestinationService extends LinkedDestinationService {
        private SanitizedDestinationService() {
            super(true);
        }

        @Override
        public MailImportResponse importMessage(
                MailDestinationTarget target,
                RuntimeEmailAccount bridge,
                FetchedMessage message) {
            return new MailImportResponse(
                    "destination-message",
                    "thread-1",
                    List.of("malware.exe"));
        }
    }

    private static final class TransientlyFailingDestinationService extends LinkedDestinationService {
        private TransientlyFailingDestinationService() {
            super(true);
        }

        @Override
        public MailImportResponse importMessage(
                MailDestinationTarget target,
                RuntimeEmailAccount bridge,
                FetchedMessage message) {
            throw new IllegalStateException("Temporary destination outage");
        }
    }

    private static class RecordingSourcePollingStateService extends SourcePollingStateService {
        private final List<String> successSourceIds = new java.util.ArrayList<>();
        private final List<String> failureSourceIds = new java.util.ArrayList<>();
        private final List<String> recordedPopCheckpoints = new java.util.ArrayList<>();
        private final List<String> recordedImapCheckpoints = new java.util.ArrayList<>();
        private boolean giveUpUnreadable;
        private boolean failImapCheckpoint;

        @Override
        public UnreadableDecision recordUnreadable(String sourceId, String messageKey, Instant now, Optional<Duration> attemptSpacing) {
            return giveUpUnreadable && attemptSpacing.isPresent() ? UnreadableDecision.SKIP : UnreadableDecision.RETRY;
        }

        @Override
        public void recordImapCheckpoint(String sourceId, String destinationKey, String folderName, Long uidValidity, Long lastSeenUid, Instant observedAt) {
            if (failImapCheckpoint) {
                throw new IllegalStateException("database unavailable");
            }
            recordedImapCheckpoints.add(folderName + ":" + lastSeenUid);
        }

        @Override
        public void recordSuccess(String sourceId, Instant finishedAt, PollingSettingsService.EffectivePollingSettings settings) {
            successSourceIds.add(sourceId);
        }

        @Override
        public CooldownDecision recordFailure(String sourceId, Instant finishedAt, String error) {
            failureSourceIds.add(sourceId);
            return null;
        }

        @Override
        public void recordPopCheckpoint(String sourceId, String destinationKey, String uidl, Instant checkpointedAt) {
            recordedPopCheckpoints.add(uidl);
        }
    }

    private static final class NoopSourcePollEventService extends SourcePollEventService {
        @Override
        public void record(
                String sourceId,
                String trigger,
                Instant startedAt,
                Instant finishedAt,
                int fetched,
                int imported,
                long importedBytes,
                int duplicates,
                int spamJunkMessageCount,
                String actorUsername,
                String executionSurface,
                String error,
                PollDecisionSnapshot decisionSnapshot) {
        }
    }

    private static final class RecordingSourcePollEventService extends SourcePollEventService {
        private final List<String> sourceIds = new java.util.ArrayList<>();
        private final List<String> triggers = new java.util.ArrayList<>();
        private final List<String> actorUsernames = new java.util.ArrayList<>();
        private final List<String> executionSurfaces = new java.util.ArrayList<>();
        private final List<String> errors = new java.util.ArrayList<>();

        @Override
        public void record(
                String sourceId,
                String trigger,
                Instant startedAt,
                Instant finishedAt,
                int fetched,
                int imported,
                long importedBytes,
                int duplicates,
                int spamJunkMessageCount,
                String actorUsername,
                String executionSurface,
                String error,
                PollDecisionSnapshot decisionSnapshot) {
            sourceIds.add(sourceId);
            triggers.add(trigger);
            actorUsernames.add(actorUsername);
            executionSurfaces.add(executionSurface);
            errors.add(error);
        }
    }

    private static final class SingleMailDestinationServices implements Instance<MailDestinationService> {
        private final MailDestinationService service;

        private SingleMailDestinationServices(MailDestinationService service) {
            this.service = service;
        }

        @Override
        public MailDestinationService get() {
            return service;
        }

        @Override
        public Iterator<MailDestinationService> iterator() {
            return List.of(service).iterator();
        }

        @Override
        public Instance<MailDestinationService> select(java.lang.annotation.Annotation... qualifiers) {
            return this;
        }

        @Override
        public <U extends MailDestinationService> Instance<U> select(Class<U> subtype, java.lang.annotation.Annotation... qualifiers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <U extends MailDestinationService> Instance<U> select(TypeLiteral<U> subtype, java.lang.annotation.Annotation... qualifiers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isUnsatisfied() {
            return false;
        }

        @Override
        public boolean isAmbiguous() {
            return false;
        }

        @Override
        public void destroy(MailDestinationService instance) {
        }

        @Override
        public Handle<MailDestinationService> getHandle() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Iterable<? extends Handle<MailDestinationService>> handles() {
            throw new UnsupportedOperationException();
        }
    }
}
