package org.bbrun.runtime;

import java.util.Map;

/**
 * Headers for one request, made by {@code headers({...})} in a script and passed as an argument of a
 * resource call: {@code api.get("/files/x", headers({"Accept-Language": "fr"}))}.
 */
public record RequestHeaders(Map<String, String> values) {
    public RequestHeaders {
        values = values != null ? Map.copyOf(values) : Map.of();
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
