package org.bbrun.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The native executable cannot load a jar: a project that adds libraries runs on Java. The
 * executable then runs the same command with bbrun's own jars, which are installed beside it
 * ({@code lib/}), on the Java of {@code JAVA_HOME} or of the {@code PATH}, 21 or later. What it
 * prints, its input and its exit status are the command's.
 */
final class JavaHandover {

    static final int MINIMUM_JAVA = 21;

    private JavaHandover() {
    }

    static boolean inNativeExecutable() {
        return System.getProperty("org.graalvm.nativeimage.imagecode") != null;
    }

    static int run(String[] args) {
        Path lib = lib();
        if (lib == null) {
            System.err.println("✖ This project adds libraries (libraries in bbrun.yaml), which run on Java,"
                    + " and bbrun's own jars are not installed beside this executable (lib/): install bbrun again,"
                    + " or set BBRUN_HOME to the folder that holds lib/");
            return 1;
        }
        String java = java();
        if (java == null) {
            System.err.println("✖ This project adds libraries (libraries in bbrun.yaml), which run on Java "
                    + MINIMUM_JAVA + " or later, and none was found: install one (brew install openjdk), or set JAVA_HOME");
            return 1;
        }
        int version = majorVersion(java);
        if (version < MINIMUM_JAVA) {
            System.err.println("✖ This project adds libraries (libraries in bbrun.yaml), which run on Java "
                    + MINIMUM_JAVA + " or later, and " + java + " is Java " + (version > 0 ? version : "of an unknown version")
                    + ": install a newer one, or set JAVA_HOME to it");
            return 1;
        }
        List<String> command = new ArrayList<>();
        command.add(java);
        if (version >= 24) {
            // fastjson2 reads memory through sun.misc.Unsafe; allowed, so the run prints only what bbrun prints
            command.add("--sun-misc-unsafe-memory-access=allow");
        }
        command.add("-cp");
        command.add(lib + File.separator + "*");
        command.add("org.bbrun.cli.Main");
        command.addAll(List.of(args));
        try {
            return new ProcessBuilder(command).inheritIO().start().waitFor();
        } catch (IOException e) {
            System.err.println("✖ Cannot start " + java + ": " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    /** bbrun's jars: lib/ beside the executable, or one folder up (bin/bbrun), or under BBRUN_HOME. */
    private static Path lib() {
        List<Path> candidates = new ArrayList<>();
        String home = System.getenv("BBRUN_HOME");
        if (home != null && !home.isBlank()) candidates.add(Path.of(home, "lib"));
        ProcessHandle.current().info().command().ifPresent(command -> {
            try {
                Path executable = Path.of(command).toRealPath();
                candidates.add(executable.resolveSibling("lib"));
                if (executable.getParent() != null && executable.getParent().getParent() != null) {
                    candidates.add(executable.getParent().resolveSibling("lib"));
                }
            } catch (IOException ignored) {
                // not a file we can follow
            }
        });
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                try (Stream<Path> files = Files.list(candidate)) {
                    if (files.anyMatch(f -> f.getFileName().toString().startsWith("bbrun-cli"))) return candidate;
                } catch (IOException ignored) {
                    // the next one
                }
            }
        }
        return null;
    }

    private static String java() {
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isBlank()) {
            Path java = Path.of(javaHome, "bin", "java");
            if (Files.isExecutable(java)) return java.toString();
        }
        String path = System.getenv("PATH");
        if (path == null) return null;
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            Path java = Path.of(dir, "java");
            if (Files.isExecutable(java)) return java.toString();
        }
        return null;
    }

    private static final Pattern VERSION = Pattern.compile("version \"(1\\.)?(\\d+)");

    /** The major version {@code java -version} says, or 0. */
    static int majorVersion(String java) {
        try {
            Process process = new ProcessBuilder(java, "-version").redirectErrorStream(true).start();
            String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            process.waitFor();
            Matcher m = VERSION.matcher(said);
            return m.find() ? Integer.parseInt(m.group(2)) : 0;
        } catch (IOException | NumberFormatException e) {
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }
}
