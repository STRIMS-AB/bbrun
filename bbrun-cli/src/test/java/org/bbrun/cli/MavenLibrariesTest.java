package org.bbrun.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/** Libraries by their coordinates, from a repository laid out as Maven Central is, served here. */
class MavenLibrariesTest {

    @TempDir
    Path cache;

    private HttpServer server;
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final List<String> asked = new ArrayList<>();

    @BeforeEach
    void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repo/", exchange -> {
            String path = exchange.getRequestURI().getPath().substring("/repo/".length());
            synchronized (asked) {
                asked.add(path);
            }
            byte[] body = files.get(path);
            exchange.sendResponseHeaders(body != null ? 200 : 404, body != null ? body.length : -1);
            if (body != null) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private MavenLibraries maven() {
        return new MavenLibraries(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/repo"), cache);
    }

    private void publish(String group, String artifact, String version, String pomBody, boolean jar) throws Exception {
        String base = group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version;
        put(base + ".pom", ("""
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version>
                  %s
                </project>
                """).formatted(group, artifact, version, pomBody).getBytes(StandardCharsets.UTF_8));
        if (jar) put(base + ".jar", (artifact + "-" + version).getBytes(StandardCharsets.UTF_8));
    }

    private void put(String path, byte[] content) throws Exception {
        files.put(path, content);
        files.put(path + ".sha1", (HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content))
                + "  " + path.substring(path.lastIndexOf('/') + 1)).getBytes(StandardCharsets.US_ASCII));
    }

    private static List<String> names(List<Path> jars) {
        return jars.stream().map(p -> p.getFileName().toString()).toList();
    }

    @Test
    void aLibraryComesWithWhatItNeedsToRunAndNothingElse() throws Exception {
        // The parent says which version of the client the driver uses, through a property
        publish("org.example", "parent", "1", """
                <packaging>pom</packaging>
                <properties><client.version>2.1</client.version></properties>
                <dependencyManagement><dependencies>
                  <dependency><groupId>org.example</groupId><artifactId>client</artifactId><version>${client.version}</version></dependency>
                </dependencies></dependencyManagement>
                """, false);
        publish("org.example", "driver", "1.0", """
                <parent><groupId>org.example</groupId><artifactId>parent</artifactId><version>1</version></parent>
                <dependencies>
                  <dependency><groupId>org.example</groupId><artifactId>client</artifactId></dependency>
                  <dependency><groupId>org.example</groupId><artifactId>runtime-only</artifactId><version>${project.version}</version><scope>runtime</scope></dependency>
                  <dependency><groupId>org.example</groupId><artifactId>cloud-sdk</artifactId><version>3</version><optional>true</optional></dependency>
                  <dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4</version><scope>test</scope></dependency>
                  <dependency><groupId>org.example</groupId><artifactId>api</artifactId><version>1</version><scope>provided</scope></dependency>
                </dependencies>
                """, true);
        publish("org.example", "client", "2.1", """
                <dependencies>
                  <dependency><groupId>org.example</groupId><artifactId>logging</artifactId><version>5</version>
                    <exclusions><exclusion><groupId>org.example</groupId><artifactId>noise</artifactId></exclusion></exclusions>
                  </dependency>
                </dependencies>
                """, true);
        publish("org.example", "logging", "5", """
                <dependencies>
                  <dependency><groupId>org.example</groupId><artifactId>noise</artifactId><version>1</version></dependency>
                </dependencies>
                """, true);
        publish("org.example", "runtime-only", "1.0", "", true);

        List<Path> jars = maven().resolve(List.of(MavenLibraries.Coordinates.parse("org.example:driver:1.0")));

        assertEquals(List.of("driver-1.0.jar", "client-2.1.jar", "runtime-only-1.0.jar", "logging-5.jar"), names(jars));
        assertEquals("driver-1.0", Files.readString(jars.get(0)));
        assertFalse(asked.stream().anyMatch(p -> p.contains("cloud-sdk") || p.contains("junit") || p.contains("noise") || p.contains("/api/")),
                "what a library does not need to run is never fetched: " + asked);
    }

    @Test
    void theNearestVersionWinsAndAMovedLibraryIsFollowed() throws Exception {
        publish("org.example", "app", "1", """
                <dependencies>
                  <dependency><groupId>org.example</groupId><artifactId>a</artifactId><version>1</version></dependency>
                  <dependency><groupId>org.example</groupId><artifactId>shared</artifactId><version>2</version></dependency>
                </dependencies>
                """, true);
        publish("org.example", "a", "1", """
                <dependencies>
                  <dependency><groupId>org.example</groupId><artifactId>shared</artifactId><version>1</version></dependency>
                </dependencies>
                """, true);
        publish("org.example", "shared", "2", "", true);
        publish("org.example", "shared", "1", "", true);
        publish("old.example", "driver", "9", """
                <distributionManagement><relocation><groupId>org.example</groupId><artifactId>app</artifactId><version>1</version></relocation></distributionManagement>
                """, false);

        assertEquals(List.of("app-1.jar", "a-1.jar", "shared-2.jar"),
                names(maven().resolve(List.of(MavenLibraries.Coordinates.parse("old.example:driver:9")))));
    }

    @Test
    void aFileThatIsNotWhatTheRepositoryPublishedIsRefused() throws Exception {
        publish("org.example", "driver", "1.0", "", true);
        files.put("org/example/driver/1.0/driver-1.0.jar", "something else".getBytes(StandardCharsets.UTF_8));

        IOException e = assertThrows(IOException.class,
                () -> maven().resolve(List.of(MavenLibraries.Coordinates.parse("org.example:driver:1.0"))));
        assertTrue(e.getMessage().contains("is not the file the repository published"), e.getMessage());
        assertFalse(Files.exists(cache.resolve("org/example/driver/1.0/driver-1.0.jar")), "nothing unchecked is kept");
    }

    @Test
    void aLibraryIsFetchedOnce() throws Exception {
        publish("org.example", "driver", "1.0", "", true);
        maven().resolve(List.of(MavenLibraries.Coordinates.parse("org.example:driver:1.0")));
        server.stop(0);

        // The repository is gone: what was fetched is kept
        assertEquals(List.of("driver-1.0.jar"),
                names(maven().resolve(List.of(MavenLibraries.Coordinates.parse("org.example:driver:1.0")))));
    }

    @Test
    void whatIsNotThereOrNotALibraryIsSaidPlainly() {
        IOException missing = assertThrows(IOException.class,
                () -> maven().resolve(List.of(MavenLibraries.Coordinates.parse("org.example:nothing:1"))));
        assertTrue(missing.getMessage().endsWith("nothing-1.pom does not exist: check the library's coordinates"), missing.getMessage());

        IllegalArgumentException wrong = assertThrows(IllegalArgumentException.class,
                () -> MavenLibraries.Coordinates.parse("org.example:driver"));
        assertTrue(wrong.getMessage().startsWith("A library from Maven Central is group:artifact:version"));
        assertTrue(MavenLibraries.Coordinates.looksLike("com.mysql:mysql-connector-j:9.4.0"));
        assertFalse(MavenLibraries.Coordinates.looksLike("drivers/"));
        assertFalse(MavenLibraries.Coordinates.looksLike("lib/ojdbc11.jar"));
    }
}
