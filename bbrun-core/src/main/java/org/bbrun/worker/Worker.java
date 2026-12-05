package org.bbrun.worker;

import org.bbrun.IntegrationEngine;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A worker: it runs the jobs of one pool of <a href="https://srun.dev">srun</a> here, on
 * this machine, with the resources this machine reaches. srun says when a job runs; the
 * worker asks it for the next run that is due, runs it, sends its log and says how it
 * ended. Every call goes out, to srun, over HTTPS: nothing listens, so a worker runs
 * inside a network srun cannot reach.
 *
 * <p>A job of kind {@code bbrun} brings a script: the worker runs it with the engine it was
 * given ({@link Builder#scripts}), the run's payload as the script's {@code request}. A job
 * of kind {@code task} brings only a payload: Java does the work ({@link Builder#task}), or,
 * for a worker given no task of its own, one of the two tasks every worker knows.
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
 * <p>A call (Kombi's, or one of srun's {@code POST /calls}) may name resources by their keys
 * in kfig, the suite's configuration service. A worker told kfig's address
 * ({@link Builder#kfig}) reads them there for that call; without it such a call fails, and
 * says so. A resource the engine already has by that name stays the engine's.
 *
 * <p>The two tasks a worker knows itself are named by the payload's {@code task}.
 * {@code {"task": "query", "query": {…}}} asks one read of one resource, answered with a
 * report of numbers and nothing else: every column of a select's one row, or the status of
 * a get and the values it names, each a {@code number} or an {@code age}. A query lives
 * where its resource's configuration lives. One written in the payload names a key of kfig,
 * and only a worker told kfig's address answers it. The engine's configuration file may
 * keep queries of its own ({@code queries:}), on the resources of that file: the worker
 * answers one when a task asks for it by name. {@code {"task": "describe"}} answers what
 * the worker is: its version, whether it reads kfig, and the queries it keeps, by name and
 * kind. A worker told to run no script ({@link Builder#noScripts}) answers tasks and
 * refuses every script.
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
    private final String kfig;
    private final Api srun;
    private final Queries queries;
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
        this.kfig = b.kfigAddress;
        this.srun = new Api(b.address, b.key);
        KfigResources resources = b.kfigAddress == null ? null : new KfigResources(b.kfigAddress, b.key,
                b.secrets != null ? KfigResources.Secrets.of(b.secrets) : KfigResources.Secrets.ofEnvironment(System::getenv));
        this.queries = new Queries(b.kept, b.engine, resources, System::currentTimeMillis);
        this.task = new RunTask(srun, new Runs.Where(b.project, b.environment, b.pool, b.zone, b.name), b.engine, b.task,
                resources, queries, b.noScripts, b.version, b.timing, () -> stopNow, say);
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

    /**
     * kfig's API address, where this worker reads the resources a call names; null for a
     * worker that takes nothing from kfig.
     */
    public String kfig() {
        return kfig;
    }

    /**
     * The names of the queries this worker keeps: those of its engine's configuration, which a
     * task asks for by name. Empty for a worker that keeps none.
     */
    public List<String> queries() {
        return queries.names();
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
     * Stops the worker: no more runs are taken, and srun is told so; the work running gets 30
     * seconds to finish, then it is interrupted and its runs end {@code failed}. Returns when
     * the slots have ended.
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
            leave();
            long until = System.currentTimeMillis() + DRAIN_MILLIS;
            while (!busy.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(200);
            stopNow = true;
            for (Thread slot : slotThreads) slot.join(Duration.ofSeconds(15));
        } catch (InterruptedException ignored) {
            // stop at once
            stopNow = true;
        }
    }

    /**
     * Tells srun that this instance stops. Its asks for work are still open there, for as long
     * as srun would have held them: without a word srun hands the next run to one of them, and
     * nobody reads it. An srun that does not answer, or does not know the call, is left alone:
     * it finds out by itself, a little later.
     */
    private void leave() throws InterruptedException {
        try {
            srun.delete("/workers/" + name, Duration.ofSeconds(5));
        } catch (IOException | RuntimeException e) {
            // it stops all the same
        }
    }

    /** One slot: take the next run, run it, again. */
    private void slot() {
        Map<String, Object> ask = Runs.object("worker", name, "pool", pool, "version", version, "waitSeconds", WAIT_SECONDS);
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
                List<Object> taken = next.ok() ? next.list() : null;
                if (taken != null && taken.isEmpty()) {
                    backoff = FIRST_BACKOFF;
                    continue;
                }
                Map<String, Object> run = taken != null ? Runs.asObject(taken.getFirst()) : null;
                String id = run != null ? Runs.string(run, "id") : null;
                if (id == null) {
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
                    String job = Runs.string(run, "job");
                    String of = job != null ? job : Runs.string(run, "jobName");
                    say.accept(id + " of " + of + ": started");
                    String how = task.run(run);
                    say.accept(id + " of " + of + ": " + how);
                } catch (RuntimeException e) {
                    say.accept(id + ": " + e);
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
        private String kfig;
        private String kfigAddress;
        private Function<String, String> secrets;
        private boolean noScripts;
        private Map<String, Query> kept = Map.of();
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

        /**
         * What the worker says it is, shown beside its name in srun and answered by the task
         * {@code describe} (default: {@code bbrun}).
         */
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

        /**
         * The worker runs no script: a run that brings one is refused, with words that say so,
         * and the worker answers tasks only: the queries its engine's configuration keeps and,
         * told kfig's address, those that name a key of kfig. The engine given with
         * {@link #scripts} then only says what that configuration is: its resources and its
         * queries. As {@code --no-scripts}.
         */
        public Builder noScripts() {
            this.noScripts = true;
            return this;
        }

        /**
         * What does the work of jobs of kind {@code task}, in Java: it gets every run that
         * brings no script, with its payload as it is. A worker given none answers the two
         * tasks it knows itself, {@code query} and {@code describe}, and refuses any other.
         */
        public Builder task(Task task) {
            this.task = task;
            return this;
        }

        /**
         * kfig's API address for the worker's environment,
         * {@code https://kfig.dev/<project>/<environment>/api}: a call that names resources by
         * their keys in kfig ({@code {"db": "orders/db"}}) gets them built from what kfig
         * holds there, for that call, and a query that names a key of kfig is answered from
         * it. The worker's own key reads them, so its client must be
         * allowed the keys' scopes. A database read this way is read-only: nothing a script
         * writes to it is kept. Whoever may set values in kfig then decides, with whoever
         * writes the scripts, what this worker reaches. Without an address the worker takes
         * nothing from kfig.
         */
        public Builder kfig(String address) {
            this.kfig = address;
            return this;
        }

        /**
         * Where the secrets of kfig's services are read. kfig answers a secret by its name
         * only ({@code orders.db_password}); this gives its value, or null when there is none.
         * Default: the environment variable named after it, every character that is not a
         * letter or a digit an underscore, in upper case ({@code ORDERS_DB_PASSWORD}). Scripts
         * never read a secret themselves: {@code env()} answers what the engine was given,
         * nothing more. A service of kfig names its secrets and where they are sent, so give
         * the worker the secrets its services need and no others; the worker's own API key is
         * never given to a resource.
         */
        public Builder secrets(Function<String, String> secrets) {
            this.secrets = secrets;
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
            URI uri = address(address, "Not an address: ", "The address");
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
            kfigAddress = null;
            if (kfig != null && !kfig.isBlank()) {
                kfigAddress = kfig.strip().replaceAll("/+$", "");
                URI at = address(kfigAddress, "Not kfig's address: ", "kfig's address");
                if (at.getPath() == null || !at.getPath().endsWith("/api") || at.getQuery() != null || at.getFragment() != null) {
                    throw new IllegalArgumentException("kfig's address ends with /api, like https://kfig.dev/<project>/<environment>/api: "
                            + kfigAddress);
                }
                if (engine == null) {
                    throw new IllegalArgumentException("kfig gives scripts their resources and this worker runs no scripts: "
                            + "give it scripts, or leave kfig out");
                }
            }
            // The queries of the engine's configuration: one that is not right stops the worker here
            kept = Queries.kept(engine);
            return new Worker(this);
        }

        /** An address the API key may travel to: https, or http on this machine (for tests). */
        private static URI address(String address, String notOne, String whose) {
            URI uri;
            try {
                uri = URI.create(address);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(notOne + address);
            }
            if (uri.getHost() == null) throw new IllegalArgumentException(notOne + address);
            boolean local = uri.getHost().equals("localhost") || uri.getHost().equals("127.0.0.1");
            if (!"https".equals(uri.getScheme()) && !("http".equals(uri.getScheme()) && local)) {
                throw new IllegalArgumentException(whose + " must be https: the API key travels in every call");
            }
            return uri;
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
