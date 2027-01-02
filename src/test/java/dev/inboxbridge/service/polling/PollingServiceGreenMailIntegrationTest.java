package dev.inboxbridge.service.polling;

import dev.inboxbridge.service.destination.*;
import dev.inboxbridge.service.mail.AcceleratedIdleWatcher;
import dev.inboxbridge.service.mail.ImapIdleHealthService;
import dev.inboxbridge.service.mail.MailSessionFactory;
import dev.inboxbridge.service.mail.MailSourceClient;
import dev.inboxbridge.service.mail.MailSourceClient.MailboxCountProbe;
import dev.inboxbridge.service.mail.MailSourceStandaloneFactory;
import dev.inboxbridge.service.mail.MimeHashService;
import dev.inboxbridge.service.user.RuntimeEmailAccountService;
import dev.inboxbridge.service.user.UserMailDestinationConfigService;
import dev.inboxbridge.service.user.UserPollingSettingsService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.eclipse.angus.mail.pop3.POP3Folder;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;

import dev.inboxbridge.config.InboxBridgeConfig;
import dev.inboxbridge.config.MailClientConfig;
import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.domain.GmailApiDestinationTarget;
import dev.inboxbridge.domain.GmailTarget;
import dev.inboxbridge.domain.ImapAppendDestinationTarget;
import dev.inboxbridge.domain.MailDestinationTarget;
import dev.inboxbridge.domain.RuntimeEmailAccount;
import dev.inboxbridge.domain.SourceFetchMode;
import dev.inboxbridge.domain.SourceFolderLabelMappings;
import dev.inboxbridge.domain.SourcePostPollAction;
import dev.inboxbridge.domain.SourcePostPollSettings;
import dev.inboxbridge.domain.SourceSpamJunkStrategy;
import dev.inboxbridge.dto.MailImportResponse;
import dev.inboxbridge.dto.PollRunResult;
import dev.inboxbridge.dto.GmailImportResponse;
import dev.inboxbridge.persistence.ImportedMessage;
import dev.inboxbridge.persistence.ImportedMessageRepository;
import dev.inboxbridge.persistence.SourceImapCheckpoint;
import dev.inboxbridge.persistence.SourceImapCheckpointRepository;
import dev.inboxbridge.persistence.SourcePollingState;
import dev.inboxbridge.persistence.SourcePollingStateRepository;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.util.TypeLiteral;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;

class PollingServiceGreenMailIntegrationTest {

    private static final String SOURCE_USERNAME = "source@example.com";
    private static final String SOURCE_PASSWORD = "Source#123";
    private static final String DESTINATION_USERNAME = "destination@example.com";
    private static final String DESTINATION_PASSWORD = "Destination#123";
    private static final String DESTINATION_FOLDER = "Imported";
    private static final Long ALICE_USER_ID = 7L;
    private static final Long BOB_USER_ID = 8L;

    @RegisterExtension
    final GreenMailExtension sourceMail = new GreenMailExtension(new ServerSetup[] {
            new ServerSetup(0, null, ServerSetup.PROTOCOL_IMAP),
            new ServerSetup(0, null, ServerSetup.PROTOCOL_POP3)
    });

    @RegisterExtension
    final GreenMailExtension destinationMail = new GreenMailExtension(new ServerSetup[] {
            new ServerSetup(0, null, ServerSetup.PROTOCOL_IMAP),
            new ServerSetup(0, null, ServerSetup.PROTOCOL_IMAPS)
    });

    @BeforeEach
    void setUp() {
        sourceMail.setUser(SOURCE_USERNAME, SOURCE_PASSWORD);
        destinationMail.setUser(DESTINATION_USERNAME, DESTINATION_PASSWORD);
    }

    @Test
    void listFoldersReturnsInboxFirstAndIncludesNestedSourceFolders() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-alpha", "Stored in nested folder", "<folders-alpha@example.com>");

        MailSourceClient client = standaloneMailSourceClient();

        List<String> folders = client.listFolders(runtimeAccount());

        assertEquals(List.of("INBOX", "Projects/2026"), folders);
    }

    @Test
    void probeSpamOrJunkFolderFindsLocalizedSpamFolderAndCountsMessages() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Correo no deseado", "spam-alpha", "Localized spam folder message", "<spam-alpha@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Correo no deseado", "spam-beta", "Second localized spam folder message", "<spam-beta@example.com>");

        MailSourceClient client = standaloneMailSourceClient();

        Optional<MailSourceClient.MailboxCountProbe> probe = client.probeSpamOrJunkFolder(runtimeAccount());

        assertTrue(probe.isPresent());
        assertEquals("Correo no deseado", probe.get().folderName());
        assertEquals(2, probe.get().messageCount());
    }

    @Test
    void pop3PollingUsesPersistedUidlCheckpointToResumeOnlyNewMail() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First imported message", "<alpha-pop@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "beta", "Second imported message", "<beta-pop@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();
        PollingService service = pollService(List.of(runtimePop3Account()), importedMessageRepository, sourcePollingStateService);

        PollRunResult firstRun = service.runPoll("greenmail-integration:pop3:first");

        assertEquals(2, firstRun.getFetched());
        assertEquals(2, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());
        assertTrue(firstRun.getErrorDetails().isEmpty());
        String checkpointAfterFirstRun = sourcePollingStateService.popCheckpoint(
                "greenmail-source-pop",
                DestinationIdentityKeys.forTarget(runtimePop3Account().destination())).orElseThrow();
        List<String> uidlsAfterFirstRun = listPopUidls(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD);
        assertEquals(List.of("alpha", "beta"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));

        PollRunResult secondRun = service.runPoll("greenmail-integration:pop3:second");
        List<String> uidlsAfterSecondRun = listPopUidls(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD);

        assertEquals(uidlsAfterFirstRun, uidlsAfterSecondRun, "GreenMail POP UIDLs changed across reconnects for checkpoint " + checkpointAfterFirstRun);
        assertEquals(0, secondRun.getFetched(), "Expected POP checkpoint " + checkpointAfterFirstRun + " to suppress refetch when UIDLs are stable");
        assertEquals(0, secondRun.getImported());
        assertEquals(0, secondRun.getDuplicates());
        assertTrue(secondRun.getErrorDetails().isEmpty());
        assertEquals(
                checkpointAfterFirstRun,
                sourcePollingStateService.popCheckpoint(
                        "greenmail-source-pop",
                        DestinationIdentityKeys.forTarget(runtimePop3Account().destination())).orElseThrow());
        assertEquals(List.of("alpha", "beta"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));

        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "gamma", "Third imported message", "<gamma-pop@example.com>");

        PollRunResult thirdRun = service.runPoll("greenmail-integration:pop3:third");

        assertEquals(1, thirdRun.getFetched());
        assertEquals(1, thirdRun.getImported());
        assertEquals(0, thirdRun.getDuplicates());
        assertTrue(thirdRun.getErrorDetails().isEmpty());
        assertEquals(List.of("alpha", "beta", "gamma"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        assertTrue(!checkpointAfterFirstRun.equals(sourcePollingStateService.popCheckpoint(
                "greenmail-source-pop",
                DestinationIdentityKeys.forTarget(runtimePop3Account().destination())).orElseThrow()));
    }

    @Test
    void pop3CheckpointDoesNotCarryAcrossDestinationMailboxSwitches() throws Exception {
        String secondDestinationUsername = "destination-two@example.com";
        destinationMail.setUser(secondDestinationUsername, DESTINATION_PASSWORD);
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First imported message", "<alpha-pop-switch@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult firstRun = pollService(
                List.of(runtimePop3Account("user-destination:7", DESTINATION_USERNAME, DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:pop3-destination-switch:first");

        assertEquals(1, firstRun.getFetched());
        assertEquals(1, firstRun.getImported());
        assertEquals(List.of("alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));

        PollRunResult secondRun = pollService(
                List.of(runtimePop3Account("user-destination:7", secondDestinationUsername, DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:pop3-destination-switch:second");

        assertEquals(1, secondRun.getFetched());
        assertEquals(1, secondRun.getImported());
        assertEquals(0, secondRun.getDuplicates());
        assertEquals(List.of("alpha"), listSubjects(destinationMail, secondDestinationUsername, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    @Test
    void imapCheckpointDoesNotCarryAcrossDestinationMailboxSwitches() throws Exception {
        String secondDestinationUsername = "imap-destination-two@example.com";
        destinationMail.setUser(secondDestinationUsername, DESTINATION_PASSWORD);
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First imported message", "<alpha-imap-switch@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult firstRun = pollService(
                List.of(runtimeAccount("greenmail-source", 7L, "alice", SOURCE_USERNAME, SOURCE_PASSWORD, "user-destination:7", DESTINATION_USERNAME, DESTINATION_PASSWORD)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-destination-switch:first");

        assertEquals(1, firstRun.getFetched());
        assertEquals(1, firstRun.getImported());
        assertEquals(List.of("alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));

        PollRunResult secondRun = pollService(
                List.of(runtimeAccount("greenmail-source", 7L, "alice", SOURCE_USERNAME, SOURCE_PASSWORD, "user-destination:7", secondDestinationUsername, DESTINATION_PASSWORD)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-destination-switch:second");

        assertEquals(1, secondRun.getFetched());
        assertEquals(1, secondRun.getImported());
        assertEquals(0, secondRun.getDuplicates());
        assertEquals(List.of("alpha"), listSubjects(destinationMail, secondDestinationUsername, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    @Test
    void imapReusedMessageIdImportsBothBodiesOnceAcrossPolls() throws Exception {
        var imports = new RecordingImportedMessageRepository();
        var checkpoints = new InMemoryReadyCheckpointSourcePollingStateService();
        var accounts = List.of(runtimeAccount());
        var service = pollService(accounts, imports, checkpoints);
        var sent = Instant.parse("2026-04-04T10:00:00Z");
        String id = "<reused@example.test>";
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "same", "A", id, sent);
        assertEquals(1, service.runPoll("greenmail:first").getImported());

        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "same", "B", id, sent);
        var second = service.runPoll("greenmail:second");
        assertTrue(second.getErrorDetails().isEmpty());
        assertEquals(1, second.getFetched());
        assertEquals(1, second.getImported());
        assertEquals(0, second.getDuplicates());
        assertEquals(2L, checkpoints.imapCheckpoint(accounts.getFirst().id(),
                DestinationIdentityKeys.forTarget(accounts.getFirst().destination()), "INBOX").orElseThrow().lastSeenUid());
        var next = service.runPoll("greenmail:next");
        assertTrue(next.getErrorDetails().isEmpty());
        assertEquals(0, next.getFetched());
        var restarted = pollService(accounts, imports, checkpoints);
        var resumed = restarted.runPoll("greenmail:restart");
        assertTrue(resumed.getErrorDetails().isEmpty());
        assertEquals(0, resumed.getFetched());
        assertEquals(List.of("same", "same"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        try (Store store = Session.getInstance(new Properties()).getStore("imap")) {
            store.connect("127.0.0.1", destinationMail.getImap().getPort(), DESTINATION_USERNAME, DESTINATION_PASSWORD);
            try (Folder folder = store.getFolder(DESTINATION_FOLDER)) {
                folder.open(Folder.READ_ONLY);
                assertEquals(2, folder.getMessageCount());
                assertEquals("A", textContent(folder.getMessage(1)).strip());
                assertEquals("B", textContent(folder.getMessage(2)).strip());
            }
        }
        var firstRow = imports.importedMessages.getFirst();
        var secondRow = imports.importedMessages.getLast();
        assertNotEquals(firstRow.sourceMessageKey, secondRow.sourceMessageKey);
        assertNotEquals(firstRow.rawSha256, secondRow.rawSha256);
        assertEquals("reused@example.test", firstRow.messageIdHeader);
        assertEquals(firstRow.messageIdHeader, secondRow.messageIdHeader);

        // A byte-identical copy under another UID must still be a duplicate.
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "same", "A", id, sent);
        var replay = restarted.runPoll("greenmail:repeat");
        assertTrue(replay.getErrorDetails().isEmpty());
        assertEquals(1, replay.getDuplicates());
        assertEquals(0, replay.getImported());
        assertEquals(2, imports.importedMessages.size());
        assertEquals(List.of("same", "same"), importedSubjects());
    }

    @Test
    void messageIdMatchAloneCannotDeleteDifferentContent() throws Exception {
        String id = "<attachment@example.test>";
        var source = runtimeGmailApiAccount("INBOX", "", new SourcePostPollSettings(
                false, SourcePostPollAction.DELETE, Optional.empty()));
        var imports = new RecordingImportedMessageRepository();
        var checkpoints = new InMemoryReadyCheckpointSourcePollingStateService();
        var attempts = new ArrayList<byte[]>();
        var gmail = new GmailImportService() {
            @Override
            public GmailImportResponse importMessage(GmailTarget target, byte[] raw, List<String> labels) {
                attempts.add(raw.clone());
                if (attempts.size() == 2) {
                    throw new IllegalStateException("Connection reset");
                }
                return new GmailImportResponse("accepted-" + attempts.size(), "thread");
            }
        };
        var destination = new GmailApiMailDestinationService(gmail, new FixedGmailLabelService(), new GmailMessageSanitizer());
        var service = pollService(List.of(source), imports, checkpoints, destination);
        appendMessageWithAttachment(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "same", "body",
                id, "document.bin", "first");
        assertEquals(1, service.runPoll("greenmail:attachment-first").getImported());
        assertEquals(List.of(), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));

        appendMessageWithAttachment(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "same", "body",
                id, "document.bin", "other");
        var failed = service.runPoll("greenmail:attachment-failure");
        assertEquals(1, failed.getErrors().size());
        assertTrue(failed.getErrors().getFirst().contains("Connection reset"));
        assertEquals(0, failed.getImported());
        assertEquals(0, failed.getDuplicates());
        assertEquals(1, imports.importedMessages.size());
        assertEquals(List.of("same"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));

        var restarted = pollService(List.of(source), imports, checkpoints, destination);
        var retry = restarted.runPoll("greenmail:attachment-retry");
        assertTrue(retry.getErrorDetails().isEmpty());
        assertEquals(1, retry.getImported());
        assertEquals(0, retry.getDuplicates());
        assertEquals(0, restarted.runPoll("greenmail:attachment-done").getFetched());
        assertEquals(List.of(), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        assertEquals(2, imports.importedMessages.size());
        assertEquals(3, attempts.size());
        assertArrayEquals(attempts.get(1), attempts.get(2));
        for (int i : List.of(0, 2)) {
            var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(attempts.get(i)));
            assertEquals(id, message.getMessageID());
            var parts = (Multipart) message.getContent();
            try (var bytes = parts.getBodyPart(1).getInputStream()) {
                assertEquals(i == 0 ? "first" : "other", new String(bytes.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void imapCleanupFollowsBothSuccessfulImportsWithReusedMessageId() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First content",
                "<reused@example.test>", Instant.parse("2026-04-04T10:00:00Z"));
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "beta", "Different content",
                "<reused@example.test>", Instant.parse("2026-04-04T10:01:00Z"));
        var source = runtimeAccountWithPostPollSettings(new SourcePostPollSettings(
                false, SourcePostPollAction.DELETE, Optional.empty()));
        var imports = new RecordingImportedMessageRepository();
        var result = pollService(List.of(source), imports).runPoll("greenmail-integration:message-id-only-delete");
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(2, result.getImported());
        assertEquals(0, result.getDuplicates());
        assertEquals(2, imports.importedMessages.size());
        assertEquals(List.of("alpha", "beta"), importedSubjects());
        assertEquals(List.of(), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
    }

    @Test
    void pop3ReusedMessageIdImportsBothDistinctMessages() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First POP imported message", "<stable-pop@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "beta", "Second POP imported message variant", "<stable-pop@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult result = pollService(
                List.of(runtimePop3Account()),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:pop3-message-id-dedupe");

        assertEquals(2, result.getFetched());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(2, result.getImported());
        assertEquals(0, result.getDuplicates());
        assertEquals(List.of("alpha", "beta"), importedSubjects());
    }

    @Test
    void runPollFetchesFromSourceAndAppendsIntoDestinationWithoutDuplicatingMessages() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First imported message", "<alpha@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "beta", "Second imported message", "<beta@example.com>");

        PollingService service = new PollingService();
        MailSourceClient mailSourceClient = standaloneMailSourceClient();
        ImapAppendMailDestinationService destinationService = new ImapAppendMailDestinationService();
        configureDestinationMailSessionFactory(destinationService);
        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        ImportDeduplicationService deduplicationService = new ImportDeduplicationService(
                importedMessageRepository,
                new MimeHashService());

        service.mailSourceClient = mailSourceClient;
        service.importDeduplicationService = deduplicationService;
        service.mailDestinationServices = new SingleMailDestinationServices(destinationService);
        service.sourcePollEventService = new NoopSourcePollEventService();
        service.runtimeEmailAccountService = new FixedRuntimeEmailAccountService(List.of(runtimeAccount()));
        service.pollingSettingsService = new FixedPollingSettingsService();
        service.userPollingSettingsService = new FixedUserPollingSettingsService();
        service.sourcePollingSettingsService = new FixedSourcePollingSettingsService();
        service.sourcePollingStateService = new ReadySourcePollingStateService();
        service.manualPollRateLimitService = new ManualPollRateLimitService();

        PollRunResult firstRun = service.runPoll("greenmail-integration:first");

        assertEquals(2, firstRun.getFetched());
        assertEquals(2, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());
        assertTrue(firstRun.getErrorDetails().isEmpty());
        assertEquals(2, importedMessageRepository.importedMessages.size());

        List<String> destinationSubjectsAfterFirstRun = listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER);
        assertEquals(List.of("alpha", "beta"), destinationSubjectsAfterFirstRun);

        PollRunResult secondRun = service.runPoll("greenmail-integration:second");

        assertEquals(2, secondRun.getFetched());
        assertEquals(0, secondRun.getImported());
        assertEquals(2, secondRun.getDuplicates());
        assertTrue(secondRun.getErrorDetails().isEmpty());
        assertEquals(2, importedMessageRepository.importedMessages.size());

        List<String> destinationSubjectsAfterSecondRun = listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER);
        assertEquals(List.of("alpha", "beta"), destinationSubjectsAfterSecondRun);
    }

    @Test
    void runPollUsesConfiguredSourceAndDestinationFoldersInsteadOfInbox() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "inbox-message", "Should stay in the source inbox", "<inbox@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-alpha", "Should be imported from the custom source folder", "<project-alpha@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-beta", "Should also be imported from the custom source folder", "<project-beta@example.com>");

        PollingService service = new PollingService();
        MailSourceClient mailSourceClient = standaloneMailSourceClient();
        ImapAppendMailDestinationService destinationService = new ImapAppendMailDestinationService();
        configureDestinationMailSessionFactory(destinationService);
        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        ImportDeduplicationService deduplicationService = new ImportDeduplicationService(
                importedMessageRepository,
                new MimeHashService());

        service.mailSourceClient = mailSourceClient;
        service.importDeduplicationService = deduplicationService;
        service.mailDestinationServices = new SingleMailDestinationServices(destinationService);
        service.sourcePollEventService = new NoopSourcePollEventService();
        service.runtimeEmailAccountService = new FixedRuntimeEmailAccountService(List.of(runtimeAccount("Projects/2026", "Imported/Projects")));
        service.pollingSettingsService = new FixedPollingSettingsService();
        service.userPollingSettingsService = new FixedUserPollingSettingsService();
        service.sourcePollingSettingsService = new FixedSourcePollingSettingsService();
        service.sourcePollingStateService = new ReadySourcePollingStateService();
        service.manualPollRateLimitService = new ManualPollRateLimitService();

        PollRunResult result = service.runPoll("greenmail-integration:custom-folders");

        assertEquals(2, result.getFetched());
        assertEquals(2, result.getImported());
        assertEquals(0, result.getDuplicates());
        assertTrue(result.getErrorDetails().isEmpty());

        assertEquals(
                List.of("project-alpha", "project-beta"),
                listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, "Imported/Projects"));
        assertEquals(
                List.of(),
                listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, "INBOX"));
    }

    @Test
    void imapFolderAwareSourceIdentityDoesNotTreatDifferentFolderMessagesWithSameUidAsDuplicates() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "inbox-alpha", "Inbox message", "<imap-folder-a@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-beta", "Project message", "<imap-folder-b@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult firstRun = pollService(
                List.of(runtimeAccount("INBOX", DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-folder-identity:first");

        assertEquals(1, firstRun.getFetched());
        assertEquals(1, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());

        PollRunResult secondRun = pollService(
                List.of(runtimeAccount("Projects/2026", DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-folder-identity:second");

        assertEquals(1, secondRun.getFetched());
        assertEquals(1, secondRun.getImported());
        assertEquals(0, secondRun.getDuplicates());
        assertEquals(List.of("inbox-alpha", "project-beta"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    @Test
    void multiFolderImapPollingTracksIndependentPerFolderCheckpointsAndDedupeScopes() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "inbox-alpha", "Inbox message", "<imap-multi-a@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-beta", "Project message", "<imap-multi-b@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();
        RuntimeEmailAccount multiFolderAccount = runtimeAccount("INBOX, Projects/2026", DESTINATION_FOLDER);

        PollRunResult firstRun = pollService(
                List.of(multiFolderAccount),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-multi-folder:first");

        assertEquals(2, firstRun.getFetched());
        assertEquals(2, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());
        assertTrue(sourcePollingStateService.imapCheckpoint(
                "greenmail-source",
                DestinationIdentityKeys.forTarget(multiFolderAccount.destination()),
                "INBOX").isPresent());
        assertTrue(sourcePollingStateService.imapCheckpoint(
                "greenmail-source",
                DestinationIdentityKeys.forTarget(multiFolderAccount.destination()),
                "Projects/2026").isPresent());

        PollRunResult secondRun = pollService(
                List.of(multiFolderAccount),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-multi-folder:second");

        // An empty UID range must not replay the final message in each folder.
        assertTrue(secondRun.getErrorDetails().isEmpty());
        assertEquals(0, secondRun.getFetched());
        assertEquals(0, secondRun.getImported());
        assertEquals(0, secondRun.getDuplicates());

        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-gamma", "Second project message", "<imap-multi-c@example.com>");

        PollRunResult thirdRun = pollService(
                List.of(multiFolderAccount),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-multi-folder:third");

        assertTrue(thirdRun.getErrorDetails().isEmpty());
        assertEquals(1, thirdRun.getFetched());
        assertEquals(1, thirdRun.getImported());
        assertEquals(0, thirdRun.getDuplicates());
        assertEquals(
                List.of("inbox-alpha", "project-beta", "project-gamma"),
                listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    @Test
    void messageThatFailsAfterHigherUidWasImportedIsRetriedOnNextPoll() throws Exception {
        // UID 1 is newer than UID 2, as after copying old mail into a folder, so UID 2 is imported first.
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "low-uid", "Newer message", "<low-uid@example.com>",
                Instant.parse("2026-04-07T10:00:00Z"));
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "high-uid", "Older message", "<high-uid@example.com>",
                Instant.parse("2026-04-06T10:00:00Z"));

        FailingOnceDestinationService destinationService = new FailingOnceDestinationService("<low-uid@example.com>");
        PollingService service = pollService(
                List.of(runtimeGmailApiAccount("INBOX", "")),
                new RecordingImportedMessageRepository(),
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService);

        PollRunResult firstRun = service.runPoll("greenmail-integration:out-of-order:first");

        assertEquals(1, firstRun.getErrorDetails().size());
        assertEquals(List.of("<high-uid@example.com>"), destinationService.importedMessageIds);

        service.runPoll("greenmail-integration:out-of-order:second");

        assertEquals(
                List.of("<high-uid@example.com>", "<low-uid@example.com>"),
                destinationService.importedMessageIds,
                "The message that failed must be imported by the next poll");
    }

    @Test
    void messageThatCouldNotBeReadIsRetriedOnNextPollWhenLaterMessagesSucceeded() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First message", "<alpha-read@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "beta", "Second message", "<beta-read@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "gamma", "Third message", "<gamma-read@example.com>");

        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();
        PollingService service = pollService(
                List.of(runtimeAccount()),
                new RecordingImportedMessageRepository(),
                sourcePollingStateService);
        service.mailSourceClient = MailSourceStandaloneFactory.client(
                new FixedPollingSettingsService(),
                sourcePollingStateService,
                new ReadFailingOnceMimeHashService("<beta-read@example.com>"),
                null,
                null,
                null);

        service.runPoll("greenmail-integration:unreadable:first");

        assertEquals(
                List.of("alpha", "gamma"),
                sortedSubjects(listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER)));

        service.runPoll("greenmail-integration:unreadable:second");

        assertEquals(
                List.of("alpha", "beta", "gamma"),
                sortedSubjects(listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER)),
                "The message that could not be read must be imported by the next poll");
    }

    @Test
    void droppedConnectionDuringDownloadIsRetriedAndNoMessageIsLost() throws Exception {
        appendNumberedMessages(5, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.CLOSE_CONNECTION, 2, 0, 1, 0)) {
            PollingService service = checkpointingPollService(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.NONE));

            PollRunResult result = service.runPoll("greenmail-integration:dropped-connection");

            assertTrue(result.getErrorDetails().isEmpty());
            assertEquals(5, result.getImported());
            assertEquals(numberedSubjects(5), importedSubjects());
        }
    }

    @Test
    void messagesLeftAfterLostConnectionAreReportedAndImportedLater() throws Exception {
        appendNumberedMessages(5, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.CLOSE_CONNECTION, 2, 0, 1, 1)) {
            PollingService service = checkpointingPollService(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.NONE));

            PollRunResult firstRun = service.runPoll("greenmail-integration:lost-connection:first");

            assertEquals(1, firstRun.getImported());
            assertEquals(1, firstRun.getErrorDetails().size(), "A lost connection must be visible");

            PollRunResult secondRun = service.runPoll("greenmail-integration:lost-connection:second");

            assertTrue(secondRun.getErrorDetails().isEmpty());
            assertEquals(numberedSubjects(5), importedSubjects());
        }
    }

    @Test
    void downloadRefusedHalfwayNeverImportsPartialMessageOrDeletesOriginal() throws Exception {
        appendNumberedMessages(3, 50_000);
        // Two download attempts, each followed by the check whether the server has more of the message.
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.REFUSE_DOWNLOAD, 2, 16_384, 4, 0)) {
            PollingService service = checkpointingPollService(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.DELETE));

            PollRunResult firstRun = service.runPoll("greenmail-integration:refused-halfway:first");

            assertEquals("source_message_unreadable", firstRun.getErrorDetails().getFirst().code());
            assertEquals(List.of("message-1", "message-3"), importedSubjects());
            assertEquals(List.of("message-2"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));

            PollRunResult secondRun = service.runPoll("greenmail-integration:refused-halfway:second");

            assertTrue(secondRun.getErrorDetails().isEmpty());
            assertEquals(numberedSubjects(3), importedSubjects());
            assertTrue(textContent(new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(
                    readRawMessage(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER, "message-2"))))
                    .contains("end of message 2"), "The message must be complete");
            assertEquals(List.of(), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        }
    }

    @Test
    void outageOfAllDownloadsNeverSkipsWaitingMail() throws Exception {
        for (FaultyImapProxy.Fault fault : List.of(FaultyImapProxy.Fault.CLOSE_CONNECTION, FaultyImapProxy.Fault.REFUSE_DOWNLOAD)) {
            for (int waiting : new int[] {3, 5}) {
                sourceMail.purgeEmailFromAllMailboxes();
                destinationMail.purgeEmailFromAllMailboxes();
                appendNumberedMessages(waiting, 300);
                try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), fault, 0, 0, Integer.MAX_VALUE, 0)) {
                    CountingFailureStateService states = new CountingFailureStateService();
                    PollingService service = pollService(
                            List.of(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.NONE)),
                            new RecordingImportedMessageRepository(), states);

                    for (int poll = 0; poll < 6; poll++) {
                        PollRunResult result = service.runPoll("greenmail-integration:outage");
                        assertEquals(0, result.getImported());
                        assertEquals(1, result.getErrorDetails().size(), "An outage must be visible");
                    }
                    assertEquals(waiting > 3 ? 6 : 0, states.failures, "Only many failures get a longer cooldown");

                    proxy.recover();
                    assertTrue(service.runPoll("greenmail-integration:recovered").getErrorDetails().isEmpty());
                    assertEquals(numberedSubjects(waiting), importedSubjects(), fault + " with " + waiting + " messages");
                }
            }
        }
    }

    @Test
    void partialOutageDoesNotSkipAGroupOfWaitingMail() throws Exception {
        appendNumberedMessages(9, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.REFUSE_DOWNLOAD, -8, 0, Integer.MAX_VALUE, 0)) {
            CountingFailureStateService states = new CountingFailureStateService();
            PollingService service = pollService(
                    List.of(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.NONE)),
                    new RecordingImportedMessageRepository(), states);
            for (int poll = 0; poll < 12; poll++) {
                assertTrue(service.runPoll("greenmail-integration:partial-outage").getErrorDetails().getFirst().message()
                        .contains("8 messages could not be downloaded"));
            }

            proxy.recover();
            assertTrue(service.runPoll("greenmail-integration:partial-outage:recovered").getErrorDetails().isEmpty());
            assertEquals(numberedSubjects(9), importedSubjects().stream().sorted().toList());
        }
    }

    @Test
    void unreadableMessageRecoversAfterRepeatedFailuresAndNewMail() throws Exception {
        appendNumberedMessages(3, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.REFUSE_DOWNLOAD, 1, 0, Integer.MAX_VALUE, 0)) {
            CountingFailureStateService states = new CountingFailureStateService();
            PollingService service = pollService(
                    List.of(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.DELETE)),
                    new RecordingImportedMessageRepository(), states);
            assertEquals(2, service.runPoll("greenmail-integration:unreadable:first").getImported());

            // Without other mail there is no proof that the server works, so the message keeps its attempts.
            for (int poll = 0; poll < 8; poll++) {
                assertTrue(service.runPoll("greenmail-integration:unreadable:alone").getErrorDetails().getFirst().message().contains("will be retried"));
            }
            for (int number = 4; number <= 7; number++) {
                appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "message-" + number, "New mail",
                        "<numbered-" + number + "@example.com>", Instant.parse("2026-04-07T10:00:00Z").plusSeconds(number));
                PollRunResult result = service.runPoll("greenmail-integration:unreadable:new-mail");
                assertEquals(1, result.getImported(), "One bad message must not hold up new mail");
                assertTrue(result.getErrorDetails().getFirst().message().contains("will be retried"));
            }
            assertEquals(List.of("message-1"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
            assertEquals(0, states.failures);
            proxy.recover();
            assertEquals(1, service.runPoll("greenmail-integration:recovered").getImported());
            assertTrue(listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX").isEmpty());
        }
    }

    @Test
    void partialMessageIsNotImportedWhenServerReportsTooSmallSize() throws Exception {
        appendNumberedMessages(1, 50_000);
        try (FaultyImapProxy proxy = new FaultyImapProxy(
                sourceMail.getImap().getPort(), FaultyImapProxy.Fault.REPORT_SMALLER_SIZES_AND_REFUSE, 0, 16_384, Integer.MAX_VALUE, 0)) {
            PollingService service = checkpointingPollService(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.DELETE));

            assertEquals(1, service.runPoll("greenmail-integration:small-size:first").getErrorDetails().size());
            assertEquals(numberedSubjects(1), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));

            proxy.recover();
            assertTrue(service.runPoll("greenmail-integration:small-size:second").getErrorDetails().isEmpty());
            assertTrue(textContent(new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(
                    readRawMessage(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER, "message-1"))))
                    .contains("end of message 1"), "The message must be complete");
            assertEquals(List.of(), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        }
    }

    @Test
    void refusedDownloadNeverImportsAnEmptyMessage() throws Exception {
        appendNumberedMessages(1, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.REFUSE_DOWNLOAD, 1, 0, 2, 0)) {
            RecordingImportedMessageRepository history = new RecordingImportedMessageRepository();
            PollingService service = pollService(
                    List.of(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.NONE)),
                    history,
                    new InMemoryReadyCheckpointSourcePollingStateService());

            assertEquals(1, service.runPoll("greenmail-integration:refused:first").getErrorDetails().size());
            assertTrue(history.importedMessages.isEmpty());

            service.runPoll("greenmail-integration:refused:second");
            assertEquals(numberedSubjects(1), importedSubjects());
        }
    }

    @Test
    void completeMessagesAreImportedWhenServerReportsWrongSizes() throws Exception {
        appendNumberedMessages(3, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.REPORT_LARGER_SIZES, 1, 0, 0, 0)) {
            PollingService service = checkpointingPollService(proxiedAccount(proxy, SourceFetchMode.POLLING, SourcePostPollAction.NONE));

            PollRunResult result = service.runPoll("greenmail-integration:wrong-sizes");

            assertTrue(result.getErrorDetails().isEmpty());
            assertEquals(numberedSubjects(3), importedSubjects());
        }
    }

    @Test
    void schedulerRetriesFailedIdleImportWhileIdleConnectionIsHealthy() throws Exception {
        retryWhileIdle(true);
    }

    @Test
    void retriesPendingMailEvenWithSafetyPollingDisabled() throws Exception {
        retryWhileIdle(false);
    }

    private void retryWhileIdle(boolean safetyEnabled) throws Exception {
        appendNumberedMessages(1, 300);
        try (FaultyImapProxy proxy = new FaultyImapProxy(sourceMail.getImap().getPort(), FaultyImapProxy.Fault.CLOSE_CONNECTION, 1, 0, 1, 1)) {
            RuntimeEmailAccount account = proxiedAccount(proxy, SourceFetchMode.IDLE, SourcePostPollAction.NONE);
            InMemorySourcePollingStateRepository states = new InMemorySourcePollingStateRepository();
            PollingService service = pollService(List.of(account), new RecordingImportedMessageRepository(),
                    new SourcePollingStateService(states, new InMemorySourceImapCheckpointRepository(), new FixedPollingSettingsService()));
            service.imapIdleHealthService = new dev.inboxbridge.service.mail.ImapIdleHealthService() {
                @Override public boolean isSafetyPollingEnabled() { return safetyEnabled; }
            };
            service.imapIdleHealthService.markConnected(account.id(), Instant.now());

            assertEquals(1, service.runIdleTriggeredPollForSource(account).getErrorDetails().size());
            assertEquals(0, service.runPoll("scheduler").getImported(), "The cooldown must be respected");

            SourcePollingState state = states.findBySourceId(account.id()).orElseThrow();
            state.cooldownUntil = Instant.now().minusSeconds(1);
            state.nextPollAt = state.cooldownUntil;

            assertEquals(1, service.runPoll("scheduler").getImported(), "The failed import must not wait for new mail");
            assertEquals(0, service.runPoll("scheduler").getFetched(), "A healthy source is left to IDLE again");
        }
    }

    @Test
    void greenmailImapFolderNamesDriveGmailFolderLabelMappings() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "inbox-alpha", "Inbox message", "<gmail-label-inbox@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-beta", "Project message", "<gmail-label-project@example.com>");
        RecordingGmailMappingDestinationService destinationService = new RecordingGmailMappingDestinationService();
        RuntimeEmailAccount account = runtimeGmailApiAccount(
                "INBOX, Projects/2026",
                "INBOX=Imported/Inbox;Projects/2026=Imported/Projects");

        PollRunResult result = pollService(
                List.of(account),
                new RecordingImportedMessageRepository(),
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService)
                .runPoll("greenmail-integration:gmail-folder-label-mapping");

        assertEquals(2, result.getFetched());
        assertEquals(2, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(
                List.of("INBOX -> Imported/Inbox", "Projects/2026 -> Imported/Projects"),
                destinationService.imports.stream()
                        .map(ImportedFolderLabel::display)
                        .sorted()
                        .toList());
    }

    @Test
    void gmailInvalidAttachmentDoesNotBlockLaterGreenmailMessages() throws Exception {
        appendMessage(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                "blocked-attachment",
                "Gmail rejects this message",
                "<blocked-attachment@example.com>",
                Instant.parse("2026-07-21T09:40:00Z"));
        appendMessage(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                "valid-after-blocked",
                "Gmail accepts this message",
                "<valid-after-blocked@example.com>",
                Instant.parse("2026-07-21T09:41:00Z"));
        RejectingInvalidAttachmentDestinationService destinationService =
                new RejectingInvalidAttachmentDestinationService("<blocked-attachment@example.com>");

        PollRunResult result = pollService(
                List.of(runtimeGmailApiAccount("INBOX", "INBOX=Imported/Inbox")),
                new RecordingImportedMessageRepository(),
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService)
                .runPoll("greenmail-integration:gmail-invalid-attachment");

        assertEquals(2, result.getFetched());
        assertEquals(1, result.getImported());
        assertEquals(List.of("gmail_invalid_attachment"), result.getErrorDetails().stream()
                .map(error -> error.code())
                .toList());
        assertEquals(List.of("<valid-after-blocked@example.com>"), destinationService.importedMessageIds);
    }

    @Test
    void productionShapedGenericGmailInvalidAttachmentDoesNotBlockLaterGreenmailMessages() throws Exception {
        appendMessage(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                "generic-blocked-attachment",
                "Gmail rejects this message",
                "<generic-blocked-attachment@example.com>",
                Instant.parse("2026-07-30T15:47:00Z"));
        appendMessage(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                "valid-after-generic-blocked",
                "Gmail accepts this message",
                "<valid-after-generic-blocked@example.com>",
                Instant.parse("2026-07-30T15:48:00Z"));
        GenericInvalidAttachmentGmailImportService importService =
                new GenericInvalidAttachmentGmailImportService("<generic-blocked-attachment@example.com>");
        GmailApiMailDestinationService destinationService = new GmailApiMailDestinationService(
                importService,
                new FixedGmailLabelService(),
                new GmailMessageSanitizer());

        PollRunResult result = pollService(
                List.of(runtimeGmailApiAccount("INBOX", "INBOX=Imported/Inbox")),
                new RecordingImportedMessageRepository(),
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService)
                .runPoll("greenmail-integration:gmail-generic-invalid-attachment");

        assertEquals(2, result.getFetched());
        assertEquals(1, result.getImported());
        assertEquals(List.of("gmail_invalid_attachment"), result.getErrorDetails().stream()
                .map(error -> error.code())
                .toList());
        assertEquals(List.of("<valid-after-generic-blocked@example.com>"), importService.importedMessageIds);
    }

    @Test
    void gmailInvalidAttachmentIsRetriedAsSanitizedCopyWhileOriginalStaysInGreenmail() throws Exception {
        appendMessageWithAttachment(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                "sanitize-blocked-attachment",
                "Original body",
                "<sanitize-blocked-attachment@example.com>",
                "malware.exe",
                "dangerous");
        RetryingSanitizedGmailImportService importService = new RetryingSanitizedGmailImportService();
        GmailApiMailDestinationService destinationService = new GmailApiMailDestinationService(
                importService,
                new FixedGmailLabelService(),
                new GmailMessageSanitizer());
        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        RuntimeEmailAccount account = runtimeGmailApiAccount(
                "INBOX",
                "INBOX=Imported/Inbox",
                new SourcePostPollSettings(false, SourcePostPollAction.DELETE, Optional.empty()));

        PollRunResult result = pollService(
                List.of(account),
                importedMessageRepository,
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService)
                .runPoll("greenmail-integration:gmail-sanitized-attachment");

        assertEquals(1, result.getFetched());
        assertEquals(1, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(2, importService.rawMessages.size());
        assertTrue(containsSanitizedHeader(importService.rawMessages.get(1)));
        assertTrue(!containsAttachmentNamed(importService.rawMessages.get(1), "malware.exe"));
        assertEquals(
                List.of("sanitize-blocked-attachment"),
                listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        assertTrue(importedMessageRepository.importedMessages.getFirst().contentSanitized);

        // Replay the preserved original alongside an unrelated, safe message with its ID.
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "safe", "New content",
                "<sanitize-blocked-attachment@example.com>");
        var replay = pollService(List.of(account), importedMessageRepository,
                new ReadySourcePollingStateService(), destinationService).runPoll("greenmail:sanitized-replay");
        assertTrue(replay.getErrorDetails().isEmpty());
        assertEquals(1, replay.getDuplicates());
        assertEquals(1, replay.getImported());
        assertEquals(3, importService.rawMessages.size());
        assertEquals("New content", rawTextContent(importService.rawMessages.getLast()).strip());
        assertEquals(List.of("sanitize-blocked-attachment"),
                listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
    }

    @ParameterizedTest
    @EnumSource(ProtectedMessageKind.class)
    void cryptographicallyProtectedMessagesAreNeverRewrittenOrRetried(ProtectedMessageKind protection) throws Exception {
        String subject = "protected-" + protection.name().toLowerCase(java.util.Locale.ROOT);
        appendProtectedMessageWithAttachment(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                subject,
                "<" + subject + "@example.com>",
                protection);
        byte[] sourceRawMessage = readRawMessage(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                subject);
        AlwaysRejectingGmailImportService importService = new AlwaysRejectingGmailImportService();
        GmailApiMailDestinationService destinationService = new GmailApiMailDestinationService(
                importService,
                new FixedGmailLabelService(),
                new GmailMessageSanitizer());
        RuntimeEmailAccount account = runtimeGmailApiAccount(
                "INBOX",
                "INBOX=Imported/Inbox",
                new SourcePostPollSettings(false, SourcePostPollAction.DELETE, Optional.empty()));

        PollRunResult result = pollService(
                List.of(account),
                new RecordingImportedMessageRepository(),
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService)
                .runPoll("greenmail-integration:gmail-protected-invalid-attachment");

        assertEquals(1, result.getFetched());
        assertEquals(0, result.getImported());
        assertEquals(List.of("gmail_invalid_attachment"), result.getErrorDetails().stream()
                .map(error -> error.code())
                .toList());
        assertEquals(1, importService.rawMessages.size());
        assertArrayEquals(sourceRawMessage, importService.rawMessages.getFirst());
        assertEquals(List.of(subject), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
    }

    @Test
    void prohibitedFileInsideNestedArchiveIsRemovedThroughGreenmailPollingPath() throws Exception {
        byte[] nestedArchive = zipEntry("scripts/payload.js", "dangerous".getBytes(StandardCharsets.UTF_8));
        byte[] outerArchive = zipEntry("nested.zip", nestedArchive);
        appendMessageWithAttachment(
                sourceMail,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "INBOX",
                "sanitize-nested-archive",
                "Original body",
                "<sanitize-nested-archive@example.com>",
                "documents.zip",
                "application/zip",
                outerArchive);
        RetryingSanitizedGmailImportService importService = new RetryingSanitizedGmailImportService();
        GmailApiMailDestinationService destinationService = new GmailApiMailDestinationService(
                importService,
                new FixedGmailLabelService(),
                new GmailMessageSanitizer());

        PollRunResult result = pollService(
                List.of(runtimeGmailApiAccount("INBOX", "INBOX=Imported/Inbox")),
                new RecordingImportedMessageRepository(),
                new InMemoryReadyCheckpointSourcePollingStateService(),
                destinationService)
                .runPoll("greenmail-integration:gmail-sanitized-nested-archive");

        assertEquals(1, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(2, importService.rawMessages.size());
        assertTrue(!containsAttachmentNamed(importService.rawMessages.get(1), "documents.zip"));
        assertTrue(rawTextContent(importService.rawMessages.get(1)).contains("nested.zip!/scripts/payload.js"));
    }

    @Test
    void fullPollingPathRoutesConfiguredSourceSpamFolderToDestinationJunkFolder() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "inbox-alpha", "Inbox message", "<poll-spam-route-inbox@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Spam", "spam-alpha", "Spam false positive", "<poll-spam-route-spam@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Junk", "junk-alpha", "Junk false positive", "<poll-spam-route-junk@example.com>");

        PollRunResult result = pollService(runtimeAccountWithSpamJunkRouting()).runPoll("greenmail-integration:spam-junk-routing");

        assertEquals(3, result.getFetched());
        assertEquals(3, result.getImported());
        assertEquals(0, result.getDuplicates());
        assertEquals(2, result.getSpamJunkMessageCount());
        assertEquals(List.of("greenmail-spam-source -> Spam, Junk (2)"), result.getSpamJunkFolderSummaries());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(List.of("inbox-alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        assertEquals(List.of("junk-alpha", "spam-alpha"), sortedSubjects(listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, "Junk")));
    }

    @Test
    void imapReusedMessageIdImportsDifferentContentAcrossFolders() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "inbox-alpha", "Inbox variant", "<imap-stable-message@example.com>");
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "project-alpha", "Project variant", "<imap-stable-message@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult firstRun = pollService(
                List.of(runtimeAccount("INBOX", DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-folder-message-id:first");

        assertEquals(1, firstRun.getFetched());
        assertEquals(1, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());

        PollRunResult secondRun = pollService(
                List.of(runtimeAccount("Projects/2026", DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-folder-message-id:second");

        assertEquals(1, secondRun.getFetched());
        assertEquals(1, secondRun.getImported());
        assertEquals(0, secondRun.getDuplicates());
        assertEquals(List.of("inbox-alpha", "project-alpha"), importedSubjects());
    }

    @Test
    void imapMovedMessageIsRecognizedAsAlreadyImportedAfterFolderSwitch() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "moved-alpha", "Same moved message", "<imap-moved-message@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult firstRun = pollService(
                List.of(runtimeAccount("INBOX", DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-moved-message:first");

        assertEquals(1, firstRun.getFetched());
        assertEquals(1, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());
        assertEquals(List.of("moved-alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));

        moveMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "Projects/2026", "moved-alpha");

        PollRunResult secondRun = pollService(
                List.of(runtimeAccount("Projects/2026", DESTINATION_FOLDER)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPoll("greenmail-integration:imap-moved-message:second");

        assertEquals(1, secondRun.getFetched());
        assertEquals(0, secondRun.getImported());
        assertEquals(1, secondRun.getDuplicates());
        assertEquals(List.of(), listSubjectsIfFolderExists(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        assertEquals(List.of("moved-alpha"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026"));
        assertEquals(List.of("moved-alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    @Test
    void userScopedAndAllUsersPollingNeverMixMessagesAcrossUserDestinations() throws Exception {
        String aliceSourceOne = "alice-one@example.com";
        String aliceSourceTwo = "alice-two@example.com";
        String bobSourceOne = "bob-one@example.com";
        String bobSourceTwo = "bob-two@example.com";
        String sharedSourcePassword = "Source#456";
        String aliceDestination = "alice-destination@example.com";
        String bobDestination = "bob-destination@example.com";
        String sharedDestinationPassword = "Destination#456";

        sourceMail.setUser(aliceSourceOne, sharedSourcePassword);
        sourceMail.setUser(aliceSourceTwo, sharedSourcePassword);
        sourceMail.setUser(bobSourceOne, sharedSourcePassword);
        sourceMail.setUser(bobSourceTwo, sharedSourcePassword);
        destinationMail.setUser(aliceDestination, sharedDestinationPassword);
        destinationMail.setUser(bobDestination, sharedDestinationPassword);

        appendMessage(sourceMail, aliceSourceOne, sharedSourcePassword, "INBOX", "alice-one-1", "Alice source one message", "<alice-one-1@example.com>");
        appendMessage(sourceMail, aliceSourceTwo, sharedSourcePassword, "INBOX", "alice-two-1", "Alice source two message", "<alice-two-1@example.com>");
        appendMessage(sourceMail, bobSourceOne, sharedSourcePassword, "INBOX", "bob-one-1", "Bob source one message", "<bob-one-1@example.com>");
        appendMessage(sourceMail, bobSourceTwo, sharedSourcePassword, "INBOX", "bob-two-1", "Bob source two message", "<bob-two-1@example.com>");

        PollingService service = new PollingService();
        MailSourceClient mailSourceClient = standaloneMailSourceClient();
        ImapAppendMailDestinationService destinationService = new ImapAppendMailDestinationService();
        configureDestinationMailSessionFactory(destinationService);
        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        ImportDeduplicationService deduplicationService = new ImportDeduplicationService(
                importedMessageRepository,
                new MimeHashService());

        service.mailSourceClient = mailSourceClient;
        service.importDeduplicationService = deduplicationService;
        service.mailDestinationServices = new SingleMailDestinationServices(destinationService);
        service.sourcePollEventService = new NoopSourcePollEventService();
        service.runtimeEmailAccountService = new FixedRuntimeEmailAccountService(List.of(
                runtimeAccount("alice-source-one", ALICE_USER_ID, "alice", aliceSourceOne, sharedSourcePassword, aliceDestination, sharedDestinationPassword),
                runtimeAccount("alice-source-two", ALICE_USER_ID, "alice", aliceSourceTwo, sharedSourcePassword, aliceDestination, sharedDestinationPassword),
                runtimeAccount("bob-source-one", BOB_USER_ID, "bob", bobSourceOne, sharedSourcePassword, bobDestination, sharedDestinationPassword),
                runtimeAccount("bob-source-two", BOB_USER_ID, "bob", bobSourceTwo, sharedSourcePassword, bobDestination, sharedDestinationPassword)));
        service.pollingSettingsService = new FixedPollingSettingsService();
        service.userPollingSettingsService = new FixedUserPollingSettingsService();
        service.sourcePollingSettingsService = new FixedSourcePollingSettingsService();
        service.sourcePollingStateService = new ReadySourcePollingStateService();
        service.manualPollRateLimitService = new ManualPollRateLimitService();

        PollRunResult aliceRun = service.runPollForUser(userActor(ALICE_USER_ID), "greenmail-integration:user-alice");

        assertEquals(2, aliceRun.getFetched());
        assertEquals(2, aliceRun.getImported());
        assertEquals(0, aliceRun.getDuplicates());
        assertTrue(aliceRun.getErrorDetails().isEmpty());
        assertEquals(
                List.of("alice-one-1", "alice-two-1"),
                sortedSubjects(listSubjects(destinationMail, aliceDestination, sharedDestinationPassword, DESTINATION_FOLDER)));
        assertEquals(
                List.of(),
                listSubjectsIfFolderExists(destinationMail, bobDestination, sharedDestinationPassword, DESTINATION_FOLDER));

        PollRunResult allUsersRun = service.runPollForAllUsers(adminActor(1L), "greenmail-integration:all-users");

        assertEquals(4, allUsersRun.getFetched());
        assertEquals(2, allUsersRun.getImported());
        assertEquals(2, allUsersRun.getDuplicates());
        assertTrue(allUsersRun.getErrorDetails().isEmpty());
        assertEquals(
                List.of("alice-one-1", "alice-two-1"),
                sortedSubjects(listSubjects(destinationMail, aliceDestination, sharedDestinationPassword, DESTINATION_FOLDER)));
        assertEquals(
                List.of("bob-one-1", "bob-two-1"),
                sortedSubjects(listSubjects(destinationMail, bobDestination, sharedDestinationPassword, DESTINATION_FOLDER)));
        assertTrue(listSubjects(destinationMail, aliceDestination, sharedDestinationPassword, DESTINATION_FOLDER)
                .stream()
                .noneMatch((subject) -> subject.startsWith("bob-")));
        assertTrue(listSubjects(destinationMail, bobDestination, sharedDestinationPassword, DESTINATION_FOLDER)
                .stream()
                .noneMatch((subject) -> subject.startsWith("alice-")));
    }

    @Test
    void pop3SourcesNeverMixMessagesAcrossDifferentUserDestinations() throws Exception {
        String aliceSource = "alice-pop@example.com";
        String bobSource = "bob-pop@example.com";
        String sharedSourcePassword = "Source#Pop";
        String aliceDestination = "alice-pop-destination@example.com";
        String bobDestination = "bob-pop-destination@example.com";
        String sharedDestinationPassword = "Destination#Pop";

        sourceMail.setUser(aliceSource, sharedSourcePassword);
        sourceMail.setUser(bobSource, sharedSourcePassword);
        destinationMail.setUser(aliceDestination, sharedDestinationPassword);
        destinationMail.setUser(bobDestination, sharedDestinationPassword);

        appendMessage(sourceMail, aliceSource, sharedSourcePassword, "INBOX", "alice-pop-1", "Alice POP message", "<alice-pop-1@example.com>");
        appendMessage(sourceMail, bobSource, sharedSourcePassword, "INBOX", "bob-pop-1", "Bob POP message", "<bob-pop-1@example.com>");

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();
        InMemoryReadyCheckpointSourcePollingStateService sourcePollingStateService = new InMemoryReadyCheckpointSourcePollingStateService();

        PollRunResult result = pollService(
                List.of(
                        runtimePop3Account("alice-pop-source", ALICE_USER_ID, "alice", aliceSource, sharedSourcePassword, "user-destination:7:pop", aliceDestination, sharedDestinationPassword),
                        runtimePop3Account("bob-pop-source", BOB_USER_ID, "bob", bobSource, sharedSourcePassword, "user-destination:8:pop", bobDestination, sharedDestinationPassword)),
                importedMessageRepository,
                sourcePollingStateService)
                .runPollForAllUsers(adminActor(1L), "greenmail-integration:pop3-all-users");

        assertEquals(2, result.getFetched());
        assertEquals(2, result.getImported());
        assertEquals(0, result.getDuplicates());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(List.of("alice-pop-1"), listSubjects(destinationMail, aliceDestination, sharedDestinationPassword, DESTINATION_FOLDER));
        assertEquals(List.of("bob-pop-1"), listSubjects(destinationMail, bobDestination, sharedDestinationPassword, DESTINATION_FOLDER));
    }

    @Test
    void switchingDestinationMailboxReimportsExistingSourceMailOnlyForTheNewDestination() throws Exception {
        Random random = new Random(20260404L);
        String sharedSourcePassword = "Source#789";
        String sharedDestinationPassword = "Destination#789";
        String firstDestinationUsername = "primary-destination@example.com";
        String secondDestinationUsername = "secondary-destination@example.com";
        List<String> sourceUsernames = List.of(
                "switch-source-one@example.com",
                "switch-source-two@example.com",
                "switch-source-three@example.com");
        List<RuntimeEmailAccount> primaryDestinationAccounts = new ArrayList<>();
        List<RuntimeEmailAccount> secondaryDestinationAccounts = new ArrayList<>();
        List<String> expectedSubjects = new ArrayList<>();
        int expectedTotalMessages = 0;

        destinationMail.setUser(firstDestinationUsername, sharedDestinationPassword);
        destinationMail.setUser(secondDestinationUsername, sharedDestinationPassword);

        for (int sourceIndex = 0; sourceIndex < sourceUsernames.size(); sourceIndex += 1) {
            String sourceUsername = sourceUsernames.get(sourceIndex);
            sourceMail.setUser(sourceUsername, sharedSourcePassword);
            String sourceId = "switch-source-" + (sourceIndex + 1);
            int sourceMessageCount = 1 + random.nextInt(4);
            expectedTotalMessages += sourceMessageCount;

            for (int messageIndex = 1; messageIndex <= sourceMessageCount; messageIndex += 1) {
                String subject = sourceId + "-message-" + messageIndex;
                appendMessage(
                        sourceMail,
                        sourceUsername,
                        sharedSourcePassword,
                        "INBOX",
                        subject,
                        "Mailbox switch regression message " + messageIndex,
                        "<" + subject + "@example.com>");
                expectedSubjects.add(subject);
            }

            primaryDestinationAccounts.add(runtimeAccount(
                    sourceId,
                    ALICE_USER_ID,
                    "alice",
                    sourceUsername,
                    sharedSourcePassword,
                    "user-destination:7:primary",
                    firstDestinationUsername,
                    sharedDestinationPassword));
            secondaryDestinationAccounts.add(runtimeAccount(
                    sourceId,
                    ALICE_USER_ID,
                    "alice",
                    sourceUsername,
                    sharedSourcePassword,
                    "user-destination:7:secondary",
                    secondDestinationUsername,
                    sharedDestinationPassword));
        }

        RecordingImportedMessageRepository importedMessageRepository = new RecordingImportedMessageRepository();

        PollRunResult firstRun = pollService(primaryDestinationAccounts, importedMessageRepository)
                .runPoll("greenmail-integration:destination-switch:first");

        assertEquals(expectedTotalMessages, firstRun.getFetched());
        assertEquals(expectedTotalMessages, firstRun.getImported());
        assertEquals(0, firstRun.getDuplicates());
        assertTrue(firstRun.getErrorDetails().isEmpty());
        assertEquals(sortedSubjects(expectedSubjects), sortedSubjects(listSubjects(
                destinationMail,
                firstDestinationUsername,
                sharedDestinationPassword,
                DESTINATION_FOLDER)));
        assertEquals(expectedTotalMessages, importedMessageRepository.importedMessages.size());

        PollRunResult secondRun = pollService(primaryDestinationAccounts, importedMessageRepository)
                .runPoll("greenmail-integration:destination-switch:second");

        assertEquals(expectedTotalMessages, secondRun.getFetched());
        assertEquals(0, secondRun.getImported());
        assertEquals(expectedTotalMessages, secondRun.getDuplicates());
        assertTrue(secondRun.getErrorDetails().isEmpty());
        assertEquals(sortedSubjects(expectedSubjects), sortedSubjects(listSubjects(
                destinationMail,
                firstDestinationUsername,
                sharedDestinationPassword,
                DESTINATION_FOLDER)));
        assertEquals(expectedTotalMessages, importedMessageRepository.importedMessages.size());

        PollRunResult thirdRun = pollService(secondaryDestinationAccounts, importedMessageRepository)
                .runPoll("greenmail-integration:destination-switch:third");

        assertEquals(expectedTotalMessages, thirdRun.getFetched());
        assertEquals(expectedTotalMessages, thirdRun.getImported());
        assertEquals(0, thirdRun.getDuplicates());
        assertTrue(thirdRun.getErrorDetails().isEmpty());
        assertEquals(sortedSubjects(expectedSubjects), sortedSubjects(listSubjects(
                destinationMail,
                secondDestinationUsername,
                sharedDestinationPassword,
                DESTINATION_FOLDER)));
        assertEquals(expectedTotalMessages * 2, importedMessageRepository.importedMessages.size());

        PollRunResult fourthRun = pollService(primaryDestinationAccounts, importedMessageRepository)
                .runPoll("greenmail-integration:destination-switch:fourth");

        assertEquals(expectedTotalMessages, fourthRun.getFetched());
        assertEquals(0, fourthRun.getImported());
        assertEquals(expectedTotalMessages, fourthRun.getDuplicates());
        assertTrue(fourthRun.getErrorDetails().isEmpty());
        assertEquals(sortedSubjects(expectedSubjects), sortedSubjects(listSubjects(
                destinationMail,
                firstDestinationUsername,
                sharedDestinationPassword,
                DESTINATION_FOLDER)));
        assertEquals(sortedSubjects(expectedSubjects), sortedSubjects(listSubjects(
                destinationMail,
                secondDestinationUsername,
                sharedDestinationPassword,
                DESTINATION_FOLDER)));
        assertEquals(expectedTotalMessages * 2, importedMessageRepository.importedMessages.size());
    }

    @Test
    void runPollCanMarkSourceMessagesReadAndMoveThemAfterImport() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "alpha", "First imported message", "<alpha@example.com>");
        ensureFolderExists(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Processed");

        PollRunResult result = pollService(runtimeAccountWithPostPollSettings(new SourcePostPollSettings(
                true,
                SourcePostPollAction.MOVE,
                Optional.of("Processed"))))
                .runPoll("greenmail-integration:move-and-read");

        assertEquals(1, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(List.of("alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        assertEquals(List.of(), listSubjectsIfFolderExists(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        assertEquals(List.of("alpha"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Processed"));
        assertEquals(List.of(), listUnreadSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Processed"));
    }

    @Test
    void runPollCanApplyPostPollMoveFromSecondaryConfiguredFolder() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026", "delta", "Imported from a secondary folder", "<delta@example.com>");
        ensureFolderExists(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Processed");

        PollRunResult result = pollService(runtimeAccountWithPostPollSettings(
                "INBOX, Projects/2026",
                new SourcePostPollSettings(
                        true,
                        SourcePostPollAction.MOVE,
                        Optional.of("Processed"))))
                .runPoll("greenmail-integration:move-and-read-secondary-folder");

        assertEquals(1, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(List.of("delta"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        assertEquals(List.of(), listSubjectsIfFolderExists(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Projects/2026"));
        assertEquals(List.of("delta"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Processed"));
        assertEquals(List.of(), listUnreadSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "Processed"));
    }

    @Test
    void selectiveExpungeLeavesOtherClientsDeletionFlagsAlone() throws Exception {
        appendNumberedMessages(2, 300);
        var source = runtimeAccountWithPostPollSettings(new SourcePostPollSettings(
                false, SourcePostPollAction.DELETE, Optional.empty()));
        var client = MailSourceStandaloneFactory.client(new FixedPollingSettingsService(), null, null, null, null, null);
        var message = client.fetch(source, 2).stream().max(java.util.Comparator.comparingLong(item -> item.uid())).orElseThrow();
        try (Store store = Session.getInstance(new Properties()).getStore("imap")) {
            store.connect("127.0.0.1", sourceMail.getImap().getPort(), SOURCE_USERNAME, SOURCE_PASSWORD);
            Folder folder = store.getFolder("INBOX");
            folder.open(Folder.READ_WRITE);
            folder.getMessage(1).setFlag(jakarta.mail.Flags.Flag.DELETED, true);
            folder.close(false);
            client.applyPostPollSettings(source, message);
            folder.open(Folder.READ_ONLY);
            assertEquals(1, folder.getMessageCount());
            assertEquals("message-1", folder.getMessage(1).getSubject());
            assertTrue(folder.getMessage(1).isSet(jakarta.mail.Flags.Flag.DELETED));
            folder.close(false);
        }
    }

    @Test
    void failedMoveDoesNotMarkOrDeleteOriginal() throws Exception {
        appendNumberedMessages(1, 200);
        var result = pollService(runtimeAccountWithPostPollSettings(new SourcePostPollSettings(
                true, SourcePostPollAction.MOVE, Optional.of("Missing")))).runPoll("greenmail-integration:failed-move");
        assertEquals(1, result.getErrorDetails().size());
        assertEquals(List.of("message-1"), listUnreadSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
        assertEquals(List.of("message-1"), importedSubjects());
    }

    @Test
    void runPollCanDeleteSourceMessagesAfterImport() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "beta", "Delete after import", "<beta@example.com>");

        PollRunResult result = pollService(runtimeAccountWithPostPollSettings(new SourcePostPollSettings(
                false,
                SourcePostPollAction.DELETE,
                Optional.empty())))
                .runPoll("greenmail-integration:delete");

        assertEquals(1, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(List.of("beta"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        assertEquals(List.of(), listSubjectsIfFolderExists(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
    }

    @Test
    void runPollCanMarkSourceMessagesForwardedAfterImport() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "gamma", "Mark forwarded after import", "<gamma@example.com>");

        PollRunResult result = pollService(runtimeAccountWithPostPollSettings(new SourcePostPollSettings(
                false,
                SourcePostPollAction.FORWARDED,
                Optional.empty())))
                .runPoll("greenmail-integration:forwarded");

        assertEquals(1, result.getImported());
        assertTrue(result.getErrorDetails().isEmpty());
        assertEquals(List.of("gamma"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        assertTrue(messageHasUserFlag(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "gamma", "$Forwarded"));
    }

    @Test
    void schedulerSkipsIdleSourcesButIdleTriggeredRunsStillImportViaImapAppend() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "idle-alpha", "Imported by idle trigger", "<idle-alpha@example.com>");

        RuntimeEmailAccount idleAccount = runtimeAccountWithFetchMode(SourceFetchMode.IDLE);
        PollingService service = pollService(idleAccount);

        PollRunResult schedulerRun = service.runPoll("scheduler");

        assertEquals(0, schedulerRun.getFetched());
        assertEquals(0, schedulerRun.getImported());
        assertTrue(schedulerRun.getErrorDetails().isEmpty());
        assertEquals(List.of(), listSubjectsIfFolderExists(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));

        PollRunResult idleRun = service.runIdleTriggeredPollForSource(idleAccount);

        assertEquals(1, idleRun.getFetched());
        assertEquals(1, idleRun.getImported());
        assertTrue(idleRun.getErrorDetails().isEmpty());
        assertEquals(List.of("idle-alpha"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    @Test
    void safetyPollRetrievesMissedIdleMailEvenWhenWatchersAreReportedHealthy() throws Exception {
        appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "missed-notification", "Catch-up", "<missed-idle@example.com>");
        RuntimeEmailAccount account = runtimeAccountWithFetchMode(SourceFetchMode.IDLE);
        RecordingImportedMessageRepository history = new RecordingImportedMessageRepository();
        PollingService service = pollService(List.of(account), history);
        service.imapIdleHealthService = new dev.inboxbridge.service.mail.ImapIdleHealthService();
        service.imapIdleHealthService.markConnected(account.id(), Instant.now());
        assertEquals(0, service.runPoll("scheduler").getImported(), "Fresh IDLE connection must suppress the safety poll");
        assertTrue(history.importedMessages.isEmpty());
        service.imapIdleHealthService.markConnected(account.id(), Instant.now().minusSeconds(31 * 60));

        PollRunResult first = service.runPoll("scheduler");
        assertEquals(1, first.getImported());
        assertTrue(first.getErrorDetails().isEmpty());
        assertEquals(List.of("missed-notification"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
        PollRunResult second = service.runPoll("scheduler");
        assertEquals(0, second.getImported());
        assertEquals(1, history.importedMessages.size());
        assertEquals(1, listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER).size());
    }

    @Test
    void idleNotificationDeliversNewAttachmentExactlyOnceAfterInitialCatchUp() throws Exception {
        var account = runtimeAccountWithFetchMode(SourceFetchMode.IDLE);
        var pipeline = checkpointingPollService(account);
        var health = new ImapIdleHealthService();
        var deliveries = new java.util.concurrent.CopyOnWriteArrayList<String>();
        pipeline.sourcePollEventService = new SourcePollEventService() {
            @Override
            public void record(String sourceId, String trigger, Instant startedAt, Instant finishedAt, int fetched,
                    int imported, long importedBytes, int duplicates, int spamJunkMessageCount, String actorUsername,
                    String executionSurface, String error, PollDecisionSnapshot decisionSnapshot) {
                if (imported > 0) deliveries.add(trigger);
            }
        };
        try (var watcher = new AcceleratedIdleWatcher(pipeline.runtimeEmailAccountService, pipeline, health)) {
            watcher.refresh();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!health.isHealthy(account.id()) && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(health.isHealthy(account.id()), "IMAP watcher did not connect");
            // Drain the initial connection event before delivery so it cannot stand in for a notification.
            watcher.drain();
            assertTrue(deliveries.isEmpty());

            byte[] attachment = new byte[40_000];
            new Random(42).nextBytes(attachment);
            appendMessageWithAttachment(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "idle-attachment",
                    "New mail", "<idle-attachment@example.test>", "sample.bin", "application/octet-stream", attachment);
            deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
            while (deliveries.isEmpty() && System.nanoTime() < deadline) {
                watcher.drain();
                if (deliveries.isEmpty()) Thread.sleep(20);
            }
            assertEquals(List.of("idle-source"), deliveries);
            watcher.drain();
            var replay = pipeline.runIdleCatchUpForSource(account);
            assertTrue(replay.getErrorDetails().isEmpty());
            assertEquals(0, replay.getImported());
            assertEquals(List.of("idle-attachment"), importedSubjects());
            assertEquals(List.of("idle-attachment"), listSubjects(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX"));
            byte[] raw = readRawMessage(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD,
                    DESTINATION_FOLDER, "idle-attachment");
            var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(raw));
            var parts = (Multipart) message.getContent();
            assertEquals(2, parts.getCount());
            try (var received = parts.getBodyPart(1).getInputStream()) {
                assertArrayEquals(attachment, received.readAllBytes());
            }
        }
    }

    @Test
    void silentOpenWatchTimesOutReconnectsAndImportsMissedMailExactlyOnce() throws Exception {
        try (var proxy = new dev.inboxbridge.testsupport.SilentImapProxy(sourceMail.getImap().getPort())) {
            var original = runtimeAccountWithFetchMode(SourceFetchMode.IDLE);
            var account = new RuntimeEmailAccount(original.id(), original.ownerKind(), original.ownerUserId(),
                    original.ownerUsername(), true, original.protocol(), "127.0.0.1", proxy.port(), false,
                    original.authMethod(), original.oauthProvider(), original.username(), original.password(), "",
                    original.folder(), false, SourceFetchMode.IDLE, original.customLabel(), original.destination());
            var history = new RecordingImportedMessageRepository();
            var pipeline = pollService(List.of(account), history);
            var health = new dev.inboxbridge.service.mail.ImapIdleHealthService();
            try (var watcher = new dev.inboxbridge.service.mail.AcceleratedIdleWatcher(
                    new FixedRuntimeEmailAccountService(List.of(account)), pipeline, health)) {
                watcher.refresh();
                long initialDeadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
                while (!health.isHealthy(account.id()) && System.nanoTime() < initialDeadline) Thread.sleep(10);
                assertTrue(health.isHealthy(account.id()));
                watcher.drain(); // Complete initial catch-up before injecting the failure.
                assertTrue(history.importedMessages.isEmpty());
                Instant firstConnection = health.watchStates(account.id()).getFirst().lastConnectedAt();
                proxy.silenceWatch();
                appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "silent-watch-mail", "missed mail", "<silent-watch@example.com>");
                assertTrue(proxy.responseSuppressed.await(2, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(proxy.firstConnectionOpen(), "Failure must leave TCP open");
                assertTrue(health.isHealthy(account.id()), "No disconnection notification has arrived");
                assertTrue(history.importedMessages.isEmpty());
                long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
                while (history.importedMessages.isEmpty() && System.nanoTime() < deadline) {
                    watcher.drain(); Thread.sleep(20);
                }
                assertTrue(health.watchStates(account.id()).getFirst().lastConnectedAt().isAfter(firstConnection));
                assertEquals(1, history.importedMessages.size());
                assertEquals(List.of("silent-watch-mail"), listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
                watcher.drain(); pipeline.runIdleCatchUpForSource(account);
                assertEquals(1, history.importedMessages.size());
                assertEquals(1, listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER).size());
            }
        }
    }

    private PollingService checkpointingPollService(RuntimeEmailAccount account) {
        return pollService(List.of(account), new RecordingImportedMessageRepository(), new InMemoryReadyCheckpointSourcePollingStateService());
    }

    private void appendNumberedMessages(int count, int size) throws Exception {
        for (int number = 1; number <= count; number++) {
            appendMessage(sourceMail, SOURCE_USERNAME, SOURCE_PASSWORD, "INBOX", "message-" + number,
                    "A line of text\r\n".repeat(size / 16) + "end of message " + number, "<numbered-" + number + "@example.com>",
                    Instant.parse("2026-04-06T10:00:00Z").plusSeconds(number * 60L));
        }
    }

    private static List<String> numberedSubjects(int count) {
        return java.util.stream.IntStream.rangeClosed(1, count).mapToObj(number -> "message-" + number).toList();
    }

    private List<String> importedSubjects() throws Exception {
        return sortedSubjects(listSubjects(destinationMail, DESTINATION_USERNAME, DESTINATION_PASSWORD, DESTINATION_FOLDER));
    }

    private RuntimeEmailAccount proxiedAccount(FaultyImapProxy proxy, SourceFetchMode fetchMode, SourcePostPollAction action) {
        RuntimeEmailAccount account = runtimeAccountWithFetchMode(fetchMode);
        return new RuntimeEmailAccount(
                account.id(), account.ownerKind(), account.ownerUserId(), account.ownerUsername(), account.enabled(),
                account.protocol(), account.host(), proxy.port(), account.tls(), account.authMethod(), account.oauthProvider(),
                account.username(), account.password(), account.oauthRefreshToken(), account.folder(), account.unreadOnly(),
                account.fetchMode(), account.customLabel(), account.folderLabelMappings(),
                account.spamJunkStrategy(), account.spamJunkSourceFolder(),
                new SourcePostPollSettings(false, action, Optional.empty()), account.destination());
    }

    private PollingService pollService(RuntimeEmailAccount runtimeAccount) {
        return pollService(List.of(runtimeAccount), new RecordingImportedMessageRepository());
    }

    private PollingService pollService(List<RuntimeEmailAccount> runtimeAccounts, RecordingImportedMessageRepository importedMessageRepository) {
        return pollService(runtimeAccounts, importedMessageRepository, new ReadySourcePollingStateService());
    }

    private PollingService pollService(
            List<RuntimeEmailAccount> runtimeAccounts,
            RecordingImportedMessageRepository importedMessageRepository,
            SourcePollingStateService sourcePollingStateService) {
        ImapAppendMailDestinationService destinationService = new ImapAppendMailDestinationService();
        configureDestinationMailSessionFactory(destinationService);
        return pollService(runtimeAccounts, importedMessageRepository, sourcePollingStateService, destinationService);
    }

    private PollingService pollService(
            List<RuntimeEmailAccount> runtimeAccounts,
            RecordingImportedMessageRepository importedMessageRepository,
            SourcePollingStateService sourcePollingStateService,
            MailDestinationService destinationService) {
        PollingService service = new PollingService();
        MailSourceClient mailSourceClient = standaloneMailSourceClient(sourcePollingStateService);
        ImportDeduplicationService deduplicationService = new ImportDeduplicationService(
                importedMessageRepository,
                new MimeHashService());

        service.mailSourceClient = mailSourceClient;
        service.importDeduplicationService = deduplicationService;
        service.mailDestinationServices = new SingleMailDestinationServices(destinationService);
        service.sourcePollEventService = new NoopSourcePollEventService();
        service.runtimeEmailAccountService = new FixedRuntimeEmailAccountService(runtimeAccounts);
        service.pollingSettingsService = new FixedPollingSettingsService();
        service.userPollingSettingsService = new FixedUserPollingSettingsService();
        service.sourcePollingSettingsService = new FixedSourcePollingSettingsService();
        service.sourcePollingStateService = sourcePollingStateService;
        service.manualPollRateLimitService = new ManualPollRateLimitService();
        return service;
    }

    private RuntimeEmailAccount runtimeAccount() {
        return runtimeAccount("INBOX", DESTINATION_FOLDER);
    }

    private RuntimeEmailAccount runtimeAccount(String sourceFolder, String destinationFolder) {
        return runtimeAccount(sourceFolder, destinationFolder, SourceFetchMode.POLLING);
    }

    private RuntimeEmailAccount runtimeAccountWithFetchMode(SourceFetchMode fetchMode) {
        return runtimeAccount("INBOX", DESTINATION_FOLDER, fetchMode);
    }

    private RuntimeEmailAccount runtimePop3Account() {
        return runtimePop3Account("user-destination:7", DESTINATION_USERNAME, DESTINATION_FOLDER);
    }

    private RuntimeEmailAccount runtimePop3Account(String destinationKey, String destinationUsername, String destinationFolder) {
        return runtimePop3Account(
                "greenmail-source-pop",
                7L,
                "alice",
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                destinationKey,
                destinationUsername,
                DESTINATION_PASSWORD,
                destinationFolder);
    }

    private RuntimeEmailAccount runtimePop3Account(
            String sourceId,
            Long userId,
            String ownerUsername,
            String sourceUsername,
            String sourcePassword,
            String destinationKey,
            String destinationUsername,
            String destinationPassword) {
        return runtimePop3Account(
                sourceId,
                userId,
                ownerUsername,
                sourceUsername,
                sourcePassword,
                destinationKey,
                destinationUsername,
                destinationPassword,
                DESTINATION_FOLDER);
    }

    private RuntimeEmailAccount runtimePop3Account(
            String sourceId,
            Long userId,
            String ownerUsername,
            String sourceUsername,
            String sourcePassword,
            String destinationKey,
            String destinationUsername,
            String destinationPassword,
            String destinationFolder) {
        return new RuntimeEmailAccount(
                sourceId,
                "USER",
                userId,
                ownerUsername,
                true,
                InboxBridgeConfig.Protocol.POP3,
                "127.0.0.1",
                sourceMail.getPop3().getPort(),
                false,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                sourceUsername,
                sourcePassword,
                "",
                Optional.empty(),
                false,
                Optional.of("Imported/Test"),
                new ImapAppendDestinationTarget(
                        destinationKey,
                        userId,
                        ownerUsername,
                        UserMailDestinationConfigService.PROVIDER_CUSTOM,
                        "127.0.0.1",
                        destinationMail.getImaps().getPort(),
                        true,
                        InboxBridgeConfig.AuthMethod.PASSWORD,
                        InboxBridgeConfig.OAuthProvider.NONE,
                        destinationUsername,
                        destinationPassword,
                        destinationFolder));
    }

    private RuntimeEmailAccount runtimeAccount(String sourceFolder, String destinationFolder, SourceFetchMode fetchMode) {
        return new RuntimeEmailAccount(
                "greenmail-source",
                "USER",
                7L,
                "alice",
                true,
                InboxBridgeConfig.Protocol.IMAP,
                "127.0.0.1",
                sourceMail.getImap().getPort(),
                false,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "",
                Optional.of(sourceFolder),
                false,
                fetchMode,
                Optional.of("Imported/Test"),
                new ImapAppendDestinationTarget(
                        "user-destination:7",
                        7L,
                        "alice",
                        UserMailDestinationConfigService.PROVIDER_CUSTOM,
                        "127.0.0.1",
                        destinationMail.getImaps().getPort(),
                        true,
                        InboxBridgeConfig.AuthMethod.PASSWORD,
                        InboxBridgeConfig.OAuthProvider.NONE,
                        DESTINATION_USERNAME,
                        DESTINATION_PASSWORD,
                        destinationFolder));
    }

    private RuntimeEmailAccount runtimeGmailApiAccount(String sourceFolders, String folderLabelMappings) {
        return runtimeGmailApiAccount(sourceFolders, folderLabelMappings, SourcePostPollSettings.none());
    }

    private RuntimeEmailAccount runtimeGmailApiAccount(
            String sourceFolders,
            String folderLabelMappings,
            SourcePostPollSettings postPollSettings) {
        return new RuntimeEmailAccount(
                "greenmail-gmail-source",
                "USER",
                7L,
                "alice",
                true,
                InboxBridgeConfig.Protocol.IMAP,
                "127.0.0.1",
                sourceMail.getImap().getPort(),
                false,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "",
                Optional.of(sourceFolders),
                false,
                SourceFetchMode.POLLING,
                Optional.of("Imported/Default"),
                Optional.of(folderLabelMappings),
                postPollSettings,
                new GmailApiDestinationTarget(
                        "gmail-user:7",
                        7L,
                        "alice",
                        "GMAIL_API",
                        "alice@gmail.example",
                        "client-id",
                        "client-secret",
                        "refresh-token",
                        "https://localhost/oauth/google/callback",
                        true,
                        false,
                        false));
    }

    private RuntimeEmailAccount runtimeAccountWithSpamJunkRouting() {
        return new RuntimeEmailAccount(
                "greenmail-spam-source",
                "USER",
                7L,
                "alice",
                true,
                InboxBridgeConfig.Protocol.IMAP,
                "127.0.0.1",
                sourceMail.getImap().getPort(),
                false,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "",
                Optional.of("INBOX"),
                false,
                SourceFetchMode.POLLING,
                Optional.of("Imported/Test"),
                Optional.empty(),
                SourceSpamJunkStrategy.IMPORT_AND_ROUTE,
                Optional.of("Spam, Junk"),
                SourcePostPollSettings.none(),
                new ImapAppendDestinationTarget(
                        "user-destination:7",
                        7L,
                        "alice",
                        UserMailDestinationConfigService.PROVIDER_CUSTOM,
                        "127.0.0.1",
                        destinationMail.getImaps().getPort(),
                        true,
                        InboxBridgeConfig.AuthMethod.PASSWORD,
                        InboxBridgeConfig.OAuthProvider.NONE,
                        DESTINATION_USERNAME,
                        DESTINATION_PASSWORD,
                        DESTINATION_FOLDER,
                        "Junk"));
    }

    private RuntimeEmailAccount runtimeAccount(
            String sourceId,
            Long userId,
            String ownerUsername,
            String sourceUsername,
            String sourcePassword,
            String destinationUsername,
            String destinationPassword) {
        return runtimeAccount(
                sourceId,
                userId,
                ownerUsername,
                sourceUsername,
                sourcePassword,
                "user-destination:" + userId,
                destinationUsername,
                destinationPassword);
    }

    private RuntimeEmailAccount runtimeAccount(
            String sourceId,
            Long userId,
            String ownerUsername,
            String sourceUsername,
            String sourcePassword,
            String destinationKey,
            String destinationUsername,
            String destinationPassword) {
        return new RuntimeEmailAccount(
                sourceId,
                "USER",
                userId,
                ownerUsername,
                true,
                InboxBridgeConfig.Protocol.IMAP,
                "127.0.0.1",
                sourceMail.getImap().getPort(),
                false,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                sourceUsername,
                sourcePassword,
                "",
                Optional.of("INBOX"),
                false,
                Optional.of("Imported/Test"),
                new ImapAppendDestinationTarget(
                        destinationKey,
                        userId,
                        ownerUsername,
                        UserMailDestinationConfigService.PROVIDER_CUSTOM,
                        "127.0.0.1",
                        destinationMail.getImaps().getPort(),
                        true,
                        InboxBridgeConfig.AuthMethod.PASSWORD,
                        InboxBridgeConfig.OAuthProvider.NONE,
                        destinationUsername,
                        destinationPassword,
                        DESTINATION_FOLDER));
    }

    private RuntimeEmailAccount runtimeAccountWithPostPollSettings(SourcePostPollSettings postPollSettings) {
        return runtimeAccountWithPostPollSettings("INBOX", postPollSettings);
    }

    private RuntimeEmailAccount runtimeAccountWithPostPollSettings(String sourceFolders, SourcePostPollSettings postPollSettings) {
        return new RuntimeEmailAccount(
                "greenmail-source",
                "USER",
                7L,
                "alice",
                true,
                InboxBridgeConfig.Protocol.IMAP,
                "127.0.0.1",
                sourceMail.getImap().getPort(),
                false,
                InboxBridgeConfig.AuthMethod.PASSWORD,
                InboxBridgeConfig.OAuthProvider.NONE,
                SOURCE_USERNAME,
                SOURCE_PASSWORD,
                "",
                Optional.of(sourceFolders),
                false,
                Optional.of("Imported/Test"),
                postPollSettings,
                new ImapAppendDestinationTarget(
                        "user-destination:7",
                        7L,
                        "alice",
                        UserMailDestinationConfigService.PROVIDER_CUSTOM,
                        "127.0.0.1",
                        destinationMail.getImaps().getPort(),
                        true,
                        InboxBridgeConfig.AuthMethod.PASSWORD,
                        InboxBridgeConfig.OAuthProvider.NONE,
                        DESTINATION_USERNAME,
                        DESTINATION_PASSWORD,
                        DESTINATION_FOLDER));
    }

    private static void appendMessage(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject,
            String body,
            String messageId) throws Exception {
        appendMessage(greenMail, username, password, folderName, subject, body, messageId, Instant.now());
    }

    private static void appendMessageWithAttachment(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject,
            String body,
            String messageId,
            String attachmentName,
            String attachmentContent) throws Exception {
        appendMessageWithAttachment(
                greenMail,
                username,
                password,
                folderName,
                subject,
                body,
                messageId,
                attachmentName,
                "application/octet-stream",
                attachmentContent.getBytes(StandardCharsets.UTF_8));
    }

    private static void appendMessageWithAttachment(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject,
            String body,
            String messageId,
            String attachmentName,
            String attachmentContentType,
            byte[] attachmentContent) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                folder.create(Folder.HOLDS_MESSAGES);
            }
            folder.open(Folder.READ_WRITE);
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress("sender@example.com"));
            message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(username));
            message.setSubject(subject, StandardCharsets.UTF_8.name());
            MimeBodyPart text = new MimeBodyPart();
            text.setText(body, StandardCharsets.UTF_8.name());
            MimeBodyPart attachment = new MimeBodyPart();
            attachment.setContent(attachmentContent, attachmentContentType);
            attachment.setFileName(attachmentName);
            MimeMultipart multipart = new MimeMultipart("mixed");
            multipart.addBodyPart(text);
            multipart.addBodyPart(attachment);
            message.setContent(multipart);
            message.saveChanges();
            message.setHeader("Message-ID", messageId);
            folder.appendMessages(new Message[] { message });
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static byte[] zipEntry(String name, byte[] content) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content);
            zip.closeEntry();
        }
        return output.toByteArray();
    }

    private static void appendProtectedMessageWithAttachment(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject,
            String messageId,
            ProtectedMessageKind protection) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                folder.create(Folder.HOLDS_MESSAGES);
            }
            folder.open(Folder.READ_WRITE);
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress("sender@example.com"));
            message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(username));
            message.setSubject(subject, StandardCharsets.UTF_8.name());

            MimeBodyPart protectedPart = new MimeBodyPart();
            protectedPart.setContent(
                    "cryptographically protected content",
                    protection.mimeType());
            MimeBodyPart attachment = new MimeBodyPart();
            attachment.setContent(
                    "dangerous".getBytes(StandardCharsets.UTF_8),
                    "application/octet-stream");
            attachment.setFileName("malware.exe");
            MimeMultipart multipart = new MimeMultipart("mixed");
            multipart.addBodyPart(protectedPart);
            multipart.addBodyPart(attachment);
            message.setContent(multipart);
            message.saveChanges();
            message.setHeader("Message-ID", messageId);
            if (protection.headerName() != null) {
                message.setHeader(protection.headerName(), protection.headerValue());
            }
            folder.appendMessages(new Message[] { message });
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static byte[] readRawMessage(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            folder.open(Folder.READ_ONLY);
            for (Message message : folder.getMessages()) {
                if (subject.equals(message.getSubject())) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    message.writeTo(output);
                    return output.toByteArray();
                }
            }
            throw new IllegalStateException("Expected source message " + subject);
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static boolean containsSanitizedHeader(byte[] rawMessage) throws Exception {
        MimeMessage message = new MimeMessage(
                Session.getInstance(new Properties()),
                new ByteArrayInputStream(rawMessage));
        return "gmail-invalid-attachment".equals(message.getHeader("X-InboxBridge-Sanitized", null));
    }

    private static boolean containsAttachmentNamed(byte[] rawMessage, String filename) throws Exception {
        MimeMessage message = new MimeMessage(
                Session.getInstance(new Properties()),
                new ByteArrayInputStream(rawMessage));
        return containsAttachmentNamed(message, filename);
    }

    private static boolean containsAttachmentNamed(jakarta.mail.Part part, String filename) throws Exception {
        if (filename.equals(part.getFileName())) {
            return true;
        }
        if (!part.isMimeType("multipart/*")) {
            return false;
        }
        Multipart multipart = (Multipart) part.getContent();
        for (int index = 0; index < multipart.getCount(); index++) {
            if (containsAttachmentNamed(multipart.getBodyPart(index), filename)) {
                return true;
            }
        }
        return false;
    }

    private static String rawTextContent(byte[] rawMessage) throws Exception {
        MimeMessage message = new MimeMessage(
                Session.getInstance(new Properties()),
                new ByteArrayInputStream(rawMessage));
        return textContent(message);
    }

    private static String textContent(jakarta.mail.Part part) throws Exception {
        if (part.isMimeType("text/*")) {
            return part.getContent().toString();
        }
        if (!part.isMimeType("multipart/*")) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        Multipart multipart = (Multipart) part.getContent();
        for (int index = 0; index < multipart.getCount(); index++) {
            text.append(textContent(multipart.getBodyPart(index)));
        }
        return text.toString();
    }

    private static void appendMessage(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject,
            String body,
            String messageId,
            Instant sentAt) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                folder.create(Folder.HOLDS_MESSAGES);
            }
            if (!folder.isOpen()) {
                folder.open(Folder.READ_WRITE);
            }
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress("sender@example.com"));
            message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(username));
            message.setSubject(subject, StandardCharsets.UTF_8.name());
            message.setText(body, StandardCharsets.UTF_8.name());
            message.setSentDate(java.util.Date.from(sentAt));
            message.saveChanges();
            message.setHeader("Message-ID", messageId);
            folder.appendMessages(new Message[] { message });
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static void moveMessage(
            GreenMailExtension greenMail,
            String username,
            String password,
            String fromFolderName,
            String toFolderName,
            String subject) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder sourceFolder = null;
        Folder targetFolder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            sourceFolder = store.getFolder(fromFolderName);
            targetFolder = store.getFolder(toFolderName);
            if (!targetFolder.exists()) {
                targetFolder.create(Folder.HOLDS_MESSAGES);
            }
            sourceFolder.open(Folder.READ_WRITE);
            Message targetMessage = null;
            for (Message message : sourceFolder.getMessages()) {
                if (subject.equals(message.getSubject())) {
                    targetMessage = message;
                    break;
                }
            }
            assertTrue(targetMessage != null, "Expected source message to exist before move");
            sourceFolder.copyMessages(new Message[] { targetMessage }, targetFolder);
            targetMessage.setFlag(jakarta.mail.Flags.Flag.DELETED, true);
            sourceFolder.close(true);
            sourceFolder = null;
        } finally {
            closeQuietly(sourceFolder);
            closeQuietly(targetFolder);
            closeQuietly(store);
        }
    }

    private static List<String> listSubjects(GreenMailExtension greenMail, String username, String password, String folderName) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            assertTrue(folder.exists(), "Expected destination folder to exist after import");
            folder.open(Folder.READ_ONLY);
            Message[] messages = folder.getMessages();
            List<String> subjects = new ArrayList<>();
            for (Message message : messages) {
                subjects.add(message.getSubject());
            }
            return subjects;
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static void ensureFolderExists(GreenMailExtension greenMail, String username, String password, String folderName) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                folder.create(Folder.HOLDS_MESSAGES);
            }
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static List<String> listSubjectsIfFolderExists(GreenMailExtension greenMail, String username, String password, String folderName) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                return List.of();
            }
            folder.open(Folder.READ_ONLY);
            Message[] messages = folder.getMessages();
            List<String> subjects = new ArrayList<>();
            for (Message message : messages) {
                subjects.add(message.getSubject());
            }
            return subjects;
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static List<String> listUnreadSubjects(GreenMailExtension greenMail, String username, String password, String folderName) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                return List.of();
            }
            folder.open(Folder.READ_ONLY);
            Message[] messages = folder.search(new jakarta.mail.search.FlagTerm(new jakarta.mail.Flags(jakarta.mail.Flags.Flag.SEEN), false));
            List<String> subjects = new ArrayList<>();
            for (Message message : messages) {
                subjects.add(message.getSubject());
            }
            return subjects;
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static List<String> listPopUidls(GreenMailExtension greenMail, String username, String password) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "pop3");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("pop3");
        POP3Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getPop3().getPort(), username, password);
            folder = (POP3Folder) store.getFolder("INBOX");
            folder.open(Folder.READ_ONLY);
            List<String> uidls = new ArrayList<>();
            for (Message message : folder.getMessages()) {
                uidls.add(folder.getUID(message));
            }
            return uidls;
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static boolean messageHasUserFlag(
            GreenMailExtension greenMail,
            String username,
            String password,
            String folderName,
            String subject,
            String flag) throws Exception {
        Properties properties = new Properties();
        properties.put("mail.store.protocol", "imap");
        Session session = Session.getInstance(properties);
        Store store = session.getStore("imap");
        Folder folder = null;
        try {
            store.connect("127.0.0.1", greenMail.getImap().getPort(), username, password);
            folder = store.getFolder(folderName);
            if (!folder.exists()) {
                return false;
            }
            folder.open(Folder.READ_ONLY);
            for (Message message : folder.getMessages()) {
                if (subject.equals(message.getSubject())) {
                    return java.util.Arrays.asList(message.getFlags().getUserFlags()).contains(flag);
                }
            }
            return false;
        } finally {
            closeQuietly(folder);
            closeQuietly(store);
        }
    }

    private static MailSourceClient standaloneMailSourceClient() {
        return standaloneMailSourceClient(new ReadySourcePollingStateService());
    }

    private static MailSourceClient standaloneMailSourceClient(SourcePollingStateService sourcePollingStateService) {
        return MailSourceStandaloneFactory.client(
                new FixedPollingSettingsService(),
                sourcePollingStateService,
                new MimeHashService(),
                null,
                null,
                null);
    }

    private static MailSessionFactory secureDestinationMailSessionFactory() {
        MailSessionFactory factory = new MailSessionFactory() {
            @Override
            public Session destinationImapSession(ImapAppendDestinationTarget target) {
                Session session = super.destinationImapSession(target);
                session.getProperties().put("mail.imap.ssl.checkserveridentity", "false");
                session.getProperties().put("mail.imaps.ssl.checkserveridentity", "false");
                session.getProperties().put("mail.imaps.ssl.trust", "*");
                return session;
            }
        };
        factory.setMailClientConfig(mailClientConfig());
        return factory;
    }

    private static void configureDestinationMailSessionFactory(ImapAppendMailDestinationService destinationService) {
        try {
            java.lang.reflect.Field field = ImapAppendMailDestinationService.class.getDeclaredField("mailSessionFactory");
            field.setAccessible(true);
            field.set(destinationService, secureDestinationMailSessionFactory());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to configure the GreenMail destination session factory for tests.", e);
        }
    }

    private static MailClientConfig mailClientConfig() {
        return new MailClientConfig() {
            @Override
            public java.time.Duration idleRenewalInterval() { return java.time.Duration.ofMinutes(25); }
            @Override
            public java.time.Duration idleRenewalTimeout() { return java.time.Duration.ofSeconds(20); }
            @Override
            public java.time.Duration idleSafetyPollInterval() { return java.time.Duration.ofMinutes(30); }
            @Override
            public boolean idleSafetyPollingEnabled() { return true; }

            @Override
            public java.time.Duration connectionTimeout() {
                return java.time.Duration.ofSeconds(5);
            }

            @Override
            public java.time.Duration operationTimeout() {
                return java.time.Duration.ofSeconds(20);
            }

            @Override
            public java.time.Duration idleOperationTimeout() {
                return java.time.Duration.ofMinutes(29);
            }
        };
    }

    private static List<String> sortedSubjects(List<String> subjects) {
        return subjects.stream().sorted().toList();
    }

    private static void closeQuietly(Folder folder) {
        if (folder == null) {
            return;
        }
        try {
            if (folder.isOpen()) {
                folder.close(false);
            }
        } catch (Exception ignored) {
        }
    }

    private static void closeQuietly(Store store) {
        if (store == null) {
            return;
        }
        try {
            if (store.isConnected()) {
                store.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static final class RecordingImportedMessageRepository extends ImportedMessageRepository {
        private final List<ImportedMessage> importedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public Optional<ImportedMessage> findBySourceMessageKey(
                String destinationIdentityKey,
                String sourceAccountId,
                String sourceMessageKey) {
            return importedMessages.stream().filter((message) ->
                    destinationIdentityKey.equals(message.destinationIdentityKey)
                            && sourceAccountId.equals(message.sourceAccountId)
                            && sourceMessageKey.equals(message.sourceMessageKey))
                    .findFirst();
        }

        @Override
        public Optional<ImportedMessage> findByRawSha256(String destinationIdentityKey, String rawSha256) {
            return importedMessages.stream().filter((message) ->
                    destinationIdentityKey.equals(message.destinationIdentityKey)
                            && rawSha256.equals(message.rawSha256))
                    .findFirst();
        }

        @Override
        public void persist(ImportedMessage entity) {
            importedMessages.add(entity);
        }
    }

    private static final class FixedRuntimeEmailAccountService extends RuntimeEmailAccountService {
        private final List<RuntimeEmailAccount> emailAccounts;

        private FixedRuntimeEmailAccountService(List<RuntimeEmailAccount> emailAccounts) {
            this.emailAccounts = emailAccounts;
        }

        @Override
        public List<RuntimeEmailAccount> listEnabledForPolling() {
            return emailAccounts;
        }

        @Override
        public List<RuntimeEmailAccount> listEnabledForManualPolling() {
            return emailAccounts;
        }

        @Override
        public List<RuntimeEmailAccount> listEnabledForUser(dev.inboxbridge.persistence.AppUser actor) {
            return emailAccounts.stream()
                    .filter(emailAccount -> actor != null && actor.id != null && actor.id.equals(emailAccount.ownerUserId()))
                    .toList();
        }

        @Override
        public List<RuntimeEmailAccount> listEnabledForUserManualPolling(dev.inboxbridge.persistence.AppUser actor) {
            return listEnabledForUser(actor);
        }
    }

    private static final class FixedPollingSettingsService extends PollingSettingsService {
        @Override
        public EffectivePollingSettings effectiveSettings() {
            return new EffectivePollingSettings(true, "5m", Duration.ofMinutes(5), 10);
        }

        @Override
        public ManualPollRateLimit effectiveManualPollRateLimit() {
            return new ManualPollRateLimit(5, Duration.ofMinutes(1), 60);
        }
    }

    private static final class FixedUserPollingSettingsService extends UserPollingSettingsService {
        @Override
        public PollingSettingsService.EffectivePollingSettings effectiveSettingsForUser(Long userId) {
            return new PollingSettingsService.EffectivePollingSettings(true, "5m", Duration.ofMinutes(5), 10);
        }
    }

    private static final class FixedSourcePollingSettingsService extends SourcePollingSettingsService {
        @Override
        public PollingSettingsService.EffectivePollingSettings effectiveSettingsFor(RuntimeEmailAccount bridge) {
            return new PollingSettingsService.EffectivePollingSettings(true, "5m", Duration.ofMinutes(5), 10);
        }
    }

    private static final class ReadySourcePollingStateService extends SourcePollingStateService {
        @Override
        public PollEligibility eligibility(String sourceId, PollingSettingsService.EffectivePollingSettings settings, Instant now, boolean ignoreInterval, boolean ignoreCooldown) {
            return new PollEligibility(true, "READY", null);
        }

        @Override
        public PollEligibility eligibility(String sourceId, PollingSettingsService.EffectivePollingSettings settings, Instant now, boolean ignoreInterval) {
            return new PollEligibility(true, "READY", null);
        }

        @Override
        public void recordSuccess(String sourceId, Instant finishedAt, PollingSettingsService.EffectivePollingSettings settings) {
        }

        @Override
        public CooldownDecision recordFailure(String sourceId, Instant finishedAt, String failureReason) {
            return null;
        }
    }

    private static final class CountingFailureStateService extends InMemoryReadyCheckpointSourcePollingStateService {
        private int failures;

        @Override
        public CooldownDecision recordFailure(String sourceId, Instant finishedAt, String failureReason) {
            failures++;
            return null;
        }
    }

    private static class InMemoryReadyCheckpointSourcePollingStateService extends SourcePollingStateService {
        private InMemoryReadyCheckpointSourcePollingStateService() {
            super(
                    new InMemorySourcePollingStateRepository(),
                    new InMemorySourceImapCheckpointRepository(),
                    new FixedPollingSettingsService());
        }

        @Override
        public PollEligibility eligibility(String sourceId, PollingSettingsService.EffectivePollingSettings settings, Instant now, boolean ignoreInterval, boolean ignoreCooldown) {
            return new PollEligibility(true, "READY", null);
        }

        @Override
        public PollEligibility eligibility(String sourceId, PollingSettingsService.EffectivePollingSettings settings, Instant now, boolean ignoreInterval) {
            return new PollEligibility(true, "READY", null);
        }

        @Override
        public void recordSuccess(String sourceId, Instant finishedAt, PollingSettingsService.EffectivePollingSettings settings) {
        }

        @Override
        public CooldownDecision recordFailure(String sourceId, Instant finishedAt, String failureReason) {
            return null;
        }
    }

    private static final class InMemorySourcePollingStateRepository extends SourcePollingStateRepository {
        private final List<SourcePollingState> states = new java.util.concurrent.CopyOnWriteArrayList<>();
        private long sequence = 1L;

        @Override
        public Optional<SourcePollingState> findBySourceId(String sourceId) {
            return states.stream().filter((state) -> sourceId.equals(state.sourceId)).findFirst();
        }

        @Override
        public java.util.Map<String, SourcePollingState> findBySourceIds(List<String> sourceIds) {
            return states.stream()
                    .filter((state) -> sourceIds.contains(state.sourceId))
                    .collect(java.util.stream.Collectors.toMap((state) -> state.sourceId, (state) -> state));
        }

        @Override
        public void persist(SourcePollingState entity) {
            if (entity.id == null) {
                entity.id = sequence++;
                states.add(entity);
            }
        }
    }

    private static final class InMemorySourceImapCheckpointRepository extends SourceImapCheckpointRepository {
        private final List<SourceImapCheckpoint> checkpoints = new java.util.concurrent.CopyOnWriteArrayList<>();
        private long sequence = 1L;

        @Override
        public Optional<SourceImapCheckpoint> findByScope(String sourceId, String destinationKey, String folderName) {
            return checkpoints.stream()
                    .filter((checkpoint) -> sourceId.equals(checkpoint.sourceId))
                    .filter((checkpoint) -> destinationKey.equals(checkpoint.destinationKey))
                    .filter((checkpoint) -> checkpoint.folderName != null && checkpoint.folderName.equalsIgnoreCase(folderName))
                    .findFirst();
        }

        @Override
        public void persist(SourceImapCheckpoint entity) {
            if (entity.id == null) {
                entity.id = sequence++;
                checkpoints.add(entity);
            }
        }
    }

    private static final class NoopSourcePollEventService extends SourcePollEventService {
        @Override
        public void record(String sourceId, String trigger, Instant startedAt, Instant finishedAt, int fetched, int imported, long importedBytes, int duplicates, int spamJunkMessageCount, String actorUsername, String executionSurface, String error, PollDecisionSnapshot decisionSnapshot) {
        }
    }

    private record ImportedFolderLabel(String folderName, String labelName) {
        private String display() {
            return folderName + " -> " + labelName;
        }
    }

    private static final class RecordingGmailMappingDestinationService implements MailDestinationService {
        private final List<ImportedFolderLabel> imports = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public boolean supports(MailDestinationTarget target) {
            return target instanceof GmailApiDestinationTarget;
        }

        @Override
        public boolean isLinked(MailDestinationTarget target) {
            return true;
        }

        @Override
        public String notLinkedMessage(MailDestinationTarget target) {
            return "Gmail destination is not linked.";
        }

        @Override
        public MailImportResponse importMessage(MailDestinationTarget target, RuntimeEmailAccount bridge, FetchedMessage message) {
            String folderName = message.folderName().orElse(bridge.folder().orElse("INBOX"));
            String labelName = SourceFolderLabelMappings.parse(bridge.folderLabelMappings())
                    .labelFor(Optional.of(folderName))
                    .orElse(bridge.customLabel().orElse(""));
            imports.add(new ImportedFolderLabel(folderName, labelName));
            return new MailImportResponse("gmail-message-" + imports.size(), null);
        }
    }

    private static final class FixedGmailLabelService extends GmailLabelService {
        @Override
        public List<String> resolveLabelIds(
                GmailTarget target,
                Optional<String> customLabel,
                Optional<String> folderLabelMappings,
                Optional<String> sourceFolder,
                boolean routeToSpam) {
            return List.of("INBOX");
        }
    }

    private static final class RetryingSanitizedGmailImportService extends GmailImportService {
        private final List<byte[]> rawMessages = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public GmailImportResponse importMessage(
                GmailTarget target,
                byte[] rawMessage,
                List<String> labelIds) {
            rawMessages.add(rawMessage.clone());
            if (rawMessages.size() == 1) {
                throw new GmailInvalidAttachmentException(
                        400,
                        "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"Invalid attachment. Please check https://support.google.com/mail/answer/6590.\"}}");
            }
            return new GmailImportResponse("gmail-message-" + rawMessages.size(), "thread-sanitized");
        }
    }

    private static final class AlwaysRejectingGmailImportService extends GmailImportService {
        private final List<byte[]> rawMessages = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public GmailImportResponse importMessage(
                GmailTarget target,
                byte[] rawMessage,
                List<String> labelIds) {
            rawMessages.add(rawMessage.clone());
            throw new GmailInvalidAttachmentException(
                    400,
                    "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"Invalid attachment. Please check https://support.google.com/mail/answer/6590.\"}}");
        }
    }

    private static final class GenericInvalidAttachmentGmailImportService extends GmailImportService {
        private final String rejectedMessageId;
        private final List<String> importedMessageIds = new java.util.concurrent.CopyOnWriteArrayList<>();

        private GenericInvalidAttachmentGmailImportService(String rejectedMessageId) {
            this.rejectedMessageId = rejectedMessageId;
        }

        @Override
        public GmailImportResponse importMessage(
                GmailTarget target,
                byte[] rawMessage,
                List<String> labelIds) {
            String messageId = rawHeader(rawMessage, "Message-ID");
            if (rejectedMessageId.equals(messageId)) {
                throw new IllegalStateException("""
                        Failed to import Gmail message: 400 - {
                          "error": {
                            "code": 400,
                            "message": "Invalid attachment. Please check https://support.google.com/mail/answer/6590.",
                            "errors": [
                              {
                                "message": "Invalid attachment. Please check https://support.google.com/mail/answer/6590.",
                                "domain": "global",
                                "reason": "invalidArgument"
                              }
                            ],
                            "status": "INVALID_ARGUMENT"
                          }
                        }""");
            }
            importedMessageIds.add(messageId);
            return new GmailImportResponse("gmail-message-" + importedMessageIds.size(), null);
        }

        private String rawHeader(byte[] rawMessage, String headerName) {
            try {
                MimeMessage message = new MimeMessage(
                        Session.getInstance(new Properties()),
                        new ByteArrayInputStream(rawMessage));
                return message.getHeader(headerName, null);
            } catch (Exception error) {
                throw new IllegalStateException("Unable to inspect test message", error);
            }
        }
    }

    private enum ProtectedMessageKind {
        DKIM("text/plain", "DKIM-Signature",
                "v=1; a=rsa-sha256; d=example.com; s=test; bh=bodyhash; b=signature"),
        ARC("text/plain", "ARC-Message-Signature",
                "i=1; a=rsa-sha256; d=example.com; s=test; bh=bodyhash; b=signature"),
        SMIME_SIGNED("application/pkcs7-mime; smime-type=signed-data", null, null),
        SMIME_ENCRYPTED("application/pkcs7-mime; smime-type=enveloped-data", null, null),
        PGP_MIME_SIGNED("application/pgp-signature", null, null),
        PGP_MIME_ENCRYPTED("application/pgp-encrypted", null, null);

        private final String mimeType;
        private final String headerName;
        private final String headerValue;

        ProtectedMessageKind(String mimeType, String headerName, String headerValue) {
            this.mimeType = mimeType;
            this.headerName = headerName;
            this.headerValue = headerValue;
        }

        private String mimeType() {
            return mimeType;
        }

        private String headerName() {
            return headerName;
        }

        private String headerValue() {
            return headerValue;
        }
    }

    private static final class RejectingInvalidAttachmentDestinationService implements MailDestinationService {
        private final String rejectedMessageId;
        private final List<String> importedMessageIds = new java.util.concurrent.CopyOnWriteArrayList<>();

        private RejectingInvalidAttachmentDestinationService(String rejectedMessageId) {
            this.rejectedMessageId = rejectedMessageId;
        }

        @Override
        public boolean supports(MailDestinationTarget target) {
            return target instanceof GmailApiDestinationTarget;
        }

        @Override
        public boolean isLinked(MailDestinationTarget target) {
            return true;
        }

        @Override
        public String notLinkedMessage(MailDestinationTarget target) {
            return "Gmail destination is not linked.";
        }

        @Override
        public MailImportResponse importMessage(
                MailDestinationTarget target,
                RuntimeEmailAccount bridge,
                FetchedMessage message) {
            String messageId = message.messageIdHeader().orElseThrow();
            if (rejectedMessageId.equals(messageId)) {
                throw new GmailInvalidAttachmentException(
                        400,
                        "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"Invalid attachment. Please check https://support.google.com/mail/answer/6590.\"}}");
            }
            importedMessageIds.add(messageId);
            return new MailImportResponse("gmail-message-" + importedMessageIds.size(), null);
        }
    }

    /** Fails once for one message with a temporary error, then accepts everything. */
    private static final class FailingOnceDestinationService implements MailDestinationService {
        private final String failingMessageId;
        private final List<String> importedMessageIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        private boolean failed;

        private FailingOnceDestinationService(String failingMessageId) {
            this.failingMessageId = failingMessageId;
        }

        @Override
        public boolean supports(MailDestinationTarget target) {
            return target instanceof GmailApiDestinationTarget;
        }

        @Override
        public boolean isLinked(MailDestinationTarget target) {
            return true;
        }

        @Override
        public String notLinkedMessage(MailDestinationTarget target) {
            return "Gmail destination is not linked.";
        }

        @Override
        public MailImportResponse importMessage(MailDestinationTarget target, RuntimeEmailAccount bridge, FetchedMessage message) {
            String messageId = message.messageIdHeader().orElseThrow();
            if (!failed && failingMessageId.equals(messageId)) {
                failed = true;
                throw new IllegalStateException("Connection reset");
            }
            importedMessageIds.add(messageId);
            return new MailImportResponse("gmail-message-" + importedMessageIds.size(), null);
        }
    }

    /**
     * Fails once with an I/O error for one message. The mapper hashes a message directly after downloading it
     * and handles both errors the same way, so this stands in for a failed download.
     */
    private static final class ReadFailingOnceMimeHashService extends MimeHashService {
        private final String failingMessageId;
        private boolean failed;

        private ReadFailingOnceMimeHashService(String failingMessageId) {
            this.failingMessageId = failingMessageId;
        }

        @Override
        public String sha256Hex(byte[] raw) {
            if (!failed && new String(raw, StandardCharsets.UTF_8).contains(failingMessageId)) {
                failed = true;
                throwUnchecked(new java.io.IOException("Simulated download failure"));
            }
            return super.sha256Hex(raw);
        }

        @SuppressWarnings("unchecked")
        private static <T extends Throwable> void throwUnchecked(Throwable error) throws T {
            throw (T) error;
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

    private static dev.inboxbridge.persistence.AppUser userActor(Long userId) {
        dev.inboxbridge.persistence.AppUser actor = new dev.inboxbridge.persistence.AppUser();
        actor.id = userId;
        actor.role = dev.inboxbridge.persistence.AppUser.Role.USER;
        return actor;
    }

    private static dev.inboxbridge.persistence.AppUser adminActor(Long userId) {
        dev.inboxbridge.persistence.AppUser actor = new dev.inboxbridge.persistence.AppUser();
        actor.id = userId;
        actor.role = dev.inboxbridge.persistence.AppUser.Role.ADMIN;
        return actor;
    }
}
