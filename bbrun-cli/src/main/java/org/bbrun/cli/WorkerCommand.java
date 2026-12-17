package org.bbrun.cli;

import org.bbrun.IntegrationEngine;
import org.bbrun.config.BBRunConfig;
import org.bbrun.config.ConfigLoader;
import org.bbrun.config.ConfigurationException;
import org.bbrun.worker.Worker;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * {@code bbrun worker <address> --pool <pool>}: runs the jobs of one srun pool on this
 * machine. It asks srun for each run that is due, runs the run's script against the
 * resources of this folder's {@code bbrun.yaml}, sends the script's log and says how it
 * ended. Every call goes out to srun; nothing listens.
 *
 * <p>The scripts come from srun, written by whoever may change the project's jobs, so they
 * see nothing of this machine but the resources: no file and no environment variable,
 * unless {@code --allow-files} and {@code --allow-env} open some.
 *
 * <p>With {@code --kfig <address>} a call that names resources by their keys in kfig gets them
 * built from what kfig holds: the worker reads the key there with its own API key, and the
 * secrets of the service from the environment variables named after them. Scripts still read
 * no variable; a database read this way is read-only.
 *
 * <p>A run that brings no script is a task, named by its payload. The worker knows two:
 * {@code query}, one read of one resource answered with numbers only, and {@code describe},
 * which says what the worker is. It answers by name the queries its {@code bbrun.yaml} keeps
 * ({@code queries:}), and with {@code --kfig} those that name a key of kfig. With
 * {@code --no-scripts} it answers tasks and refuses every script.
 *
 * <p>The API key comes from a file only its owner can read ({@code --key-file}) or from the
 * environment variable {@code BBRUN_WORKER_KEY}; never from the command line, where a
 * process list shows it.
 */
@Command(name = "worker", description = "Run the jobs of one srun pool here: take each run that is due, run its script with this folder's bbrun.yaml, send its log and how it ended")
public class WorkerCommand implements Callable<Integer> {

    static final String KEY_VARIABLE = "BBRUN_WORKER_KEY";

    @Parameters(index = "0", paramLabel = "<address>", description = "srun's API address for the project's environment, e.g. https://00042.srun.dev/<project>/<environment>/api (00042 is your organization's number)")
    String address;

    @Option(names = { "--pool" }, required = true, description = "The pool whose runs this worker takes: the one its jobs name")
    String pool;

    @Option(names = { "--zone" }, description = "The project zone this worker runs in: it also takes the runs of jobs that name that zone")
    String zone;

    @Option(names = { "--name" }, description = "This instance's name, as srun shows it (default: the host name)")
    String name;

    @Option(names = { "--slots" }, defaultValue = "2", description = "How many runs it runs at a time, 1 to 64 (default: 2)")
    int slots;

    @Option(names = { "--key-file" }, description = "The file that holds the API key, readable by its owner only (default: the environment variable " + KEY_VARIABLE + ")")
    Path keyFile;

    @Option(names = { "-c", "--config" }, description = "Configuration file path (default: bbrun.yaml in the current folder)")
    Path configPath;

    @Option(names = { "-e", "--env" }, description = "Active environment name: the resources scripts reach")
    String environment;

    @Option(names = { "--kfig" }, paramLabel = "<address>", description = "kfig's API address for the project's environment, e.g. https://00042.kfig.dev/<project>/<environment>/api (00042 is your organization's number). A call that names resources by their keys in kfig gets them from there, a database read-only, and a query that names a key of kfig is answered from it (default: the worker takes nothing from kfig)")
    String kfig;

    @Option(names = { "--no-scripts" }, description = "Run no script: the worker answers tasks only, the queries its bbrun.yaml keeps (queries) and, with --kfig, those that name a key of kfig (default: it runs the scripts of its runs)")
    boolean noScripts;

    @Option(names = { "--allow-files" }, paramLabel = "<folder>", description = "Scripts read files in this folder and below (default: scripts read no files)")
    Path allowFiles;

    @Option(names = { "--allow-env" }, paramLabel = "<NAME>", split = ",", description = "Environment variables scripts read with env(), by name (default: none)")
    List<String> allowEnv = List.of();

    @Option(names = { "--check" }, description = "Read the settings and the configuration, say what the worker would run with, and stop")
    boolean check;

    @Option(names = { "--no-color" }, description = "Accepted for consistency; this command prints no colours")
    boolean noColor;

    @Override
    public Integer call() {
        Path resolved = Main.findConfig(configPath);
        if (configPath != null && resolved == null) return refused("No such configuration file: " + configPath);
        BBRunConfig cfg;
        try {
            cfg = ConfigLoader.loadOrDefaults(resolved);
        } catch (ConfigurationException e) {
            return refused(e.getMessage());
        }
        Integer handedOver = Main.withLibraries(cfg);
        if (handedOver != null) return handedOver;

        Worker worker;
        String resources;
        String queries;
        try {
            String key = key(keyFile, System.getenv());
            Map<String, String> variables = variables(allowEnv, key, System.getenv());
            Path folder = folder(allowFiles, keyFile, resolved);

            IntegrationEngine.Builder engine = resolved != null
                    ? IntegrationEngine.fromConfig(resolved).environment(environment)
                    : IntegrationEngine.create();
            engine = folder != null ? engine.files(folder) : engine.noFiles();
            IntegrationEngine scripts = engine.env(variables).build();
            var chosen = scripts.getConfig().getEnvironment(null);
            resources = resolved == null ? "no bbrun.yaml here: scripts reach no resource"
                    : "resources of " + resolved.toAbsolutePath().normalize() + " (" + chosen.name() + "): "
                    + (chosen.resources().isEmpty() ? "none" : String.join(", ", chosen.resources().keySet().stream().sorted().toList()));

            Worker.Builder builder = Worker.at(address).key(key).pool(pool).zone(zone).name(name).slots(slots)
                    .version("bbrun/" + Main.VERSION).scripts(scripts).kfig(kfig);
            worker = (noScripts ? builder.noScripts() : builder).build();
            queries = worker.queries().isEmpty() ? null
                    : "queries of " + resolved.toAbsolutePath().normalize() + " (" + chosen.name() + "): " + String.join(", ", worker.queries());
        } catch (IllegalArgumentException | ConfigurationException e) {
            return refused(e.getMessage());
        }

        say(worker, "bbrun " + Main.VERSION + ": " + worker);
        say(worker, resolved != null ? resources
                : noScripts ? "no bbrun.yaml here: no resource and no query of this machine's own"
                : worker.kfig() != null ? "no bbrun.yaml here: scripts reach no resource of this machine's own" : resources);
        if (worker.kfig() != null) {
            say(worker, "resources of kfig at " + worker.kfig() + " for the runs that name them; a database of kfig is only read");
        }
        if (queries != null) say(worker, queries);
        say(worker, noScripts ? "no scripts (--no-scripts): this worker answers tasks only (queries)"
                : "scripts read " + (allowFiles != null ? "files under " + allowFiles.toAbsolutePath().normalize() : "no files")
                + " and " + (allowEnv.isEmpty() ? "no environment variables" : "the environment variables " + String.join(", ", allowEnv)));
        if (check) return 0;

        Runtime.getRuntime().addShutdownHook(new Thread(worker::stop, "stop"));
        try {
            worker.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    private static int refused(String why) {
        System.err.println("✖ " + why);
        return 2;
    }

    private static void say(Worker worker, String line) {
        System.out.println(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + " [" + worker.name() + "] " + line);
    }

    /** The API key: the key file's one line, else the environment variable. */
    static String key(Path keyFile, Map<String, String> environment) {
        if (keyFile == null) {
            String key = environment.get(KEY_VARIABLE);
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("Give the worker its API key: --key-file <file>, or the environment variable "
                        + KEY_VARIABLE + ". It is a key of the project with the grant JOBS_WORK");
            }
            return key.strip();
        }
        if (!Files.isRegularFile(keyFile)) throw new IllegalArgumentException("No such key file: " + keyFile);
        refuseWhenOthersCanRead(keyFile);
        try {
            String key = Files.readString(keyFile).strip();
            if (key.isEmpty()) throw new IllegalArgumentException(keyFile + " is empty: it holds the API key, and nothing else");
            return key;
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read " + keyFile + ": " + e.getMessage());
        }
    }

    /** What {@code env()} answers in a script: the variables named, and never one that holds the key. */
    static Map<String, String> variables(List<String> names, String key, Map<String, String> environment) {
        Map<String, String> allowed = new LinkedHashMap<>();
        for (String raw : names) {
            String name = raw.strip();
            if (name.isEmpty()) continue;
            String value = environment.get(name);
            if (name.equals(KEY_VARIABLE) || (value != null && value.contains(key))) {
                throw new IllegalArgumentException("--allow-env " + name + " would let a script read the worker's API key");
            }
            if (value != null) allowed.put(name, value);
        }
        return allowed;
    }

    /** The folder scripts read files from, or null for none: never one that holds the key or the configuration. */
    static Path folder(Path allowFiles, Path keyFile, Path config) {
        if (allowFiles == null) return null;
        if (!Files.isDirectory(allowFiles)) throw new IllegalArgumentException("--allow-files: no such folder: " + allowFiles);
        Path folder = real(allowFiles);
        if (keyFile != null && real(keyFile).startsWith(folder)) {
            throw new IllegalArgumentException("--allow-files " + allowFiles + " holds the key file: scripts would read the worker's API key");
        }
        if (config != null && real(config).startsWith(folder)) {
            throw new IllegalArgumentException("--allow-files " + allowFiles + " holds " + config.getFileName()
                    + ": scripts would read the resources' credentials. Give scripts a folder of their own");
        }
        return folder;
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** The file holds a secret: on a system that knows owners, only the owner may read it. */
    static void refuseWhenOthersCanRead(Path file) {
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (view == null) return;     // not a POSIX file system: nothing to read the mode from
        Set<PosixFilePermission> mode;
        try {
            mode = view.readAttributes().permissions();
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read the mode of " + file + ": " + e.getMessage());
        }
        for (PosixFilePermission open : List.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
                PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE)) {
            if (mode.contains(open)) {
                throw new IllegalArgumentException(file + " holds the API key and others than its owner can read or write it: chmod 600 " + file);
            }
        }
    }
}
