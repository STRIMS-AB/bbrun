package org.bbrun.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** bbrun init writes a project that runs at once, and never replaces a file. */
class InitCommandTest {

    @TempDir
    Path folder;

    @Test
    void theStarterProjectRunsOnItsMock() {
        Path project = folder.resolve("shop");

        assertEquals(0, new CommandLine(new Main()).execute("init", project.toString()));
        assertTrue(Files.isRegularFile(project.resolve("bbrun.yaml")));
        assertTrue(Files.isRegularFile(project.resolve("mocks/shopApi.yaml")));

        assertEquals(0, new CommandLine(new Main()).execute("run", "-q", "--no-color",
                "-c", project.resolve("bbrun.yaml").toString(),
                project.resolve("checkout.bbrun").toString()));
    }

    @Test
    void aFileThatIsThereIsNotReplaced() throws IOException {
        Files.writeString(folder.resolve("bbrun.yaml"), "mine: true\n");

        assertEquals(1, new CommandLine(new Main()).execute("init", folder.toString()));
        assertEquals("mine: true\n", Files.readString(folder.resolve("bbrun.yaml")));
        assertTrue(Files.notExists(folder.resolve("checkout.bbrun")), "nothing is written when one file is in the way");
    }
}
