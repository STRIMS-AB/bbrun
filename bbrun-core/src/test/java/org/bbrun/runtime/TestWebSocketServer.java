package org.bbrun.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Just enough of a WebSocket server (RFC 6455) for the tests: at {@code /ws/echo} it greets with
 * {@code {"type": "hello", "auth": <Authorization>}} and echoes each text message; {@code "bye"}
 * makes it close with 1008. Anything else is refused with 403 and {@code {"message": "no"}}.
 */
final class TestWebSocketServer implements AutoCloseable {

    final Map<String, String> seen = new ConcurrentHashMap<>();
    private final ServerSocket server;

    TestWebSocketServer() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread accept = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    Thread t = new Thread(() -> serve(s));
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        accept.setDaemon(true);
        accept.start();
    }

    int port() {
        return server.getLocalPort();
    }

    @Override
    public void close() throws IOException {
        server.close();
    }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String requestLine = line(in);
            Map<String, String> headers = new LinkedHashMap<>();
            for (String h = line(in); !h.isEmpty(); h = line(in)) {
                int colon = h.indexOf(':');
                headers.put(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
            }
            String path = requestLine.split(" ")[1];
            seen.put("path", path);
            seen.put("authorization", String.valueOf(headers.get("authorization")));
            seen.put("protocols", String.valueOf(headers.get("sec-websocket-protocol")));
            if (!path.startsWith("/ws/echo")) {
                byte[] body = "{\"message\": \"no\"}".getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
                return;
            }
            String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                    (headers.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            String protocol = headers.get("sec-websocket-protocol");
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept
                    + (protocol != null ? "\r\nSec-WebSocket-Protocol: " + protocol.split(",")[0].trim() : "")
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            send(out, 1, ("{\"type\": \"hello\", \"auth\": \"" + headers.get("authorization") + "\"}").getBytes(StandardCharsets.UTF_8));
            while (true) {
                int b0 = in.read();
                if (b0 < 0) {
                    seen.put("ended", "without a close");
                    return;
                }
                int opcode = b0 & 0x0f;
                int b1 = in.read();
                long len = b1 & 0x7f;
                if (len == 126) len = (in.read() << 8) | in.read();
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
                }
                byte[] mask = in.readNBytes(4);
                byte[] payload = in.readNBytes((int) len);
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                if (opcode == 8) {
                    seen.put("ended", "closed by the client");
                    send(out, 8, payload);
                    return;
                }
                if (opcode == 9) {
                    send(out, 10, payload);
                    continue;
                }
                String text = new String(payload, StandardCharsets.UTF_8);
                if (text.equals("bye")) {
                    byte[] reason = "policy".getBytes(StandardCharsets.UTF_8);
                    byte[] close = new byte[2 + reason.length];
                    close[0] = (byte) (1008 >> 8);
                    close[1] = (byte) (1008 & 0xff);
                    System.arraycopy(reason, 0, close, 2, reason.length);
                    send(out, 8, close);
                    in.readAllBytes(); // the client's close, then the end
                    seen.put("ended", "closed by the server");
                    return;
                }
                send(out, 1, payload);
            }
        } catch (Exception e) {
            seen.put("error", String.valueOf(e));
        }
    }

    private static void send(OutputStream out, int opcode, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        if (payload.length < 126) {
            frame.write(payload.length);
        } else {
            frame.write(126);
            frame.write(payload.length >> 8);
            frame.write(payload.length & 0xff);
        }
        frame.write(payload);
        out.write(frame.toByteArray());
        out.flush();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') sb.append((char) c);
        }
        return sb.toString();
    }
}
