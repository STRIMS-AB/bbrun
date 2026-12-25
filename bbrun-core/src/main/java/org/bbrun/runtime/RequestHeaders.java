package org.bbrun.runtime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Headers for one request, made by {@code headers({...})} in a script and passed as an argument of a
 * resource call: {@code api.get("/files/x", headers({"Accept-Language": "fr"}))}.
 */
public record RequestHeaders(Map<String, String> values) {
    public RequestHeaders {
        // Not Map.copyOf: names made to have one hash would each be compared with all before
        Map<String, String> copy = new LinkedHashMap<>();
        if (values != null) values.forEach((k, v) -> copy.put(Objects.requireNonNull(k), Objects.requireNonNull(v)));
        values = Collections.unmodifiableMap(copy);
    }

    /**
     * Headers as a mock reads them: names in any case, as HTTP has them and as
     * {@code response.headers} reads them. {@code headers["x-transaction-id"]} finds
     * {@code X-Transaction-Id}.
     */
    public static Map<String, String> ignoringCase(Map<String, String> headers) {
        java.util.TreeMap<String, String> named = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headers != null) named.putAll(headers);
        return java.util.Collections.unmodifiableMap(named);
    }
}
