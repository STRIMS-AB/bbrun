package org.bbrun.cli;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** `--help` and `--version`: bbrun and each of its commands answer them, and ask for nothing else. */
class HelpTest {

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    private int bbrun(String... args) {
        out.getBuffer().setLength(0);
        err.getBuffer().setLength(0);
        return new CommandLine(new Main())
                .setOut(new PrintWriter(out, true))
                .setErr(new PrintWriter(err, true))
                .execute(args);
    }

    @Test
    void everyCommandAnswersHelpWithItsOwnUsage() {
        Set<String> commands = new CommandLine(new Main()).getSubcommands().keySet();
        assertEquals(Set.of("init", "run", "validate", "envs", "models", "load", "libraries", "worker"), commands);
        for (String command : commands) {
            assertEquals(0, bbrun(command, "--help"), command + " --help: " + err);
            assertEquals("", err.toString(), command + " --help asks for nothing");
            assertTrue(out.toString().startsWith("Usage: bbrun " + command + " "), out.toString());
            assertTrue(out.toString().contains("-h, --help"), out.toString());

            assertEquals(0, bbrun(command, "-h"), command + " -h: " + err);
            assertTrue(out.toString().startsWith("Usage: bbrun " + command + " "), out.toString());
        }
    }

    @Test
    void helpOfBbrunListsItsCommands() {
        assertEquals(0, bbrun("--help"));
        assertEquals("", err.toString());
        assertTrue(out.toString().startsWith("Usage: bbrun "), out.toString());
        for (String command : new CommandLine(new Main()).getSubcommands().keySet()) {
            assertTrue(out.toString().contains("\n  " + command + " "), command + " is listed: " + out);
        }
    }

    @Test
    void theVersionIsTheSameOnBbrunAndOnACommand() {
        assertEquals(0, bbrun("--version"));
        assertEquals("bbrun " + Main.VERSION, out.toString().strip());
        assertEquals(0, bbrun("worker", "--version"));
        assertEquals("bbrun " + Main.VERSION, out.toString().strip());
    }

    @Test
    void aCommandWithoutWhatItNeedsStillSaysWhatIsMissing() {
        assertEquals(2, bbrun("worker", "--pool", "batch"));
        assertTrue(err.toString().startsWith("Missing required parameter: '<address>'"), err.toString());
    }
}
