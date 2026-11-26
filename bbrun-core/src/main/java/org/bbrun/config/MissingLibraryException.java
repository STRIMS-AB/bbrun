package org.bbrun.config;

import java.util.List;

/**
 * A resource of the environment needs a library that is not there: the JDBC driver of a
 * database whose licence does not let iconn carry it, the connector of a service. The bbrun
 * command adds libraries named in {@code bbrun.yaml} ({@code libraries}); a program that embeds
 * bbrun adds them to its own build.
 */
public class MissingLibraryException extends ConfigurationException {

    private final List<String> artifacts;

    public MissingLibraryException(String message, List<String> artifacts, Throwable cause) {
        super(message, cause);
        this.artifacts = List.copyOf(artifacts);
    }

    /** What to add, any one of them, as {@code groupId:artifactId}. */
    public List<String> artifacts() {
        return artifacts;
    }
}
