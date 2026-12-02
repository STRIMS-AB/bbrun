package org.bbrun.worker;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.bbrun.IntegrationEngine;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * A worker: it runs the jobs of one pool of <a href="https://srun.dev">srun</a> here, on
 * this machine, with the resources this machine reaches. srun says when a job runs; the
 * worker asks it for the next run that is due, runs it, sends its log and says how it
 * ended. Every call goes out, to srun, over HTTPS: nothing listens, so a worker runs
 * inside a network srun cannot reach.
 *
 * <p>A job of kind {@code bbrun} brings a script: the worker runs it with the engine it was
 * given ({@link Builder#scripts}), the run's payload as the script's {@code request}. A job
 * of kind {@code task} brings only a payload: Java does the work ({@link Builder#task}).
 *
 * <pre>{@code
 * IntegrationEngine engine = IntegrationEngine.fromConfig(Path.of("bbrun.yaml"))
 *         .environment("production")
 *         .noFiles().env(Map.of())            // scripts come from srun: they see no file, no variable
 *         .build();
 * Worker worker = Worker.at("https://srun.dev/acme/prd/api")
 *         .key(key)                           // an API key with the grant JOBS_WORK
 *         .pool("dc1")
 *         .scripts(engine)
 *         .build();
 * Runtime.getRuntime().addShutdownHook(new Thread(worker::stop));
 * worker.run();                               // until stop()
 * }</pre>
 *
 * <p>Each of its slots takes one run at a time. A run that is cancelled in srun, or runs
 * past its timeout, is interrupted. {@link #stop} takes no more runs, gives the running
 * ones 30 seconds to finish, then interrupts them: their runs end {@code failed}.
 */
public final class Worker {

    private static final int WAIT_SECONDS = 20;
    private static final long FIRST_BACKOFF = 1_000;
    private static final long MAX_BACKOFF = 30_000;
    private static final long DRAIN_MILLIS = 30_000;       // how long a stopping worker lets running work finish

    private final String address;
    private final String pool;
    private final String zone;
    private final String name;
    private final int slots;
    private final String version;
    private final Api srun;
    private final RunTask task;
    private final Consumer<String> say;
    private final Set<Thread> busy = ConcurrentHashMap.newKeySet();      // the slots running work
    private final List<Thread> threads = new ArrayList<>();
    private boolean started;
    private volatile boolean stopping;        // take no more runs
    private volatile boolean stopNow;         // interrupt the work still running

    private Worker(Builder b) {
        this.address = b.address;
        this.pool = b.pool;
        this.zone = b.zone;
        this.name = b.name;
        this.slots = b.slots;
        this.version = b.version;
        this.say = b.log != null ? b.log
                : line -> System.out.println(Instant.now().truncatedTo(ChronoUnit.SECONDS) + " [" + b.name + "] " + line);
        this.srun = new Api(b.address, b.key);
        this.task = new RunTask(srun, new Runs.Where(b.project, b.environment, b.pool, b.zone, b.name), b.engine, b.task,
                b.timing, () -> stopNow, say);
    }

    /**
     * A worker of the srun at {@code address}: the API address of one environment of a
     * project, {@code https://srun.dev/<project>/<environment>/api}, as srun's dashboard shows it.
     */
    public static Builder at(String address) {
        return new Builder(address);
    }

    /** The instance's name, as srun shows it. */
    public String name() {
        return name;
    }

    /** What it does, in a line; never the key. */
    @Override
    public String toString() {
        return "runs of pool " + pool + (zone != null ? " in zone " + zone : "") + " at " + address + ", " + slots + " at a time";
    }

    /** Takes runs and runs them until {@link #stop}: the calling thread waits here. */
    public void run() throws InterruptedException {
        synchronized (threads) {
            if (started) throw new IllegalStateException("This worker runs already");
            started = true;
            for (int i = 0; i < slots; i++) threads.add(Thread.ofVirtual().name("slot-" + (i + 1)).start(this::slot));
        }
        for (Thread slot : threads) slot.join();
    }

    /**
     * Stops the worker: no more runs are taken; the work running gets 30 seconds to finish,
     * then it is interrupted and its runs end {@code failed}. Returns when the slots have ended.
     */
    public void stop() {
        stopping = true;
        List<Thread> slotThreads;
        synchronized (threads) {
            slotThreads = List.copyOf(threads);
        }
        if (slotThreads.isEmpty()) return;
        say.accept("stopping: " + busy.size() + " running");
        try {
            // a slot waiting for a run stops at once; one running work is left to finish
            for (Thread slot : slotThreads) if (!busy.contains(slot)) slot.interrupt();
            long until = System.currentTimeMillis() + DRAIN_MILLIS;
            while (!busy.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(200);
            stopNow = true;
            for (Thread slot : slotThreads) slot.join(Duration.ofSeconds(15));
        } catch (InterruptedException ignored) {
            // stop at once
            stopNow = true;
        }
    }

    /** One slot: take the next run, run it, again. */
    private void slot() {
        JSONObject ask = JSONObject.of("worker", name, "pool", pool, "version", version, "waitSeconds", WAIT_SECONDS);
        if (zone != null) ask.put("zone", zone);
        long backoff = FIRST_BACKOFF;
        while (!stopping) {
            try {
                Api.Answer next;
                try {
                    next = srun.post("/runs/next", ask, Duration.ofSeconds(WAIT_SECONDS + 15));
                } catch (IOException e) {
                    say.accept("srun does not answer (" + e + "); asking again in " + backoff / 1000 + " s");
                    Thread.sleep(backoff);
                    backoff = Math.min(backoff * 2, MAX_BACKOFF);
                    continue;
                }
                // [the run] it took, or [] when none came due while it waited
                JSONArray taken = next.ok() ? next.list() : null;
                if (taken != null && taken.isEmpty()) {
                    backoff = FIRST_BACKOFF;
                    continue;
                }
                JSONObject run = taken != null ? taken.getJSONObject(0) : null;
                if (run == null || run.getString("id") == null) {
                    // a refused key, a pool or zone srun does not allow, srun in trouble: not in a tight loop
                    say.accept("srun gave no run (" + next.message() + "); asking again in " + backoff / 1000 + " s");
                    Thread.sleep(backoff);
                    backoff = Math.min(backoff * 2, MAX_BACKOFF);
                    continue;
                }
                backoff = FIRST_BACKOFF;
                busy.add(Thread.currentThread());
                try {
                    // a job's run names its job; a call of Kombi's what it answers ("GET /accounts/{id} of payments/ledger")
                    String of = run.getString("job") != null ? run.getString("job") : run.getString("jobName");
                    say.accept(run.getString("id") + " of " + of + ": started");
                    String how = task.run(run);
                    say.accept(run.getString("id") + " of " + of + ": " + how);
                } catch (RuntimeException e) {
                    say.accept(run.getString("id") + ": " + e);
                } finally {
                    busy.remove(Thread.currentThread());
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** What a worker is told. {@link #key} and {@link #pool} are required, and {@link #scripts} or {@link #task}. */
    public static final class Builder {
        private final String given;
        private String address;
        private String project;
        private String environment;
        private String key;
        private String pool;
        private String zone;
        private String name;
        private int slots = 2;
        private String version;
        private IntegrationEngine engine;
        private Task task;
        private Consumer<String> log;
        RunTask.Timing timing = RunTask.Timing.DEFAULT;

        private Builder(String address) {
            this.given = address;
        }

        /**
         * The API key the worker calls with: a key of one client of the project, with the
         * grant {@code JOBS_WORK}. It is sent to srun and nowhere else.
         */
        public Builder key(String key) {
            this.key = key;
            return this;
        }

        /** The pool whose runs this worker takes: the one its jobs name. */
        public Builder pool(String pool) {
            this.pool = pool;
            return this;
        }

        /** The project zone this worker runs in: it also takes the runs of jobs that name that zone. */
        public Builder zone(String zone) {
            this.zone = zone;
            return this;
        }

        /** This instance's name, as srun shows it (default: the machine's host name). */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /** How many runs it runs at a time: 1 to 64 (default 2). */
        public Builder slots(int slots) {
            this.slots = slots;
            return this;
        }

        /** What the worker says it is, shown beside its name in srun (default: {@code bbrun}). */
        public Builder version(String version) {
            this.version = version;
            return this;
        }

        /**
         * The engine that runs the scripts of {@code bbrun} jobs, with the resources it knows.
         * The scripts are written in srun, by whoever may change the project's jobs: build the
         * engine with what they may see of this machine ({@code noFiles()} or {@code files(folder)},
         * {@code env(values)}).
         */
        public Builder scripts(IntegrationEngine engine) {
            this.engine = engine;
            return this;
        }

        /** What does the work of jobs of kind {@code task}, in Java. */
        public Builder task(Task task) {
            this.task = task;
            return this;
        }

        /** Where the worker's own lines go, one call a line (default: standard output, with the time and the name). */
        public Builder log(Consumer<String> log) {
            this.log = log;
            return this;
        }

        /** Refuses what cannot work, with a message that says what to change. */
        public Worker build() {
            if (given == null || given.isBlank()) {
                throw new IllegalArgumentException("A worker needs srun's address, like https://srun.dev/<project>/<environment>/api");
            }
            address = given.strip().replaceAll("/+$", "");
            URI uri;
            try {
                uri = URI.create(address);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Not an address: " + address);
            }
            if (uri.getHost() == null) throw new IllegalArgumentException("Not an address: " + address);
            boolean local = uri.getHost().equals("localhost") || uri.getHost().equals("127.0.0.1");
            if (!"https".equals(uri.getScheme()) && !("http".equals(uri.getScheme()) && local)) {
                throw new IllegalArgumentException("The address must be https: the API key travels in every call");
            }
            // …/<project>/<environment>/api: what the context of a run says
            String[] path = uri.getPath() == null ? new String[0] : uri.getPath().replaceAll("^/+", "").split("/");
            if (path.length >= 3 && path[path.length - 1].equals("api")) {
                project = path[path.length - 3];
                environment = path[path.length - 2];
            }
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("A worker needs its API key: a key of the project with the grant JOBS_WORK");
            }
            if (key.chars().anyMatch(c -> c <= ' ' || c > '~')) {
                throw new IllegalArgumentException("The API key holds a space or a character no key has");
            }
            if (pool == null || pool.isBlank()) throw new IllegalArgumentException("A worker needs its pool: the one its jobs name");
            if (!pool.matches("[a-z0-9][a-z0-9_-]{0,39}")) {
                throw new IllegalArgumentException("A pool holds lowercase letters, digits, '_' and '-': " + pool);
            }
            if (pool.equals("internal")) {
                throw new IllegalArgumentException("The pool internal is srun's own: name a pool of yours");
            }
            if (zone != null && zone.isBlank()) zone = null;
            if (zone != null && zone.length() > 64) throw new IllegalArgumentException("A zone holds at most 64 characters");
            if (name == null || name.isBlank()) {
                name = hostName().replaceAll("[^A-Za-z0-9_.:@-]", "-");
                if (name.length() > 96) name = name.substring(0, 96);
            }
            if (!name.matches("[A-Za-z0-9_.:@-]{1,96}")) {
                throw new IllegalArgumentException("A worker's name is 1 to 96 letters, digits or _ . : @ -, not " + name);
            }
            if (slots < 1 || slots > 64) throw new IllegalArgumentException("slots is 1 to 64, not " + slots);
            if (version == null || version.isBlank()) version = "bbrun";
            if (version.length() > 64) version = version.substring(0, 64);
            if (engine == null && task == null) {
                throw new IllegalArgumentException("A worker runs scripts (scripts) or tasks (task): give it one");
            }
            return new Worker(this);
        }

        private static String hostName() {
            try {
                return InetAddress.getLocalHost().getHostName();
            } catch (IOException e) {
                return "worker-" + ProcessHandle.current().pid();
            }
        }
    }
}
