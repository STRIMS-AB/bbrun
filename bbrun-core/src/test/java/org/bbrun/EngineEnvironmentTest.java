package org.bbrun;

import org.bbrun.config.ConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An engine runs in one environment of its configuration file: the default, or the one it is told. */
class EngineEnvironmentTest {

    @Test
    void theEngineKnowsTheResourcesOfTheChosenEnvironmentOnly(@TempDir Path folder) throws IOException {
        Path file = folder.resolve("bbrun.yaml");
        Files.writeString(file, """
                defaultEnvironment: staging
                environments:
                  staging:
                    resources:
                      shopApi: { baseUrl: "http://staging.internal:8080" }
                      stagingOnly: { baseUrl: "http://staging.internal:8081" }
                  production:
                    resources:
                      shopApi: { baseUrl: "http://shop.internal:8080" }
                      ledger: { baseUrl: "http://ledger.internal:9000" }
                """);
        var byDefault = IntegrationEngine.fromConfig(file).build().getConfig().getEnvironment(null);
        assertEquals("staging", byDefault.name());
        assertEquals(Set.of("shopApi", "stagingOnly"), byDefault.resources().keySet());

        var production = IntegrationEngine.fromConfig(file).environment("production").build().getConfig().getEnvironment(null);
        assertEquals("production", production.name());
        assertEquals(Set.of("shopApi", "ledger"), production.resources().keySet());
        assertEquals("http://shop.internal:8080", production.resources().get("shopApi").baseUrl());

        assertEquals("staging", IntegrationEngine.fromConfig(file).environment(" ").build().getConfig().getEnvironment(null).name());
        String said = assertThrows(ConfigurationException.class,
                () -> IntegrationEngine.fromConfig(file).environment("prod").build()).getMessage();
        assertTrue(said.contains("'prod' not found"), said);
        assertThrows(ConfigurationException.class, () -> IntegrationEngine.create().environment("production").build());
    }
}
