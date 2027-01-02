package dev.inboxbridge.service.mail;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.angus.mail.iap.ProtocolException;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.IMAPProtocol;
import org.eclipse.angus.mail.pop3.POP3Folder;
import org.junit.jupiter.api.Test;

import dev.inboxbridge.domain.FetchedMessage;
import dev.inboxbridge.service.polling.PollCancellationService;
import jakarta.mail.Folder;
import jakarta.mail.FolderClosedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;

class MailSourceMessageMapperTest {

    private static final String TEXT = "Subject: test\r\n\r\nHello";

    private final MailSourceMessageMapper mapper = new MailSourceMessageMapper();
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final IMAPFolder imap = mock(IMAPFolder.class);

    @org.junit.jupiter.api.BeforeEach
    void confirmOtherDownloads() throws Exception {
        org.mockito.Mockito.doReturn(true).when(imap).doCommand(any());
    }

    @Test
    void withoutProtocolIdentityTheFallbackUsesContentEvenWithMessageId() throws Exception {
        String id = "<reused@example.test>";
        String header = "Message-ID: " + id + "\r\n\r\n";
        Message first = message(null, 1, header + "A", -1);
        Message second = message(null, 2, header + "B", -1);
        when(first.getHeader("Message-ID")).thenReturn(new String[]{id});
        when(second.getHeader("Message-ID")).thenReturn(new String[]{id});

        var messages = fetch(null, first, second);
        var hashes = new MimeHashService();
        for (var item : messages) {
            assertEquals(id, item.messageIdHeader().orElseThrow());
            assertEquals(hashes.fallbackMessageKey("source-1", hashes.sha256Hex(item.rawMessage())),
                    item.sourceMessageKey());
        }
        assertNotEquals(messages.getFirst().sourceMessageKey(), messages.getLast().sourceMessageKey());
    }

    @Test
    void exactReportedSizeStillRequiresConfirmation() throws Exception {
        FetchedMessage fetched = fetchOne(imapMessage(1, TEXT, TEXT.length()));

        assertTrue(fetched.readable());
        assertArrayEquals(TEXT.getBytes(StandardCharsets.UTF_8), fetched.rawMessage());
        assertEquals(1L, fetched.uid());
        verify(imap).doCommand(any());
    }

    @Test
    void messageWithAnotherSizeIsCompleteWhenServerHasNoMoreBytes() throws Exception {
        for (int reportedSize : new int[] {-1, 0, 5, 99_999}) {
            serverAnswers("* 1 FETCH (UID 1 BODY[]<" + TEXT.length() + "> \"\")\r\n", "OK done");
            assertTrue(fetchOne(imapMessage(1, TEXT, reportedSize)).readable(), "reported size " + reportedSize);
        }
        serverAnswers("* 1 FETCH (UID 1 BODY[]<" + TEXT.length() + "> NIL)\r\n", "OK done");
        assertFalse(fetchOne(imapMessage(1, TEXT, 99_999)).readable());
        // This server ignores the offset and returns the whole message.
        serverAnswers("* 1 FETCH (UID 1 BODY[] {" + TEXT.length() + "}\r\n" + TEXT + ")\r\n", "OK done");
        assertTrue(fetchOne(imapMessage(1, TEXT, 99_999)).readable());
    }

    @Test
    void messageIsUnreadableWhenServerHasMoreBytesOrDoesNotAnswer() throws Exception {
        for (int reportedSize : new int[] {5, 99_999}) {
            serverAnswers("* 1 FETCH (UID 1 BODY[]<" + TEXT.length() + "> \"x\")\r\n", "OK done");
            FetchedMessage fetched = fetchOne(imapMessage(1, TEXT, reportedSize));
            assertFalse(fetched.readable(), "reported size " + reportedSize);
            assertFalse(fetched.readFailure().connectionLost());
            assertEquals(0, fetched.rawMessage().length);
        }
        serverAnswers("* 1 FETCH (UID 1 BODY[] {" + (TEXT.length() + 1) + "}\r\n" + TEXT + "x)\r\n", "OK done");
        assertFalse(fetchOne(imapMessage(1, TEXT, 99_999)).readable());
        serverAnswers("* 1 FETCH (UID 1)\r\n", "OK done");
        assertFalse(fetchOne(imapMessage(1, TEXT, 99_999)).readable());
        serverAnswers("", "NO Temporary failure");
        assertFalse(fetchOne(imapMessage(1, TEXT, 99_999)).readable());
    }

    @Test
    void emptyDownloadIsRejectedEvenWhenServerConfirmsZeroBytes() throws Exception {
        assertFalse(fetchOne(imapMessage(1, "", 10)).readable());
        verify(imap, never()).doCommand(any());

        serverAnswers("* 1 FETCH (UID 1 BODY[]<0> \"\")\r\n", "OK done");
        assertFalse(fetchOne(imapMessage(1, "", 0)).readable());
        serverAnswers("", "NO Temporary failure");
        assertFalse(fetchOne(imapMessage(1, "", 0)).readable());
    }

    @Test
    void droppedDownloadIsRepeatedForTheSameUid() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        Message second = imapMessage(2, TEXT, TEXT.length());
        dropConnectionDuringDownload(first);
        reopenSucceeds();
        Message firstAgain = imapMessage(1, TEXT, TEXT.length());
        when(imap.getMessageByUID(1)).thenReturn(firstAgain);
        when(imap.getMessageByUID(2)).thenReturn(second);

        List<FetchedMessage> fetched = fetch(imap, first, second);

        assertEquals(List.of(1L, 2L), fetched.stream().map(FetchedMessage::uid).toList());
        assertArrayEquals(TEXT.getBytes(StandardCharsets.UTF_8), fetched.getFirst().rawMessage());
        verify(firstAgain).writeTo(any());
        assertTrue(fetched.stream().allMatch(FetchedMessage::readable));
    }

    @Test
    void stoppedPollNeverConnectsAgain() throws Exception {
        for (boolean stopDuringReconnect : new boolean[] {false, true}) {
            open.set(true);
            PollCancellationService cancellation = new PollCancellationService();
            mapper.pollCancellationService = cancellation;
            Message first = imapMessage(1, TEXT, TEXT.length());
            Message second = imapMessage(2, TEXT, TEXT.length());
            doAnswer(call -> {
                call.getArgument(0, OutputStream.class).write(TEXT.getBytes(StandardCharsets.UTF_8));
                if (!stopDuringReconnect) {
                    cancellation.cancelRun("run");
                }
                open.set(false);
                return null;
            }).when(first).writeTo(any());
            doAnswer(call -> {
                cancellation.cancelRun("run");
                open.set(true);
                return null;
            }).when(imap).open(anyInt());

            try (PollCancellationService.Scope ignored = cancellation.bind("run", "source")) {
                assertFalse(cancellation.isCurrentPollCancelled());
                List<FetchedMessage> fetched = fetch(imap, first, second);
                assertTrue(fetched.getFirst().readable());
                assertTrue(fetched.getLast().readFailure().connectionLost());
            }
            assertFalse(cancellation.isCurrentPollCancelled());
            verify(second, never()).writeTo(any());
            verify(imap, times(stopDuringReconnect ? 1 : 0)).open(anyInt());
        }
    }

    @Test
    void onlyTheFirstOfSeveralBadMessagesIsDownloadedTwice() throws Exception {
        Message[] bad = new Message[4];
        for (int uid = 1; uid <= 4; uid++) {
            bad[uid - 1] = imapMessage(uid, "", 10);
            when(imap.getMessageByUID(uid)).thenReturn(bad[uid - 1]);
        }

        List<FetchedMessage> fetched = fetch(imap, bad);

        assertEquals(4, fetched.stream().filter(message -> !message.readable()).count());
        verify(bad[0], times(2)).writeTo(any());
        for (int index = 1; index < 4; index++) {
            verify(bad[index]).writeTo(any());
        }
    }

    @Test
    void messageRemovedDuringReconnectRemainsPending() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        dropConnectionDuringDownload(first);
        reopenSucceeds();
        when(imap.getMessageByUID(1)).thenReturn(null);

        assertFalse(fetch(imap, first).getFirst().readable());
    }

    @Test
    void renumberedMailboxNeverDeliversAnotherMessage() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        when(imap.getUIDValidity()).thenReturn(7L, 7L, 8L);
        dropConnectionDuringDownload(first);
        reopenSucceeds();

        FetchedMessage fetched = fetch(imap, first).getFirst();

        assertFalse(fetched.readable());
        verify(imap, never()).getMessageByUID(1);
    }

    @Test
    void messagesAfterLostConnectionAreMarkedWithoutTryingThem() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        Message second = imapMessage(2, TEXT, TEXT.length());
        Message third = imapMessage(3, TEXT, TEXT.length());
        dropConnectionDuringDownload(second);
        doThrow(new MessagingException("refused")).when(imap).open(anyInt());

        List<FetchedMessage> fetched = fetch(imap, first, second, third);

        assertTrue(fetched.get(0).readable());
        assertTrue(fetched.get(1).readFailure().connectionLost());
        assertTrue(fetched.get(2).readFailure().connectionLost());
        verify(third, never()).writeTo(any());
    }

    @Test
    void connectionClosedBetweenMessagesIsOpenedAgainOrReported() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        Message second = imapMessage(2, TEXT, TEXT.length());
        doAnswer(call -> {
            call.<OutputStream>getArgument(0).write(TEXT.getBytes(StandardCharsets.UTF_8));
            open.set(false);
            return null;
        }).when(first).writeTo(any());
        reopenSucceeds();
        when(imap.getMessageByUID(2)).thenReturn(second);
        assertTrue(fetch(imap, first, second).stream().allMatch(FetchedMessage::readable));

        open.set(true);
        doThrow(new IllegalStateException("store closed")).when(imap).open(anyInt());
        List<FetchedMessage> fetched = fetch(imap, first, second);
        assertTrue(fetched.get(0).readable());
        assertTrue(fetched.get(1).readFailure().connectionLost());
    }

    @Test
    void runFailsWhenNothingCouldBeDownloadedOrListed() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        dropConnectionDuringDownload(first);
        doThrow(new MessagingException("refused")).when(imap).open(anyInt());
        assertThrows(IllegalStateException.class, () -> fetch(imap, first));

        open.set(false);
        assertThrows(IllegalStateException.class, () -> fetch(imap, first));
    }

    @Test
    void popMessageIsOnlyRepeatedWhenTheUidlStillMatches() throws Exception {
        POP3Folder pop = mock(POP3Folder.class);
        when(pop.isOpen()).thenReturn(true);
        Message original = message(pop, 1, "ignored", 0);
        Message again = message(pop, 1, TEXT, 0);
        doThrow(new IOException("reset")).when(original).writeTo(any());
        when(pop.getUID(any())).thenReturn("uidl-1");
        when(pop.getMessageCount()).thenReturn(1);
        when(pop.getMessage(1)).thenReturn(again);
        assertTrue(fetch(pop, original).getFirst().readable());

        when(pop.getUID(again)).thenReturn("uidl-2");
        assertFalse(fetch(pop, original).getFirst().readable());

        when(pop.getMessageCount()).thenReturn(0);
        assertFalse(fetch(pop, original).getFirst().readable());
        when(original.getMessageNumber()).thenReturn(0);
        assertFalse(fetch(pop, original).getFirst().readable());
    }

    @Test
    void popRetryFindsMovedUidlAndRejectsDuplicateIdentity() throws Exception {
        POP3Folder pop = mock(POP3Folder.class);
        when(pop.isOpen()).thenReturn(true);
        Message original = message(pop, 1, "ignored", 0);
        Message different = message(pop, 1, "different", 0);
        Message moved = message(pop, 2, TEXT, 0);
        when(pop.getMessageCount()).thenReturn(2);
        when(pop.getMessage(1)).thenReturn(different);
        when(pop.getMessage(2)).thenReturn(moved);
        when(pop.getUID(original)).thenReturn("wanted");
        when(pop.getUID(moved)).thenReturn("wanted");
        when(pop.getUID(different)).thenReturn("other");
        doThrow(new IOException("reset")).when(original).writeTo(any());
        assertArrayEquals(TEXT.getBytes(StandardCharsets.UTF_8), fetch(pop, original).getFirst().rawMessage());
        when(pop.getUID(different)).thenReturn("wanted");
        assertFalse(fetch(pop, original).getFirst().readable());
        verify(different, never()).writeTo(any());
    }

    @Test
    void batchLimitDoesNotExposePartialBytes() throws Exception {
        var items = mapper.toFetchedMessages("source-1", imap,
                new Message[]{imapMessage(1, TEXT, 1), imapMessage(2, TEXT, 1)}, TEXT.length());
        assertTrue(items.getFirst().readable());
        assertFalse(items.getLast().readable());
        assertEquals(0, items.getLast().rawMessage().length);
    }

    @Test
    void neverReidentifyBySequenceNumber() throws Exception {
        POP3Folder pop = mock(POP3Folder.class);
        when(pop.isOpen()).thenReturn(true);
        Message original = message(pop, 1, "ignored", 0);
        doThrow(new IOException("reset")).when(original).writeTo(any());
        Message again = message(pop, 1, TEXT, 0);
        when(pop.getMessageCount()).thenReturn(1);
        when(pop.getMessage(1)).thenReturn(again);
        assertFalse(fetch(pop, original).getFirst().readable());

        Message withoutUid = message(imap, 1, "ignored", 0);
        doThrow(new IOException("reset")).when(withoutUid).writeTo(any());
        Message imapAgain = message(imap, 1, TEXT, 99_999);
        when(imap.isOpen()).thenReturn(true);
        when(imap.getMessageCount()).thenReturn(1);
        when(imap.getMessage(1)).thenReturn(imapAgain);
        assertFalse(fetch(imap, withoutUid).getFirst().readable());
    }

    @Test
    void uidWithoutValidityIsNotTrusted() throws Exception {
        Message first = imapMessage(1, TEXT, TEXT.length());
        dropConnectionDuringDownload(first);
        reopenSucceeds();
        Message again = imapMessage(1, TEXT, TEXT.length());
        when(imap.getMessageByUID(1)).thenReturn(again);
        when(imap.getUIDValidity()).thenThrow(new MessagingException("not supported"));

        assertFalse(fetch(imap, first).getFirst().readable());
    }

    @Test
    void messageOutsideAnyFolderIsReportedWithTheExceptionName() throws Exception {
        Message message = message(null, 1, "ignored", 0);
        assertTrue(fetch(null, message).getFirst().readable());

        doThrow(new IOException()).when(message).writeTo(any());
        assertEquals("incomplete_message", fetch(null, message).getFirst().readFailure().reason());
    }

    @Test
    void rejectAmbiguousCompletionEvenAtReportedSize() throws Exception {
        for (String item : List.of("UID 1 UID 2 BODY[]<22> \"\"", "BODY[]<22> \"\"", "UID 1 BODY[]<22> NIL", "UID 2 BODY[]<22> \"\"",
                "UID 1 BODY[1]<22> \"\"", "UID 1 BODY[]<21> \"\"", "UID 1 BODY[] \"X\"",
                "UID 1 BODY[]<22> \"\" BODY[]<22> \"\"")) {
            serverAnswers("* 1 FETCH (" + item + ")\r\n", "OK done");
            assertFalse(fetchOne(imapMessage(1, TEXT, TEXT.length())).readable(), item);
        }
    }

    @Test
    void changedGenerationCannotSelectReplacementForDeletion() throws Exception {
        FetchedMessage original = fetchOne(imapMessage(1, TEXT, TEXT.length()));
        when(imap.getUIDValidity()).thenReturn(8L);
        org.junit.jupiter.api.Assertions.assertNull(mapper.resolveSourceMessage(imap, original));
        verify(imap, never()).getMessageByUID(1);
    }

    private FetchedMessage fetchOne(Message message) {
        return fetch(imap, message).getFirst();
    }

    private List<FetchedMessage> fetch(Folder folder, Message... messages) {
        return mapper.toFetchedMessages("source-1", folder, messages);
    }

    private Message imapMessage(long uid, String text, int reportedSize) throws Exception {
        when(imap.isOpen()).thenAnswer(call -> open.get());
        when(imap.getFullName()).thenReturn("INBOX");
        when(imap.getUIDValidity()).thenReturn(7L);
        Message message = message(imap, (int) uid, text, reportedSize);
        when(imap.getUID(message)).thenReturn(uid);
        // Answers that are still needed after a reconnect.
        when(imap.getMessageByUID(uid)).thenReturn(message);
        return message;
    }

    private static Message message(Folder folder, int number, String text, int reportedSize) throws Exception {
        Message message = mock(Message.class);
        when(message.getFolder()).thenReturn(folder);
        when(message.getMessageNumber()).thenReturn(number);
        when(message.getReceivedDate()).thenReturn(new Date(number * 1_000L));
        when(message.getSize()).thenReturn(reportedSize);
        doAnswer(call -> {
            call.<OutputStream>getArgument(0).write(text.getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(message).writeTo(any());
        return message;
    }

    private void dropConnectionDuringDownload(Message message) throws Exception {
        doAnswer(call -> {
            open.set(false);
            throw new FolderClosedException(imap, "dropped");
        }).when(message).writeTo(any());
    }

    private void reopenSucceeds() throws Exception {
        doAnswer(call -> {
            open.set(true);
            return null;
        }).when(imap).open(anyInt());
    }

    /** Lets the real command code read a canned server answer. */
    private void serverAnswers(String untagged, String result) throws Exception {
        doAnswer(call -> {
            ByteArrayOutputStream commands = new ByteArrayOutputStream();
            InputStream answers = new InputStream() {
                private byte[] answer;
                private int position;

                @Override
                public int read() {
                    if (answer == null) {
                        String tag = commands.toString(StandardCharsets.US_ASCII).split(" ")[0];
                        answer = (untagged + tag + " " + result + "\r\n").getBytes(StandardCharsets.US_ASCII);
                    }
                    return position < answer.length ? answer[position++] : -1;
                }
            };
            try {
                return call.<IMAPFolder.ProtocolCommand>getArgument(0).doCommand(
                        new IMAPProtocol(answers, new PrintStream(commands, true), new Properties(), false));
            } catch (ProtocolException refused) {
                throw new MessagingException(refused.getMessage(), refused);
            }
        }).when(imap).doCommand(any());
    }
}
