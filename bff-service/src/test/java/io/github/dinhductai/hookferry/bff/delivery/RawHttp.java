package io.github.dinhductai.hookferry.bff.delivery;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;

/** One HTTP/1.1 GET over a plain socket, for request targets the JDK client refuses to send, such as {@code %zz}. */
final class RawHttp {

    record Answer(int status, String head, String body) {}

    private RawHttp() {}

    /**
     * @param extraHeaderLines further header lines, each ending with CRLF, such as a signed-in browser's cookies
     */
    static Answer get(int port, String target, String correlationId, String extraHeaderLines) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + target + " HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Correlation-ID: " + correlationId + "\r\n"
                            + extraHeaderLines + "Connection: close\r\n\r\n")
                    .getBytes(US_ASCII));
            out.flush();
            String answer = new String(socket.getInputStream().readAllBytes(), UTF_8);
            int endOfHead = answer.indexOf("\r\n\r\n");
            String head = answer.substring(0, endOfHead);
            return new Answer(Integer.parseInt(head.substring(9, 12)), head, answer.substring(endOfHead + 4));
        }
    }
}
