package io.github.dinhductai.hookferry.bff.delivery;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A stand-in for Delivery that answers with raw HTTP/1.1 written by a script, for what WireMock cannot do: hold part
 * of a body back until the test says so, or break a body off after its status line. Each connection reads the request
 * head, runs the current script, and closes.
 */
final class ScriptedDelivery implements AutoCloseable {

    /** Writes an answer to Delivery's side of the connection. */
    @FunctionalInterface
    interface Script {
        void answer(OutputStream out) throws Exception;
    }

    private final ServerSocket server;
    private final AtomicReference<Script> script = new AtomicReference<>(out -> {});

    ScriptedDelivery() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().name("scripted-delivery").start(this::acceptAll);
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    void answerWith(Script next) {
        script.set(next);
    }

    /** The head of a chunked 200 answer. */
    static void writeChunkedHead(OutputStream out) throws IOException {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n"
                .getBytes(US_ASCII));
    }

    static void writeChunk(OutputStream out, byte[] chunk) throws IOException {
        out.write((Integer.toHexString(chunk.length) + "\r\n").getBytes(US_ASCII));
        out.write(chunk);
        out.write("\r\n".getBytes(US_ASCII));
        out.flush();
    }

    static void writeLastChunk(OutputStream out) throws IOException {
        out.write("0\r\n\r\n".getBytes(US_ASCII));
        out.flush();
    }

    private void acceptAll() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                Thread.ofPlatform().daemon().start(() -> answer(socket));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void answer(Socket socket) {
        try (socket) {
            skipRequestHead(socket.getInputStream());
            script.get().answer(socket.getOutputStream());
        } catch (Exception ignored) {
            // The BFF hung up, or the script broke the connection off on purpose.
        }
    }

    /** Reads up to the blank line that ends the request head; the BFF sends no body. */
    private static void skipRequestHead(InputStream in) throws IOException {
        int matched = 0;
        byte[] end = "\r\n\r\n".getBytes(US_ASCII);
        while (matched < end.length) {
            int next = in.read();
            if (next < 0) {
                throw new IOException("The request head ended early");
            }
            matched = next == end[matched] ? matched + 1 : (next == end[0] ? 1 : 0);
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
