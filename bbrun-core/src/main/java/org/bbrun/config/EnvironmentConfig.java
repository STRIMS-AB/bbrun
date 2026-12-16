package org.bbrun.config;

import java.util.*;

/**
 * One environment of the configuration: the resources scripts reach there.
 *
 * @param queries what {@code queries:} holds for this environment, as it is written: each
 *                name with its query (the file's own section, then the environment's, which
 *                replaces a query of the same name). A worker reads them when it starts
 *                and says what is wrong with one; nothing else reads them
 */
public record EnvironmentConfig(
        String name,
        Map<String, ResourceDefinition> resources,
        Map<String, Object> queries
) {
    public EnvironmentConfig {
        // in the order of the file, as queries are (Map.copyOf's order changes from one run to the next)
        resources = resources != null && !resources.isEmpty()
                ? Collections.unmodifiableMap(new LinkedHashMap<>(resources)) : Map.of();
        queries = queries != null && !queries.isEmpty()
                ? Collections.unmodifiableMap(new LinkedHashMap<>(queries)) : Map.of();
    }

    public EnvironmentConfig(String name, Map<String, ResourceDefinition> resources) {
        this(name, resources, Map.of());
    }

    public ResourceDefinition getResource(String resourceName) {
        ResourceDefinition def = resources.get(resourceName);
        if (def == null) {
            throw new ConfigurationException(
                    "Unknown resource '" + resourceName + "' in environment '" + name + "'. " +
                    "Available resources: " + resources.keySet()
            );
        }
        return def;
    }

    public boolean hasResource(String resourceName) {
        return resources.containsKey(resourceName);
    }
}
