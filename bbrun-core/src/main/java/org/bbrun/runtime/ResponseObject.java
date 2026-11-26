package org.bbrun.runtime;

import com.alibaba.fastjson2.JSON;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The answer to a resource call. {@code headers} keeps each header's first value, {@code headerValues}
 * all of them; {@code raw} is the body exactly as it came over HTTP (null for an answer that was not
 * bytes on a wire: a mock's, a database's), which a script reads as {@code response.bytes} (base64),
 * {@code response.size} and {@code response.sha256}.
 */
public record ResponseObject(
        int status,
        Map<String, String> headers,
        Object body,
        long time,
        byte[] raw,
        Map<String, List<String>> headerValues
) {
    public ResponseObject(int status, Map<String, String> headers, Object body, long time) {
        this(status, headers, body, time, null, null);
    }

    public ResponseObject {
        // Header names are case-insensitive: response.headers.location reads Location
        java.util.TreeMap<String, String> named = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headers != null) named.putAll(headers);
        headers = Collections.unmodifiableMap(named);
        java.util.TreeMap<String, List<String>> all = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headerValues != null) {
            headerValues.forEach((k, v) -> all.put(k, List.copyOf(v)));
        } else {
            named.forEach((k, v) -> all.put(k, List.of(v)));
        }
        headerValues = Collections.unmodifiableMap(all);
    }

    public boolean isSuccess() {
        return status >= 200 && status < 300;
    }

    /** The body's bytes: as they came, else the body as text (a string as it is, anything else as JSON) in UTF-8. */
    public byte[] bytes() {
        if (raw != null) return raw;
        if (body == null) return new byte[0];
        String text = body instanceof String s ? s : JSON.toJSONString(body);
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
