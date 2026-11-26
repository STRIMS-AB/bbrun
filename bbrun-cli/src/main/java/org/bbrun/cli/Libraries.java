package org.bbrun.cli;

import org.bbrun.config.BBRunConfig;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The libraries a project adds to the bbrun command ({@code libraries} in {@code bbrun.yaml}):
 * the JDBC driver of a database whose licence does not let bbrun carry it, the connector of a
 * service iconn does not reach by itself. Each entry is Maven coordinates (fetched from Maven
 * Central with what they need), a jar, or a folder whose jars are all taken; paths start at
 * the folder of {@code bbrun.yaml}.
 *
 * <p>They are put on the context class loader of the run, where iconn looks for connectors and
 * drivers. So they need a JVM: the native executable hands a run that declares them to Java
 * ({@link JavaHandover}).
 */
final class Libraries {

    private Libraries() {
    }

    /** The jars of each entry, in the order written: coordinates with everything they need. */
    static Map<String, List<Path>> jarsByEntry(BBRunConfig config) throws IOException {
        Path base = config.basePath() != null ? config.basePath() : Path.of("");
        MavenLibraries maven = MavenLibraries.standard();
        Map<String, List<Path>> out = new LinkedHashMap<>();
        for (String entry : config.libraries()) {
            if (MavenLibraries.Coordinates.looksLike(entry)) {
                out.put(entry, maven.resolve(List.of(MavenLibraries.Coordinates.parse(entry))));
                continue;
            }
            Path path = base.resolve(entry).normalize();
            if (Files.isDirectory(path)) {
                try (Stream<Path> files = Files.list(path)) {
                    out.put(entry, files.filter(f -> f.getFileName().toString().endsWith(".jar")).sorted().toList());
                }
            } else if (Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")) {
                out.put(entry, List.of(path));
            } else {
                throw new IOException("Library '" + entry + "' is neither Maven coordinates (group:artifact:version) nor a jar"
                        + " or a folder of jars: " + path + " does not exist");
            }
        }
        return out;
    }

    /** Every jar of the project's libraries, each once. */
    static List<Path> jars(BBRunConfig config) throws IOException {
        List<Path> all = new ArrayList<>();
        for (List<Path> jars : jarsByEntry(config).values()) {
            for (Path jar : jars) {
                if (!all.contains(jar)) all.add(jar);
            }
        }
        return all;
    }

    /** A class loader that sees bbrun and these jars. */
    static ClassLoader classLoader(List<Path> jars) {
        URL[] urls = jars.stream().map(jar -> {
            try {
                return jar.toUri().toURL();
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException(jar.toString(), e);
            }
        }).toArray(URL[]::new);
        return new URLClassLoader("bbrun-libraries", urls, Libraries.class.getClassLoader());
    }
}
