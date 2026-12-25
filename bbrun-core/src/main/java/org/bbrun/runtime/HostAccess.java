package org.bbrun.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.LongConsumer;

/**
 * What a script may have of the machine it runs on: the memory it takes, the values {@code env()} answers and the
 * files that {@code file}, {@code readText}, {@code readJson}, {@code readCsv} and
 * {@code include} read. {@link #OPEN} is the CLI's: the process environment and any path.
 * A host that runs scripts it did not write narrows it
 * ({@code IntegrationEngine.Builder.env}, {@code files}, {@code noFiles}, {@code memory}).
 */
public final class HostAccess {

    /** The process environment and every file the process can read. */
    public static final HostAccess OPEN = new HostAccess(null, true, null, 0, null);

    /** What {@code env()} answers; null: the process environment. */
    private final Map<String, String> env;
    private final boolean files;
    /** The folder files are read from, and below; null: anywhere. */
    private final Path folder;
    /** The bytes one script holds at most; 0: no limit. */
    private final long memory;
    /** Told what a script may hold; may be null. */
    private final LongConsumer held;

    private HostAccess(Map<String, String> env, boolean files, Path folder, long memory, LongConsumer held) {
        this.memory = memory;
        this.held = held;
        this.env = env;
        this.files = files;
        this.folder = folder;
    }

    /** {@code env(name)} answers from {@code values} only; an empty map leaves it nothing to answer. */
    public HostAccess withEnv(Map<String, String> values) {
        return new HostAccess(Map.copyOf(values), files, folder, memory, held);
    }

    /** Files are read from {@code folder} and below, and relative paths start there. */
    public HostAccess withFiles(Path folder) {
        return new HostAccess(env, true, folder.toAbsolutePath().normalize(), memory, held);
    }

    /** No file is read. */
    public HostAccess withoutFiles() {
        return new HostAccess(env, false, null, memory, held);
    }

    /** A script holds at most {@code bytes}; {@code held} is told what it may hold, or null. */
    public HostAccess withMemory(long bytes, LongConsumer held) {
        if (bytes <= 0) throw new IllegalArgumentException("memory is a number of bytes above 0, not " + bytes);
        return new HostAccess(env, files, folder, bytes, held);
    }

    /** The bytes one script holds at most; 0: no limit. */
    public long memory() {
        return memory;
    }

    /** Told what a script may hold; null: nobody asks. */
    public LongConsumer held() {
        return held;
    }

    /** The value of {@code name}, or null. */
    public String env(String name) {
        return env != null ? env.get(name) : System.getenv(name);
    }

    /** Where relative paths start when no script file says otherwise; null: the working directory. */
    public Path folder() {
        return folder;
    }

    /**
     * The file {@code path} names for {@code what} (a function's name, or {@code include}),
     * relative to {@code from}. Refused when files are off, or when it is outside the folder:
     * by its path, or by where a link in it leads.
     */
    public Path file(Path from, String path, String what) {
        if (!files) {
            throw new RuntimeException(what + ": scripts read no files here");
        }
        Path file = from.resolve(path).normalize();
        if (folder == null) {
            return file;
        }
        if (!file.toAbsolutePath().startsWith(folder) || !inside(file)) {
            throw new RuntimeException(what + ": " + path + " is outside the folder scripts read files from here");
        }
        return file;
    }

    /** False when the file exists and its real place (links followed) is not under the folder's. */
    private boolean inside(Path file) {
        if (!Files.exists(file)) {
            return true;
        }
        try {
            return file.toRealPath().startsWith(folder.toRealPath());
        } catch (IOException e) {
            return false;
        }
    }
}
