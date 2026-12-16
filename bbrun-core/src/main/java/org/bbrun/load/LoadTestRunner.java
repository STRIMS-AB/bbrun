package org.bbrun.load;

import org.bbrun.BBRun;
import org.bbrun.interpreter.Call;
import org.bbrun.interpreter.ExecutionResult;
import org.bbrun.interpreter.ScriptOutput;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs a BBRun script as a load test, on one {@link BBRun.Session}: every run shares the
 * resources' connections, as a client's program does, with variables and credentials of its own.
 * A setup script ({@link LoadTestConfig#setup()}) runs once before; what it leaves is what every
 * run starts from, and its cleanups run once at the end.
 *
 * <p>Two ways to load: {@link #run()}, {@code users} virtual threads each running the script over
 * and over, for a number of iterations, a duration or both; and {@link #runRates()}, runs started
 * at fixed rates, step after step, until a step is more than the system takes.
 *
 * <p>Progress can be observed live via {@link #snapshot()} while either runs (a reporter thread
 * polls it).
 */
public class LoadTestRunner {

    private static final int RECENT_WINDOW = 1000;
    private static final long WORKER_GRACE_MS = 3_600_000L;
    /** How long a step waits for the runs still out once it has sent its last one. */
    private static final long STEP_GRACE_MS = 30_000L;

    private final BBRun engine;
    private final LoadTestConfig config;

    private final ConcurrentLinkedQueue<LoadSample> samples = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<LoadSample> recent = new ArrayDeque<>();

    private final AtomicLong globalIterations = new AtomicLong();
    private final LongAdder succeeded = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder totalRequests = new LongAdder();
    private final LongAdder latencySumMs = new LongAdder();
    private final ConcurrentLinkedQueue<Call> calls = new ConcurrentLinkedQueue<>();

    private volatile long startNanos = System.nanoTime();
    private volatile boolean stop;
    private volatile int currentRate;
    private volatile boolean loading;
    private volatile boolean warming;
    private volatile Runnable beforeTearDown = () -> { };
    private final List<StepReport> stepsSoFar = new java.util.concurrent.CopyOnWriteArrayList<>();

    public LoadTestRunner(BBRun engine, LoadTestConfig config) {
        this.engine = engine;
        this.config = config;
    }

    /** Thrown when a script does not parse or the setup fails: the load test does not start. */
    public static final class NotStarted extends RuntimeException {
        public NotStarted(String message) {
            super(message);
        }
    }

    /**
     * Runs the load test with users to completion and returns the aggregated report.
     * Blocks until every worker has finished.
     */
    public LoadTestReport run() {
        try (BBRun.Session session = engine.session()) {
            BBRun.Setup setup = setUp(session);
            try {
                loading = true;
                return users(session, setup == null ? null : setup.start());
            } finally {
                loading = false;
                beforeTearDown.run();
                tearDown(setup);
            }
        }
    }

    /** Runs the load test by rate, step after step, and returns each step's numbers. */
    public RateTestReport runRates() {
        try (BBRun.Session session = engine.session()) {
            BBRun.Setup setup = setUp(session);
            try {
                loading = true;
                return rates(session, setup == null ? null : setup.start());
            } finally {
                loading = false;
                beforeTearDown.run();
                tearDown(setup);
            }
        }
    }

    /** Stops the test: no new run starts (Ctrl-C); the setup's cleanups still run. */
    public void stop() {
        stop = true;
    }

    /** True while runs are sent: not during the setup, nor its cleanup. */
    public boolean loading() {
        return loading;
    }

    /** Runs once the last run ended, before the setup's cleanups: a reporter ends its live panel. */
    public void beforeTearDown(Runnable hook) {
        this.beforeTearDown = hook != null ? hook : () -> { };
    }

    /** The steps that ended so far, for a reporter on another thread. */
    public List<StepReport> stepsSoFar() {
        return List.copyOf(stepsSoFar);
    }

    /** The rate of the step running now, 0 outside a load test by rate. */
    public int currentRate() {
        return currentRate;
    }

    private BBRun.Setup setUp(BBRun.Session session) {
        // Both scripts parse before the setup makes anything
        for (java.nio.file.Path script : config.setup() == null ? List.of(config.script()) : List.of(config.setup(), config.script())) {
            try {
                session.parse(script);
            } catch (RuntimeException e) {
                throw new NotStarted(script.getFileName() + " does not parse: " + e.getMessage());
            }
        }
        if (config.setup() == null) return null;
        // What the setup prints and how it ended; its calls only with their failure
        ScriptOutput shown = (level, message) -> {
            if (!"CALL".equals(level)) System.out.println(message);
        };
        BBRun.Setup setup = session.setUp(config.setup(), shown);
        if (!setup.result().isSuccess()) {
            String cleanup = setup.tearDown();
            throw new NotStarted("The setup " + config.setup().getFileName() + " failed: " + setup.result().errorMessage()
                    + (cleanup != null ? "; " + cleanup : ""));
        }
        return setup;
    }

    private static void tearDown(BBRun.Setup setup) {
        if (setup == null) return;
        String failure = setup.tearDown();
        if (failure != null) System.err.println("The setup's cleanup failed: " + failure);
    }

    private void reset() {
        samples.clear();
        calls.clear();
        synchronized (recent) {
            recent.clear();
        }
        globalIterations.set(0);
        succeeded.reset();
        failed.reset();
        totalRequests.reset();
        latencySumMs.reset();
        startNanos = System.nanoTime();
    }

    // ---------------------------------------------------------------- users

    private LoadTestReport users(BBRun.Session session, BBRun.Start start) {
        reset();
        stop = false;
        long deadlineNanos = config.duration() != null
                ? startNanos + config.duration().toNanos()
                : Long.MAX_VALUE;

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < config.users(); i++) {
                final int index = i;
                pool.submit(() -> worker(session, start, index, deadlineNanos));
            }
            pool.shutdown();
            long grace = (config.duration() != null
                    ? config.duration().toMillis()
                    : 0) + WORKER_GRACE_MS;
            try {
                if (!pool.awaitTermination(grace, TimeUnit.MILLISECONDS)) {
                    pool.shutdownNow();
                }
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
        List<LoadSample> all = new ArrayList<>(samples);
        all.sort(Comparator.comparingLong(LoadSample::epochMillis));
        return LoadTestReport.fromSamples(elapsedMs, config.users(), all, CallStats.of(new ArrayList<>(calls)));
    }

    private void worker(BBRun.Session session, BBRun.Start start, int index, long deadlineNanos) {
        if (config.rampUp() != null && config.rampUp().toNanos() > 0) {
            long lead = config.rampUp().toNanos() * index / config.users();
            sleepNanos(lead);
        }

        while (!stop && System.nanoTime() < deadlineNanos) {
            long target = config.iterations();
            if (target > 0 && globalIterations.incrementAndGet() > target) {
                break;
            }
            long begin = System.nanoTime();
            LoadSample sample = runOnce(session, start, begin, calls);
            samples.add(sample);
            record(sample);
        }
    }

    // ---------------------------------------------------------------- rates

    private RateTestReport rates(BBRun.Session session, BBRun.Start start) {
        stop = false;
        stepsSoFar.clear();
        List<StepReport> steps = new ArrayList<>();
        String limit = null;
        int held = 0;
        int previous = 0;
        for (int rate : config.rates()) {
            if (stop) break;
            StepReport step = step(session, start, previous, rate);
            previous = rate;
            steps.add(step);
            stepsSoFar.add(step);
            if (stop) break;
            limit = limit(step, config);
            if (limit != null) break;
            held = rate;
        }
        currentRate = 0;
        warming = false;
        return new RateTestReport(steps, held, limit, stop);
    }

    /** True while a step warms up: its rate climbs from the step before's and nothing is counted. */
    public boolean warming() {
        return warming;
    }

    /**
     * One step: first the warm-up, the rate climbing from {@code from} to {@code rate}, not counted
     * (a client's connections and its compiled code grow with the rate, as a program's would; a
     * step that started cold would time the handshakes), then {@code step} at {@code rate}, counted.
     */
    private StepReport step(BBRun.Session session, BBRun.Start start, int from, int rate) {
        reset();
        currentRate = rate;
        long warmNanos = config.warmUp().toNanos();
        long stepNanos = config.step().toNanos();
        warming = warmNanos > 0;
        AtomicInteger inFlight = new AtomicInteger();
        long skipped = 0;
        ConcurrentLinkedQueue<LoadSample> stepSamples = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Call> stepCalls = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Call> uncounted = new ConcurrentLinkedQueue<>();
        long begin = System.nanoTime();
        long measuredFrom = begin + warmNanos;
        long end = measuredFrom + stepNanos;
        long startedAt = System.currentTimeMillis() + warmNanos / 1_000_000;

        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        long sentNanos = stepNanos;
        try {
            long warmRuns = 0;
            long measuredRuns = 0;
            long next = warming ? begin + warmDue(0, from, rate, warmNanos) : begin;
            boolean counting = !warming;
            if (counting) reset();
            while (next < end && !stop) {
                long now = System.nanoTime();
                if (now < next) {
                    LockSupport.parkNanos(next - now);
                    continue;
                }
                if (!counting && next >= measuredFrom) {
                    counting = true;
                    warming = false;
                    reset();
                    startedAt = System.currentTimeMillis();
                    next = measuredFrom;
                    if (System.nanoTime() < next) continue;
                }
                final boolean counted = counting;
                // Behind (a pause of this machine): every run that was due leaves now, on its own due time
                if (inFlight.get() >= config.maxInFlight()) {
                    if (counted) skipped++;
                } else {
                    inFlight.incrementAndGet();
                    long due = next;
                    pool.submit(() -> {
                        try {
                            LoadSample sample = runOnce(session, start, due, counted ? stepCalls : uncounted);
                            if (counted) stepSamples.add(sample);
                            record(sample);
                        } finally {
                            inFlight.decrementAndGet();
                        }
                    });
                    if (!counted) uncounted.clear();
                }
                next = counted ? measuredFrom + (long) (++measuredRuns * 1e9 / rate) : begin + warmDue(++warmRuns, from, rate, warmNanos);
            }
            sentNanos = Math.max(0, Math.min(System.nanoTime(), end) - measuredFrom);
        } finally {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(STEP_GRACE_MS, TimeUnit.MILLISECONDS)) pool.shutdownNow();
            } catch (InterruptedException e) {
                pool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        long endedAt = Math.min(System.currentTimeMillis(), startedAt + sentNanos / 1_000_000);

        List<LoadSample> done = new ArrayList<>(stepSamples);
        long[] ms = done.stream().mapToLong(LoadSample::latencyMs).sorted().toArray();
        long failedRuns = done.stream().filter(s -> !s.success()).count();
        long requests = done.stream().mapToLong(LoadSample::requests).sum();
        Map<String, Long> reasons = new ConcurrentHashMap<>();
        for (LoadSample s : done) if (!s.success()) reasons.merge(s.error() == null ? "failed" : s.error(), 1L, Long::sum);
        Map<String, Long> errors = new LinkedHashMap<>();
        reasons.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(5)
                .forEach(e -> errors.put(e.getKey(), e.getValue()));
        // A step stopped early (Ctrl-C) counts the time it sent for
        double seconds = Math.max(1, sentNanos) / 1e9;
        return new StepReport(rate, startedAt, endedAt, done.size(), failedRuns, skipped, done.size() / seconds,
                LoadTestReport.percentile(ms, 50), LoadTestReport.percentile(ms, 95), LoadTestReport.percentile(ms, 99),
                ms.length == 0 ? 0 : ms[ms.length - 1], requests, CallStats.of(new ArrayList<>(stepCalls)), errors);
    }

    /**
     * When the {@code k}-th run of a warm-up is due, in nanoseconds from its start: the rate climbs
     * in a straight line from {@code from} to {@code rate}, so the runs sent by time t are
     * {@code from·t + (rate − from)·t²/2W}; solved for t.
     */
    static long warmDue(long k, int from, int rate, long warmNanos) {
        double w = warmNanos / 1e9;
        double slope = (rate - from) / w;
        double n = k + 0.5;
        double t = slope > 1e-9 ? (-from + Math.sqrt((double) from * from + 2 * slope * n)) / slope : n / Math.max(1, from);
        return (long) (Math.min(t, w) * 1e9);
    }

    /** Why the step is more than the system takes, or null when it held. */
    public static String limit(StepReport s, LoadTestConfig config) {
        long attempted = s.runs() + s.skipped();
        if (s.runs() > 0 && s.failedPercent() > config.maxFailedPercent()) {
            return String.format(java.util.Locale.ROOT, "%.1f %% of the runs failed at %d/s", s.failedPercent(), s.rate());
        }
        if (s.p99Ms() > config.maxP99().toMillis()) {
            return String.format(java.util.Locale.ROOT, "p99 %.0f ms passed %d ms at %d/s", s.p99Ms(), config.maxP99().toMillis(), s.rate());
        }
        if (attempted > 0 && s.skipped() > attempted * 0.01) {
            return "the client could not keep up at " + s.rate() + "/s: " + s.skipped() + " runs not started, "
                    + config.maxInFlight() + " already out";
        }
        if (s.perSecond() < s.rate() * 0.9) {
            return String.format(java.util.Locale.ROOT, "only %.0f of %d runs a second ended", s.perSecond(), s.rate());
        }
        return null;
    }

    // ---------------------------------------------------------------- one run

    /** One run of the script, timed from {@code dueNanos}; its calls go to {@code into}. */
    private LoadSample runOnce(BBRun.Session session, BBRun.Start start, long dueNanos, ConcurrentLinkedQueue<Call> into) {
        try {
            ExecutionResult result = session.execute(config.script(), ScriptOutput.NONE, start);
            long latency = (System.nanoTime() - dueNanos) / 1_000_000;
            into.addAll(result.calls());
            return new LoadSample(System.currentTimeMillis(), latency, result.isSuccess(),
                    result.requestCount(), result.isSuccess() ? null : result.errorMessage());
        } catch (Exception e) {
            long latency = (System.nanoTime() - dueNanos) / 1_000_000;
            return new LoadSample(System.currentTimeMillis(), latency, false, 0,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    /**
     * Rolling snapshot of the run (or the current step) so far, safe to call from another thread
     * while {@link #run()} or {@link #runRates()} is executing.
     */
    public LiveStats snapshot() {
        long total = succeeded.sum() + failed.sum();

        List<Long> latencies = new ArrayList<>();
        synchronized (recent) {
            for (LoadSample s : recent) {
                latencies.add(s.latencyMs());
            }
        }
        latencies.sort(null);

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
        return new LiveStats(
                elapsedMs,
                total,
                succeeded.sum(),
                failed.sum(),
                totalRequests.sum(),
                total == 0 ? 0 : (latencySumMs.sum() / (double) total),
                percentile(latencies, 50),
                percentile(latencies, 95),
                percentile(latencies, 99));
    }

    private void record(LoadSample sample) {
        synchronized (recent) {
            recent.addLast(sample);
            while (recent.size() > RECENT_WINDOW) {
                recent.removeFirst();
            }
        }
        if (sample.success()) {
            succeeded.increment();
        } else {
            failed.increment();
        }
        totalRequests.add(sample.requests());
        latencySumMs.add(sample.latencyMs());
    }

    private static void sleepNanos(long nanos) {
        long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) {
            long remaining = end - System.nanoTime();
            if (remaining <= 0) break;
            try {
                Thread.sleep(TimeUnit.NANOSECONDS.toMillis(Math.max(1, remaining)), (int) (remaining % 1_000_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static double percentile(List<Long> latencies, double p) {
        if (latencies.isEmpty()) return 0;
        double index = (p / 100.0) * (latencies.size() - 1);
        int lower = (int) Math.floor(index);
        int upper = (int) Math.ceil(index);
        if (lower == upper) return latencies.get(lower);
        double frac = index - lower;
        return latencies.get(lower) + frac * (latencies.get(upper) - latencies.get(lower));
    }
}
