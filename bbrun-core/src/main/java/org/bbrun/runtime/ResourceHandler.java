package org.bbrun.runtime;

import org.bbrun.config.ResourceDefinition;

import java.util.List;
import java.util.Map;

public interface ResourceHandler {
    ResourceDefinition getDefinition();
    ResponseObject execute(String operation, List<Object> args, Map<String, String> customHeaders);

    /** A call with its options ({@code timeout(ms)}); a handler that has none to apply ignores them. */
    default ResponseObject execute(String operation, List<Object> args, Map<String, String> customHeaders, CallOptions options) {
        return execute(operation, args, customHeaders);
    }
}
