package io.github.dinhductai.hookferry.delivery.dispatch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A plain socket server for what WireMock cannot show: the exact request bytes on the wire, a response that stops
 * half way, and whether the client closed its connection. Each connection gets its own thread.
 */
final class RawHttpServer implements AutoCloseable {

    /** Answers one connection. */
    @FunctionalInterface
    interface Handler {
        void handle(RawHttpServer server, InputStream in, OutputStream out) throws IOException;
    }

    private final ServerSocket socket;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final List<String> heads = new CopyOnWriteArrayList<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final CountDownLatch clientClosed = new CountDownLatch(1);

    RawHttpServer(Handler handler) throws IOException {
        socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        threads.execute(() -> {
            while (!socket.isClosed()) {
                try {
                    Socket connection = socket.accept();
                    connections.incrementAndGet();
                    threads.execute(() -> serve(connection, handler));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    int port() {
        return socket.getLocalPort();
    }

    /** Every request head received, request line and header lines, as sent. */
    List<String> heads() {
        return List.copyOf(heads);
    }

    int connections() {
        return connections.get();
    }

    /** Counts down once a handler saw the client close its side, see {@link #awaitClientClose}. */
    CountDownLatch clientClosed() {
        return clientClosed;
    }

    /** Reads one request head and its body of {@code Content-Length} bytes, and records the head. */
    byte[] readRequest(InputStream in) throws IOException {
        String head = readHead(in);
        heads.add(head);
        int length = 0;
        for (String line : head.split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                length = Integer.parseInt(line.substring(15).strip());
            }
        }
        return in.readNBytes(length);
    }

    /** Blocks until the client closes the connection, then counts {@link #clientClosed} down. */
    void awaitClientClose(InputStream in) throws IOException {
        try {
            while (in.read() != -1) {
                // Discard anything else the client sends.
            }
        } catch (IOException e) {
            // A reset is a close too.
        }
        clientClosed.countDown();
    }

    static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int next = in.read();
            if (next == -1) {
                throw new IOException("The client closed before the end of the request head");
            }
            head.write(next);
            matched =
                    (next == '\r' && (matched == 0 || matched == 2)) || (next == '\n' && (matched == 1 || matched == 3))
                            ? matched + 1
                            : 0;
        }
        return head.toString(StandardCharsets.US_ASCII);
    }

    private void serve(Socket connection, Handler handler) {
        try (connection) {
            handler.handle(this, connection.getInputStream(), connection.getOutputStream());
        } catch (IOException e) {
            // The test decides what the connection should have shown.
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
        threads.shutdownNow();
    }
}
