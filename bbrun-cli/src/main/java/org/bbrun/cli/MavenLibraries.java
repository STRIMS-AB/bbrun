package org.bbrun.cli;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Libraries named by their Maven coordinates ({@code com.mysql:mysql-connector-j:9.4.0}),
 * fetched from Maven Central with the libraries they need to run: their compile and runtime
 * dependencies, not the optional ones, not the tests'. When two versions of one library are
 * needed, the one nearest to what was named wins, as in Maven. Each file is checked against the
 * SHA-1 the repository publishes for it, then kept in {@code ~/.bbrun/libraries}, so a library
 * is fetched once.
 */
final class MavenLibraries {

    static final URI CENTRAL = URI.create("https://repo1.maven.org/maven2/");

    private final URI repository;
    private final Path cache;
    private final HttpClient http;
    private final Map<String, Pom> poms = new HashMap<>();

    MavenLibraries(URI repository, Path cache) {
        String base = repository.toString();
        this.repository = URI.create(base.endsWith("/") ? base : base + "/");
        this.cache = cache;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    /** Maven Central, or the repository {@code BBRUN_MAVEN_REPOSITORY} names (a mirror); kept in {@code ~/.bbrun/libraries}. */
    static MavenLibraries standard() {
        String mirror = System.getenv("BBRUN_MAVEN_REPOSITORY");
        String home = System.getProperty("user.home");
        return new MavenLibraries(mirror != null && !mirror.isBlank() ? URI.create(mirror) : CENTRAL,
                Path.of(home, ".bbrun", "libraries"));
    }

    /** {@code group:artifact:version}, optionally {@code group:artifact:version:classifier}. */
    record Coordinates(String group, String artifact, String version, String classifier) {

        static boolean looksLike(String text) {
            String[] parts = text.split(":", -1);
            return (parts.length == 3 || parts.length == 4) && !text.contains("/") && !text.contains("\\")
                    && !text.endsWith(".jar");
        }

        static Coordinates parse(String text) {
            String[] parts = text.trim().split(":", -1);
            if (parts.length < 3 || parts.length > 4 || java.util.Arrays.stream(parts).anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("A library from Maven Central is group:artifact:version, like com.mysql:mysql-connector-j:9.4.0, not " + text);
            }
            return new Coordinates(parts[0], parts[1], parts[2], parts.length == 4 ? parts[3] : null);
        }

        /** Group and artifact, and classifier: one library, whatever its version. */
        String key() {
            return group + ":" + artifact + (classifier != null ? ":" + classifier : "");
        }

        String file(String extension, boolean withClassifier) {
            return group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version
                    + (withClassifier && classifier != null ? "-" + classifier : "") + "." + extension;
        }

        @Override
        public String toString() {
            return group + ":" + artifact + ":" + version + (classifier != null ? ":" + classifier : "");
        }
    }

    /** The jars of these libraries and of everything they need to run, each once. */
    List<Path> resolve(List<Coordinates> named) throws IOException {
        record Wanted(Coordinates coordinates, Set<String> exclusions) {
        }
        Map<String, Path> jars = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        Deque<Wanted> queue = new ArrayDeque<>();
        named.forEach(c -> queue.add(new Wanted(c, Set.of())));
        while (!queue.isEmpty()) {
            Wanted wanted = queue.poll();
            Coordinates c = wanted.coordinates();
            if (seen.contains(c.key())) continue;          // a nearer one won
            Pom pom = pom(c);
            if (pom.relocation != null) {                  // moved: com.mysql:mysql-connector-j was mysql:mysql-connector-java
                c = new Coordinates(pom.relocation.group(), pom.relocation.artifact(), pom.relocation.version(), c.classifier());
                if (seen.contains(c.key())) continue;
                pom = pom(c);
            }
            seen.add(c.key());
            if (!"pom".equals(pom.packaging)) {
                jars.put(c.key(), fetch(c.file("jar", true)));
            }
            for (Dependency d : pom.dependencies) {
                Dependency managed = pom.managed.get(d.key());
                String scope = d.scope != null ? d.scope : managed != null && managed.scope != null ? managed.scope : "compile";
                if (!scope.equals("compile") && !scope.equals("runtime")) continue;
                if (d.optional) continue;
                if (d.type != null && !d.type.equals("jar") && !d.type.equals("bundle")) continue;
                if (excluded(wanted.exclusions(), d)) continue;
                String version = d.version != null ? d.version : managed != null ? managed.version : null;
                if (version == null || version.isBlank()) {
                    throw new IOException(c + " needs " + d.group + ":" + d.artifact + " without saying which version:"
                            + " name it in libraries yourself");
                }
                if (version.startsWith("[") || version.startsWith("(")) {
                    throw new IOException(c + " needs " + d.group + ":" + d.artifact + " in a range of versions (" + version
                            + "): name one in libraries yourself");
                }
                Set<String> exclusions = new HashSet<>(wanted.exclusions());
                exclusions.addAll(d.exclusions);
                if (managed != null) exclusions.addAll(managed.exclusions);
                queue.add(new Wanted(new Coordinates(d.group, d.artifact, version, d.classifier), exclusions));
            }
        }
        return new ArrayList<>(jars.values());
    }

    private static boolean excluded(Set<String> exclusions, Dependency d) {
        return exclusions.contains(d.group + ":" + d.artifact) || exclusions.contains(d.group + ":*")
                || exclusions.contains("*:*");
    }

    // ---------------------------------------------------------------
    // POMs: what a library needs, with what it inherits from its parents
    // ---------------------------------------------------------------

    private record Dependency(String group, String artifact, String version, String scope, String type,
                              String classifier, boolean optional, Set<String> exclusions) {
        String key() {
            return group + ":" + artifact + (classifier != null ? ":" + classifier : "");
        }
    }

    private static final class Pom {
        String packaging = "jar";
        final Map<String, String> properties = new HashMap<>();
        final Map<String, Dependency> managed = new LinkedHashMap<>();
        final List<Dependency> dependencies = new ArrayList<>();
        Coordinates relocation;
    }

    private Pom pom(Coordinates c) throws IOException {
        String key = c.group() + ":" + c.artifact() + ":" + c.version();
        Pom known = poms.get(key);
        if (known != null) return known;

        Element project = xml(fetch(c.file("pom", false))).getDocumentElement();
        Pom pom = new Pom();

        Element parentElement = child(project, "parent");
        Pom parent = null;
        if (parentElement != null) {
            parent = pom(new Coordinates(text(parentElement, "groupId"), text(parentElement, "artifactId"),
                    text(parentElement, "version"), null));
            pom.properties.putAll(parent.properties);
        }
        Element properties = child(project, "properties");
        if (properties != null) {
            for (Element p : children(properties)) pom.properties.put(p.getLocalName(), p.getTextContent().trim());
        }
        String group = text(project, "groupId") != null ? text(project, "groupId") : c.group();
        String version = text(project, "version") != null ? text(project, "version") : c.version();
        for (String name : List.of("project.groupId", "pom.groupId", "groupId")) pom.properties.put(name, group);
        for (String name : List.of("project.version", "pom.version", "version")) pom.properties.put(name, version);
        pom.properties.put("project.artifactId", c.artifact());
        if (parentElement != null) {
            pom.properties.put("project.parent.version", text(parentElement, "version"));
            pom.properties.put("parent.version", text(parentElement, "version"));
            pom.properties.put("project.parent.groupId", text(parentElement, "groupId"));
        }
        if (text(project, "packaging") != null) pom.packaging = interpolate(text(project, "packaging"), pom.properties);

        // What the POM manages: its own versions first, then the BOMs it imports, then its parent's
        Element management = child(project, "dependencyManagement");
        List<Dependency> imports = new ArrayList<>();
        if (management != null && child(management, "dependencies") != null) {
            for (Element e : children(child(management, "dependencies"), "dependency")) {
                Dependency d = dependency(e, pom.properties);
                if ("import".equals(d.scope)) imports.add(d);
                else pom.managed.putIfAbsent(d.key(), d);
            }
        }
        for (Dependency bom : imports) {
            pom(new Coordinates(bom.group, bom.artifact, bom.version, null)).managed.forEach(pom.managed::putIfAbsent);
        }
        if (parent != null) parent.managed.forEach(pom.managed::putIfAbsent);

        // What it needs: its parent's dependencies, then its own (its own win)
        Map<String, Dependency> dependencies = new LinkedHashMap<>();
        if (parent != null) parent.dependencies.forEach(d -> dependencies.put(d.key(), d));
        Element own = child(project, "dependencies");
        if (own != null) {
            for (Element e : children(own, "dependency")) {
                Dependency d = dependency(e, pom.properties);
                dependencies.put(d.key(), d);
            }
        }
        pom.dependencies.addAll(dependencies.values());

        Element distribution = child(project, "distributionManagement");
        Element relocation = distribution != null ? child(distribution, "relocation") : null;
        if (relocation != null) {
            pom.relocation = new Coordinates(
                    or(text(relocation, "groupId"), c.group()), or(text(relocation, "artifactId"), c.artifact()),
                    or(text(relocation, "version"), c.version()), null);
        }
        poms.put(key, pom);
        return pom;
    }

    private static Dependency dependency(Element e, Map<String, String> properties) {
        Set<String> exclusions = new HashSet<>();
        Element ex = child(e, "exclusions");
        if (ex != null) {
            for (Element x : children(ex, "exclusion")) {
                exclusions.add(interpolate(text(x, "groupId"), properties) + ":" + interpolate(text(x, "artifactId"), properties));
            }
        }
        return new Dependency(
                interpolate(text(e, "groupId"), properties),
                interpolate(text(e, "artifactId"), properties),
                interpolate(text(e, "version"), properties),
                interpolate(text(e, "scope"), properties),
                interpolate(text(e, "type"), properties),
                interpolate(text(e, "classifier"), properties),
                "true".equalsIgnoreCase(interpolate(text(e, "optional"), properties)),
                exclusions);
    }

    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^}]+)}");

    private static String interpolate(String value, Map<String, String> properties) {
        if (value == null) return null;
        String result = value;
        for (int round = 0; round < 10 && result.contains("${"); round++) {
            Matcher m = PROPERTY.matcher(result);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String replacement = properties.getOrDefault(m.group(1), m.group(0));
                m.appendReplacement(out, Matcher.quoteReplacement(replacement));
            }
            m.appendTail(out);
            if (out.toString().equals(result)) break;
            result = out.toString();
        }
        return result;
    }

    private static String or(String value, String otherwise) {
        return value != null ? value : otherwise;
    }

    private static Document xml(Path file) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            // A POM never needs a DOCTYPE or an external entity: refused, so a file cannot reach anything else
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(file.toFile());
        } catch (Exception e) {
            throw new IOException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    private static Element child(Element parent, String name) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && name.equals(e.getLocalName())) return e;
        }
        return null;
    }

    private static List<Element> children(Element parent) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) out.add(e);
        }
        return out;
    }

    private static List<Element> children(Element parent, String name) {
        return children(parent).stream().filter(e -> name.equals(e.getLocalName())).toList();
    }

    private static String text(Element parent, String name) {
        Element e = child(parent, name);
        return e != null ? e.getTextContent().trim() : null;
    }

    // ---------------------------------------------------------------
    // Files: fetched once, checked against the repository's SHA-1
    // ---------------------------------------------------------------

    private Path fetch(String file) throws IOException {
        Path target = cache.resolve(file);
        if (Files.isRegularFile(target)) return target;
        byte[] content = get(file);
        String published = new String(get(file + ".sha1"), java.nio.charset.StandardCharsets.US_ASCII).trim().split("\\s+")[0];
        String actual = sha1(content);
        if (!actual.equalsIgnoreCase(published)) {
            throw new IOException(repository.resolve(file) + " is not the file the repository published: its SHA-1 is "
                    + actual + ", the repository says " + published);
        }
        Files.createDirectories(target.getParent());
        Path part = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
        Files.write(part, content);
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return target;
    }

    private byte[] get(String file) throws IOException {
        URI uri = repository.resolve(file);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60))
                .header("User-Agent", "bbrun").GET().build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 404) {
                throw new IOException(uri + " does not exist: check the library's coordinates");
            }
            if (response.statusCode() != 200) {
                throw new IOException(uri + " answered " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while fetching " + uri, e);
        }
    }

    private static String sha1(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
