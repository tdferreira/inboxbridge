package dev.inboxbridge.service.polling;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Sits between InboxBridge and a local GreenMail server and disturbs the download of one message, so tests see the
 * same protocol answers as with a real mail server that drops or refuses a download.
 */
final class FaultyImapProxy implements AutoCloseable {

    enum Fault { CLOSE_CONNECTION, REFUSE_DOWNLOAD, REPORT_LARGER_SIZES, REPORT_SMALLER_SIZES_AND_REFUSE }

    private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final AtomicInteger remainingFaults;
    private final AtomicInteger refusedLogins = new AtomicInteger();
    private final int loginsToRefuse;
    private final Fault fault;
    private final Pattern download;

    /**
     * @param message the number of the disturbed message, 0 for every message, or -n for messages 1 to n (at most 9)
     * @param offset the fault hits the block of the message that starts at this byte
     * @param times how often the download fails
     * @param loginsToRefuse how many new connections are refused after a fault
     */
    FaultyImapProxy(int targetPort, Fault fault, int message, int offset, int times, int loginsToRefuse) throws IOException {
        this.fault = fault;
        this.remainingFaults = new AtomicInteger(times);
        this.loginsToRefuse = loginsToRefuse;
        this.download = Pattern.compile("FETCH " + (message == 0 ? "\\d+" : message < 0 ? "[1-" + -message + "]" : message) + " \\(BODY(\\.PEEK)?\\[\\]<" + offset + "\\.");
        Thread.startVirtualThread(() -> accept(targetPort));
    }

    /** The mail server works normally again. */
    void recover() {
        remainingFaults.set(0);
    }

    int port() {
        return server.getLocalPort();
    }

    private void accept(int targetPort) {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                if (refusedLogins.getAndUpdate(count -> Math.max(0, count - 1)) > 0) {
                    try (client) {
                        client.getOutputStream().write("* BYE Too many connections\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                    continue;
                }
                Socket upstream = new Socket("127.0.0.1", targetPort);
                Thread.startVirtualThread(() -> forwardAnswers(upstream, client));
                Thread.startVirtualThread(() -> forwardCommands(client, upstream));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void forwardAnswers(Socket upstream, Socket client) {
        try (upstream; client) {
            byte[] buffer = new byte[8192];
            int length;
            while ((length = upstream.getInputStream().read(buffer)) > 0) {
                String answer = new String(buffer, 0, length, StandardCharsets.ISO_8859_1);
                if (fault == Fault.REPORT_SMALLER_SIZES_AND_REFUSE) {
                    answer = answer.replaceAll("RFC822\\.SIZE \\d+", "RFC822.SIZE 100");
                }
                if (fault == Fault.REPORT_LARGER_SIZES) {
                    answer = answer.replaceAll("RFC822\\.SIZE \\d+", "RFC822.SIZE 99999");
                }
                client.getOutputStream().write(answer.getBytes(StandardCharsets.ISO_8859_1));
            }
        } catch (IOException closed) {
            // The other direction or the test closed the connection.
        }
    }

    private void forwardCommands(Socket client, Socket upstream) {
        try (client; upstream) {
            BufferedReader commands = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
            String command;
            while ((command = commands.readLine()) != null) {
                boolean disturb = fault != Fault.REPORT_LARGER_SIZES
                        && download.matcher(command).find()
                        && remainingFaults.getAndUpdate(count -> Math.max(0, count - 1)) > 0;
                if (disturb && fault == Fault.CLOSE_CONNECTION) {
                    refusedLogins.set(loginsToRefuse);
                    return;
                }
                if (disturb) {
                    String tag = command.substring(0, command.indexOf(' '));
                    client.getOutputStream().write((tag + " NO Temporary failure\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    continue;
                }
                upstream.getOutputStream().write((command + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            }
        } catch (IOException closed) {
            // The other direction or the test closed the connection.
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
