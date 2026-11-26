package org.bbrun.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Libraries a project adds in bbrun.yaml: a connector for a service iconn does not reach by
 * itself, a driver bbrun does not carry. On Java the command loads them; iconn finds them.
 */
class LibrariesTest {

    @TempDir
    Path project;

    private ClassLoader before;
    private final PrintStream out = System.out;

    @BeforeEach
    void keepTheClassLoader() {
        before = Thread.currentThread().getContextClassLoader();
    }

    @AfterEach
    void putItBack() {
        Thread.currentThread().setContextClassLoader(before);
        System.setOut(out);
    }

    /** Runs the command in this process, as on Java: what it prints, and its status. */
    private Result bbrun(String... args) {
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
        int status;
        try {
            status = new CommandLine(new Main()).execute(args);
        } finally {
            System.setOut(out);
        }
        return new Result(status, printed.toString(StandardCharsets.UTF_8));
    }

    private record Result(int status, String printed) {
    }

    /** A jar that holds only the service file naming the fake broker's connector. */
    private Path connectorJar(Path folder) throws Exception {
        Files.createDirectories(folder);
        Path jar = folder.resolve("fakebroker-connector.jar");
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
            out.putNextEntry(new JarEntry("META-INF/services/dev.iconn.api.spi.ConnectorFactory"));
            out.write(FakeBrokerConnectorFactory.class.getName().getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    @Test
    void aConnectorAddedAsALibraryOpensAServiceIconnDoesNotReachByItself() throws Exception {
        connectorJar(project.resolve("connectors"));
        Files.writeString(project.resolve("bbrun.yaml"), """
                libraries:
                  - connectors/
                environments:
                  local:
                    resources:
                      events:
                        type: queue
                        engine: fakebroker
                        topic: orders.placed
                """);
        Files.writeString(project.resolve("publish.bbrun"), """
                events.send({ "orderId": "ord_1" })
                assert response.body.topic == "orders.placed"
                """);

        Result run = bbrun("run", "--json", "-c", project.resolve("bbrun.yaml").toString(),
                project.resolve("publish.bbrun").toString());

        assertEquals(0, run.status(), run.printed());
        assertEquals(1, FakeBrokerConnectorFactory.SENT.get("orders.placed").size());
    }

    @Test
    void withoutTheLibraryTheServiceIsNotQuietlyMocked() throws Exception {
        Files.writeString(project.resolve("bbrun.yaml"), """
                environments:
                  local:
                    resources:
                      events:
                        type: queue
                        engine: fakebroker
                        topic: orders.placed
                """);
        Files.writeString(project.resolve("publish.bbrun"), "events.send({ \"orderId\": \"ord_1\" })\n");

        Result run = bbrun("run", "--json", "-c", project.resolve("bbrun.yaml").toString(),
                project.resolve("publish.bbrun").toString());

        assertEquals(1, run.status());
        assertTrue(run.printed().contains("No connector found for type='queue' with provider='real'"), run.printed());
    }

    @Test
    void aDriverBbrunDoesNotCarryIsAddedAsALibrary() throws Exception {
        Files.writeString(project.resolve("bbrun.yaml"), """
                environments:
                  local:
                    resources:
                      shop:
                        type: sql
                        engine: mysql
                        host: 127.0.0.1
                        port: 1
                        database: shop
                """);
        Files.writeString(project.resolve("read.bbrun"), "shop.query(\"select 1\")\n");

        // Without it: what to add, and where
        Result missing = bbrun("run", "--json", "-c", project.resolve("bbrun.yaml").toString(),
                project.resolve("read.bbrun").toString());
        assertEquals(1, missing.status());
        assertTrue(missing.printed().contains("mysql needs its JDBC driver, and none is on the classpath: add com.mysql:mysql-connector-j"
                + " or org.mariadb.jdbc:mariadb-java-client. Add it to bbrun.yaml, with the version you use:"
                + " libraries: [com.mysql:mysql-connector-j:<version>]"), missing.printed());

        // With it: the driver is found, and tries the server (nothing listens on port 1)
        Path driver = Path.of(System.getProperty("bbrun.test.mysqlDriver"));
        Files.writeString(project.resolve("bbrun.yaml"), "libraries: [\"" + driver + "\"]\n"
                + Files.readString(project.resolve("bbrun.yaml")));
        Result connecting = bbrun("run", "--json", "-c", project.resolve("bbrun.yaml").toString(),
                project.resolve("read.bbrun").toString());
        assertEquals(1, connecting.status());
        assertFalse(connecting.printed().contains("needs its JDBC driver"), connecting.printed());
        assertTrue(connecting.printed().contains("sql resource error on shop: ") && connecting.printed().contains("Connection refused"),
                connecting.printed());
    }

    @Test
    void theLibrariesCommandSaysWhatEachEntryAdds() throws Exception {
        Path jar = connectorJar(project.resolve("connectors"));
        Files.writeString(project.resolve("bbrun.yaml"), "libraries: [connectors/]\n");

        Result listed = bbrun("libraries", "-c", project.resolve("bbrun.yaml").toString());

        assertEquals(0, listed.status());
        assertTrue(listed.printed().contains("• connectors/\n      " + jar), listed.printed());
    }

    @Test
    void anEntryThatIsNothingIsSaidPlainly() throws Exception {
        Files.writeString(project.resolve("bbrun.yaml"), "libraries: [drivers/ojdbc11.jar]\n");
        Files.writeString(project.resolve("x.bbrun"), "print \"x\"\n");

        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        PrintStream stderr = System.err;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            Result run = bbrun("run", "-c", project.resolve("bbrun.yaml").toString(), project.resolve("x.bbrun").toString());
            assertEquals(1, run.status());
        } finally {
            System.setErr(stderr);
        }
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Library 'drivers/ojdbc11.jar' is neither Maven coordinates"),
                err.toString(StandardCharsets.UTF_8));
    }
}
