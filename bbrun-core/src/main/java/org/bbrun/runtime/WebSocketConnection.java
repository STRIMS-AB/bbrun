package org.bbrun.runtime;

import com.alibaba.fastjson2.JSON;
import dev.iconn.api.http.WebSocketSession;

import java.time.Duration;
import java.util.Optional;

/**
 * A WebSocket a script opened with {@code resource.websocket(path)}: {@code ws.receive(ms)},
 * {@code ws.send(value)}, {@code ws.close()}, and {@code ws.open}, {@code ws.closeCode},
 * {@code ws.closeReason}. A message that is JSON is read as an object, like a response body.
 */
public final class WebSocketConnection implements AutoCloseable {

    private final String resource;
    private final String path;
    private final WebSocketSession session;

    public WebSocketConnection(String resource, String path, WebSocketSession session) {
        this.resource = resource;
        this.path = path;
        this.session = session;
    }

    public String resource() {
        return resource;
    }

    public String path() {
        return path;
    }

    /** The next message, waiting at most {@code timeoutMs}: JSON as an object, other text as it is; null when none came. */
    public Object receive(long timeoutMs) {
        Optional<String> next = session.receive(Duration.ofMillis(Math.max(0, timeoutMs)));
        return next.map(WebSocketConnection::parse).orElse(null);
    }

    /** Sends a string as it is, anything else as JSON. */
    public void send(Object value) {
        session.send(value instanceof String s ? s : JSON.toJSONString(value));
    }

    public boolean isOpen() {
        return session.isOpen();
    }

    public Integer closeCode() {
        return session.closeCode().orElse(null);
    }

    public String closeReason() {
        return session.closeReason().orElse(null);
    }

    @Override
    public void close() {
        session.close();
    }

    private static Object parse(String text) {
        String t = text.trim();
        if (t.startsWith("{") || t.startsWith("[")) {
            try {
                return JSON.parse(t);
            } catch (Exception e) {
                return text;
            }
        }
        return text;
    }

    @Override
    public String toString() {
        return "<websocket " + resource + " " + path + (isOpen() ? "" : ", closed " + closeCode()) + ">";
    }
}
