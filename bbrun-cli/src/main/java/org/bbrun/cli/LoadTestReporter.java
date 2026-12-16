package org.bbrun.cli;

import org.bbrun.load.CallStats;
import org.bbrun.load.LiveStats;
import org.bbrun.load.LoadSample;
import org.bbrun.load.LoadTestConfig;
import org.bbrun.load.LoadTestReport;
import org.bbrun.load.RateTestReport;
import org.bbrun.load.StepReport;

import java.io.PrintStream;
import java.util.Locale;

/**
 * Renders the {@code bbrun load} command.  While a load test runs it paints a
 * live, in-place colored progress panel; when the run finishes it prints a
 * summary report.  In non-interactive terminals (pipes, CI) it degrades to a
 * single-line periodic update.
 */
public class LoadTestReporter {

    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String RED = "\u001B[31m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String CYAN = "\u001B[36m";
    private static final String DIM = "\u001B[2m";

    private static final int BAR_SEGMENTS = 22;
    private static final String BAR_FILL = "\u2588";
    private static final String BAR_EMPTY = "\u2591";

    private final PrintStream out;
    private final boolean color;
    private final boolean live;
    private final int width;

    private LoadTestConfig config;
    private int paintedLines;
    private boolean dirty;
    private int rate;
    private boolean warming;

    public LoadTestReporter(boolean colorEnabled, boolean live, int width) {
        this(System.out, colorEnabled, live, width);
    }

    public LoadTestReporter(PrintStream out, boolean colorEnabled, boolean live, int width) {
        this.out = out;
        this.color = colorEnabled;
        this.live = live;
        this.width = Math.max(40, width);
    }

    /**
     * Detects terminal capabilities without pulling in native helpers: an
     * interactive console plus a non-dumb TERM means we can repaint in place
     * and emit ANSI color; otherwise we fall back to periodic single-line
     * updates so piped output and CI stay clean.
     */
    public static LoadTestReporter forTerminal(boolean colorEnabled) {
        boolean tty = System.console() != null;
        String term = System.getenv("TERM");
        boolean ansi = tty && term != null && !"dumb".equalsIgnoreCase(term);
        int width = 80;
        String columns = System.getenv("COLUMNS");
        if (columns != null) {
            try {
                width = Integer.parseInt(columns.trim());
            } catch (NumberFormatException ignored) {
                // fall back to 80
            }
        }
        return new LoadTestReporter(colorEnabled && ansi, tty, width);
    }

    public void printHeader(LoadTestConfig cfg) {
        this.config = cfg;
        StringBuilder sb = new StringBuilder();
        sb.append(color(BOLD + CYAN, "\u26A1 BBRun Load Test")).append('\n');
        sb.append(color(DIM, "   Script: ")).append(cfg.script()).append('\n');
        if (cfg.byRate()) {
            sb.append(color(DIM, "   Rates:  ")).append(String.join(", ", cfg.rates().stream().map(String::valueOf).toList()))
                    .append(" runs/s");
            sb.append(color(DIM, "   Step: ")).append(formatDuration(cfg.step().toMillis()));
            if (!cfg.warmUp().isZero()) sb.append(color(DIM, " after ")).append(formatDuration(cfg.warmUp().toMillis())).append(" warming up");
            sb.append(color(DIM, "   Stops at: ")).append("p99 > ").append(cfg.maxP99().toMillis()).append(" ms or ")
                    .append(fmt(cfg.maxFailedPercent())).append(" % failed");
        } else {
            sb.append(color(DIM, "   Users:  ")).append(cfg.users());
        }
        if (cfg.setup() != null) {
            sb.append(color(DIM, "   Setup: ")).append(cfg.setup());
        }
        if (cfg.iterations() > 0) {
            sb.append(color(DIM, "   Iterations: ")).append(cfg.iterations());
        }
        if (cfg.duration() != null) {
            sb.append(color(DIM, "   Duration: ")).append(formatDuration(cfg.duration().toMillis()));
        }
        if (cfg.rampUp() != null && !cfg.rampUp().isZero()) {
            sb.append(color(DIM, "   Ramp-up: ")).append(formatDuration(cfg.rampUp().toMillis()));
        }
        if (cfg.environment() != null && !cfg.environment().isBlank()) {
            sb.append(color(DIM, "   Env: ")).append(cfg.environment());
        }
        if (cfg.configPath() != null) {
            sb.append(color(DIM, "   Config: ")).append(cfg.configPath());
        }
        sb.append('\n');
        out.println(sb);
    }

    /** The rate of the step being painted, in a load test by rate. */
    public void rate(int rate, boolean warming) {
        this.rate = rate;
        this.warming = warming;
    }

    /**
     * Repaints the live progress panel (in place on interactive terminals).
     */
    public void paint(LiveStats stats) {
        dirty = true;
        String[] lines = render(stats);
        if (live) {
            if (paintedLines > 0) {
                out.print("\u001B[" + paintedLines + "A");
            }
            for (String line : lines) {
                out.print("\r\u001B[2K");
                out.println(line);
            }
            paintedLines = lines.length;
        } else {
            out.print('\r');
            out.print("\u001B[2K");
            out.print(renderCompact(stats));
            paintedLines = 0;
        }
        out.flush();
    }

    /**
     * Clears the live panel so the terminal ends back on a clean line.
     */
    public void clear() {
        if (!dirty) return;
        dirty = false;
        if (!live || paintedLines == 0) {
            out.println();
            paintedLines = 0;
            out.flush();
            return;
        }
        out.print("\u001B[" + paintedLines + "A");
        for (int i = 0; i < paintedLines; i++) {
            out.print("\r\u001B[2K");
            if (i < paintedLines - 1) {
                out.print("\u001B[1B");
            }
        }
        out.println();
        paintedLines = 0;
        out.flush();
    }

    public void printSummary(LoadTestReport report) {
        double rate = report.successRate();
        out.println();
        if (rate >= 99.5) {
            out.println(color(BOLD + GREEN, "\u2714 GREEN \u2014 target met within SLA"));
        } else if (rate >= 95) {
            out.println(color(BOLD + YELLOW, "\u26A0 YELLOW \u2014 tolerable degradation (success \u2265 95%)"));
        } else {
            out.println(color(BOLD + RED, "\u2716 RED \u2014 critical failure (success < 95%)"));
        }
        out.println(color(DIM, "  " + report.total() + " iterations \u00B7 " + report.users()
                + " concurrent users \u00B7 " + formatDuration(report.elapsedMs())));

        out.println();
        out.println(color(BOLD + CYAN, "  Summary"));
        out.println(color(DIM, "    Iterations    ") + pad(report.total()) + color(DIM, "   (" + fmt(report.iterationsPerSec()) + " /s)"));
        out.println(color(DIM, "    Succeeded     ") + pad(report.succeeded()) + color(GREEN, "  \u2714 " + fmt(rate) + "%"));
        out.println(color(DIM, "    Failed        ") + pad(report.failed()) + color(report.failed() > 0 ? RED : DIM, "  \u2716 " + fmt(100 - rate) + "%"));
        out.println(color(DIM, "    Requests      ") + pad(report.totalRequests()) + color(DIM, "   (" + fmt(report.requestsPerSec()) + " /s)"));

        out.println();
        out.println(color(BOLD + CYAN, "  Latency (ms)"));
        out.println(color(DIM, "    avg  ") + paintLatency(report.avgLatencyMs()) + color(DIM, "  p50  ") + paintLatency(report.p50Ms())
                + color(DIM, "  p90  ") + paintLatency(report.p90Ms()));
        out.println(color(DIM, "    p95  ") + paintLatency(report.p95Ms()) + color(DIM, "  p99  ") + paintLatency(report.p99Ms())
                + color(DIM, "  max  ") + paintLatency(report.maxLatencyMs()));

        if (!report.calls().isEmpty()) {
            out.println();
            out.println(color(BOLD + CYAN, "  Calls (ms)") + color(DIM, "   each call on its own; an iteration's latency mixes them"));
            int shown = 0;
            widthFor(report.calls());
            for (CallStats c : report.calls()) {
                if (shown++ == 20) {
                    out.println(color(DIM, "    ... and " + (report.calls().size() - 20) + " more; --out writes them all"));
                    break;
                }
                printCall(c);
            }
        }

        if (report.failed() > 0) {
            out.println();
            out.println(color(BOLD + RED, "  Failures"));
            showFailures(report, 10);
        }
        out.println();
    }

    /** One line for a step that ended: held or not, how many runs a second ended, and their times. */
    public void printStep(StepReport s, boolean held) {
        String mark = held ? color(GREEN, "\u2714") : color(RED, "\u2716");
        out.println("  " + mark + " " + color(BOLD, String.format(Locale.ROOT, "%6d/s", s.rate()))
                + color(DIM, "  ended ") + String.format(Locale.ROOT, "%8.1f/s", s.perSecond())
                + color(DIM, "  p50 ") + paintLatency(s.p50Ms()) + color(DIM, "p95 ") + paintLatency(s.p95Ms())
                + color(DIM, "p99 ") + paintLatency(s.p99Ms()) + color(DIM, "max ") + paintLatency(s.maxMs())
                + (s.failed() > 0 ? color(RED, " \u2716 " + s.failed() + " failed") : "")
                + (s.skipped() > 0 ? color(YELLOW, " " + s.skipped() + " not started") : ""));
        out.flush();
    }

    public void printRateSummary(RateTestReport report) {
        out.println();
        StepReport held = report.heldStep();
        if (report.stopped()) {
            out.println(color(BOLD + YELLOW, "\u26A0 Stopped" + (report.steps().isEmpty() ? "" : " in the step of " + report.steps().getLast().rate() + "/s"))
                    + color(DIM, held != null ? "; held " + report.held() + " runs a second before" : ""));
        } else if (report.limit() == null) {
            out.println(color(BOLD + GREEN, "\u2714 Every step held: " + report.held() + " runs a second"));
        } else if (held != null) {
            out.println(color(BOLD + YELLOW, "\u26A0 Held " + report.held() + " runs a second") + color(DIM, "; then " + report.limit()));
        } else {
            out.println(color(BOLD + RED, "\u2716 Not even the first step held") + color(DIM, ": " + report.limit()));
        }
        StepReport shown = held != null ? held : (report.steps().isEmpty() ? null : report.steps().getLast());
        if (shown != null && !shown.calls().isEmpty()) {
            out.println();
            out.println(color(BOLD + CYAN, "  Calls at " + shown.rate() + "/s (ms)"));
            int n = 0;
            widthFor(shown.calls());
            for (CallStats c : shown.calls()) {
                if (n++ == 20) {
                    out.println(color(DIM, "    ... and " + (shown.calls().size() - 20) + " more; --out writes them all"));
                    break;
                }
                printCall(c);
            }
        }
        StepReport last = report.steps().isEmpty() ? null : report.steps().getLast();
        if (last != null && !last.errors().isEmpty()) {
            out.println();
            out.println(color(BOLD + RED, "  Failures at " + last.rate() + "/s"));
            last.errors().entrySet().stream().sorted(java.util.Map.Entry.<String, Long>comparingByValue().reversed())
                    .forEach(e -> {
                        String err = e.getKey();
                        if (err.length() > width - 16) err = err.substring(0, Math.max(0, width - 19)) + "...";
                        out.println(color(RED, "    \u2716 ") + pad(e.getValue()) + "  " + err);
                    });
        }
        out.println();
    }

    private static final int NAME_WIDTH = 72;

    private static String callName(CallStats c) {
        return c.resource() + " " + c.operation() + (c.path() == null ? "" : " " + c.path());
    }

    /** As wide as the longest name of {@code calls}, 72 at most, so that names are rarely cut. */
    private int nameWidth;

    private void widthFor(java.util.List<CallStats> calls) {
        nameWidth = Math.min(NAME_WIDTH, Math.max(20, calls.stream().mapToInt(c -> callName(c).length()).max().orElse(20)));
    }

    private void printCall(CallStats c) {
        String name = callName(c);
        int w = nameWidth > 0 ? nameWidth : 44;
        if (name.length() > w) name = name.substring(0, w - 1) + "\u2026";
        out.println("    " + String.format(Locale.ROOT, "%-" + w + "s", name) + color(DIM, " n ") + pad(c.n())
                + (c.failed() > 0 ? color(RED, "  \u2716 " + c.failed()) : "")
                + color(DIM, "  p50 ") + paintLatency(c.p50Ms()) + color(DIM, "p95 ") + paintLatency(c.p95Ms())
                + color(DIM, "p99 ") + paintLatency(c.p99Ms()) + color(DIM, "max ") + paintLatency(c.maxMs()));
    }

    /** A load test by rate as the JSON object {@code --out} writes: each step, what held, and why it stopped. */
    static java.util.Map<String, Object> rateJson(RateTestReport r, LoadTestConfig config) {
        java.util.Map<String, Object> run = new java.util.LinkedHashMap<>();
        run.put("script", config.script() == null ? null : config.script().getFileName().toString());
        run.put("rates", config.rates());
        run.put("stepMs", config.step().toMillis());
        run.put("warmUpMs", config.warmUp().toMillis());
        run.put("maxP99Ms", config.maxP99().toMillis());
        run.put("maxFailedPercent", config.maxFailedPercent());
        run.put("finishedAt", java.time.Instant.now().toString());
        run.put("held", r.held());
        run.put("limit", r.limit());
        run.put("stopped", r.stopped());
        java.util.List<Object> steps = new java.util.ArrayList<>();
        for (StepReport s : r.steps()) {
            java.util.Map<String, Object> step = new java.util.LinkedHashMap<>();
            step.put("rate", s.rate());
            step.put("startedAt", s.startedAt());
            step.put("endedAt", s.endedAt());
            step.put("runs", s.runs());
            step.put("failed", s.failed());
            step.put("skipped", s.skipped());
            step.put("perSecond", s.perSecond());
            step.put("requests", s.requests());
            java.util.Map<String, Object> latency = new java.util.LinkedHashMap<>();
            latency.put("p50", s.p50Ms());
            latency.put("p95", s.p95Ms());
            latency.put("p99", s.p99Ms());
            latency.put("max", s.maxMs());
            step.put("runMs", latency);
            step.put("calls", callsJson(s.calls()));
            step.put("errors", new java.util.LinkedHashMap<>(s.errors()));
            steps.add(step);
        }
        run.put("steps", steps);
        return run;
    }

    private static java.util.List<Object> callsJson(java.util.List<CallStats> list) {
        java.util.List<Object> calls = new java.util.ArrayList<>();
        for (CallStats c : list) {
            java.util.Map<String, Object> call = new java.util.LinkedHashMap<>();
            call.put("resource", c.resource());
            call.put("operation", c.operation());
            call.put("path", c.path());
            call.put("n", c.n());
            call.put("failed", c.failed());
            call.put("avg", c.avgMs());
            call.put("p50", c.p50Ms());
            call.put("p90", c.p90Ms());
            call.put("p95", c.p95Ms());
            call.put("p99", c.p99Ms());
            call.put("max", c.maxMs());
            calls.add(call);
        }
        return calls;
    }

    /**
     * The run as the JSON object {@code --out} writes, to compare one run with another: the
     * summary, the latency of iterations, and each call. Written field by field (a native
     * build cannot read records).
     */
    static java.util.Map<String, Object> reportJson(LoadTestReport r, LoadTestConfig config) {
        java.util.Map<String, Object> run = new java.util.LinkedHashMap<>();
        run.put("script", config.script() == null ? null : config.script().getFileName().toString());
        run.put("users", r.users());
        run.put("iterations", config.iterations());
        run.put("duration", config.duration() == null ? null : config.duration().toMillis());
        run.put("finishedAt", java.time.Instant.now().toString());
        run.put("elapsedMs", r.elapsedMs());
        run.put("total", r.total());
        run.put("succeeded", r.succeeded());
        run.put("failed", r.failed());
        run.put("requests", r.totalRequests());
        run.put("iterationsPerSec", r.iterationsPerSec());
        run.put("requestsPerSec", r.requestsPerSec());
        java.util.Map<String, Object> latency = new java.util.LinkedHashMap<>();
        latency.put("avg", r.avgLatencyMs());
        latency.put("p50", r.p50Ms());
        latency.put("p90", r.p90Ms());
        latency.put("p95", r.p95Ms());
        latency.put("p99", r.p99Ms());
        latency.put("max", r.maxLatencyMs());
        run.put("iterationMs", latency);
        run.put("calls", callsJson(r.calls()));
        return run;
    }

    private String[] render(LiveStats s) {
        String title = color(BOLD + CYAN, "\u26A1 BBRun Load Test") + color(DIM, "   " + targetText(s));
        String bar = color(progressColor(s), progressBar(s) + " " + fmt(s.successRate()) + "% success");
        String counts = color(GREEN, "\u2714 " + pad(s.succeeded())) + "  "
                + color(s.failed() > 0 ? RED : DIM, "\u2716 " + pad(s.failed()))
                + color(DIM, "   " + fmt(s.iterationsPerSec()) + " iter/s \u00B7 " + fmt(s.requestsPerSec()) + " req/s");
        String latency = color(DIM, "Latency  ") + dimLatency("avg", s.avgLatencyMs())
                + dimLatency("p50", s.p50Ms()) + dimLatency("p95", s.p95Ms()) + dimLatency("p99", s.p99Ms());
        return new String[]{title, bar, counts, latency};
    }

    private String renderCompact(LiveStats s) {
        StringBuilder sb = new StringBuilder();
        sb.append(color(DIM, "[t=")).append(formatDuration(s.elapsedMs())).append("] ");
        sb.append(color(DIM, targetText(s))).append(" \u00B7 ");
        sb.append(color(progressColor(s), progressPct(s) + " \u2714" + s.succeeded() + " \u2716" + s.failed()));
        sb.append(color(DIM, " \u00B7 ")).append(fmt(s.iterationsPerSec())).append(" iter/s");
        sb.append(color(DIM, " \u00B7 avg ")).append(fmt(s.avgLatencyMs())).append("ms");
        sb.append(color(DIM, " \u00B7 p95 ")).append(fmt(s.p95Ms())).append("ms   ");
        return sb.toString();
    }

    private String targetText(LiveStats s) {
        StringBuilder sb = new StringBuilder();
        if (config != null && config.byRate()) {
            if (warming) return "step " + rate + "/s \u00B7 warming up, not counted";
            return "step " + rate + "/s \u00B7 " + formatDuration(Math.min(s.elapsedMs(), config.step().toMillis()))
                    + " of " + formatDuration(config.step().toMillis());
        }
        sb.append("elapsed ").append(formatDuration(s.elapsedMs()));
        if (config != null && config.iterations() > 0) {
            sb.append(" \u00B7 iterations ").append(s.total()).append("/").append(config.iterations());
        }
        if (config != null && config.duration() != null) {
            sb.append(" \u00B7 total ").append(formatDuration(config.duration().toMillis()));
        }
        return sb.toString();
    }

    private double progress(LiveStats s) {
        if (config != null && config.byRate()) {
            return Math.min(1.0, s.elapsedMs() / (double) config.step().toMillis());
        }
        if (config != null && config.iterations() > 0) {
            return Math.min(1.0, s.total() / (double) config.iterations());
        }
        if (config != null && config.duration() != null) {
            return Math.min(1.0, s.elapsedMs() / (double) config.duration().toMillis());
        }
        return 1.0;
    }

    private String progressPct(LiveStats s) {
        return String.format(Locale.ROOT, "%4.1f%%", progress(s) * 100);
    }

    private String progressBar(LiveStats s) {
        int filled = (int) Math.round(progress(s) * BAR_SEGMENTS);
        return BAR_FILL.repeat(filled) + BAR_EMPTY.repeat(BAR_SEGMENTS - filled);
    }

    private String progressColor(LiveStats s) {
        if (s.successRate() >= 99) return GREEN;
        if (s.successRate() >= 95) return YELLOW;
        return RED;
    }

    private String dimLatency(String label, double ms) {
        return color(DIM, "  " + label + " ") + color(latencyColor(ms), fmt(ms) + "ms");
    }

    private String paintLatency(double ms) {
        return color(latencyColor(ms), fmt(ms) + "ms ");
    }

    private String latencyColor(double ms) {
        if (ms < 200) return GREEN;
        if (ms < 1000) return YELLOW;
        return RED;
    }

    private void showFailures(LoadTestReport report, int max) {
        long shown = 0;
        for (LoadSample sample : report.samples()) {
            if (sample.success() || shown >= max) continue;
            String err = sample.error() != null ? sample.error() : "unknown error";
            if (err.length() > width - 12) err = err.substring(0, Math.max(0, width - 15)) + "...";
            out.println(color(RED, "    \u2716 ") + sample.latencyMs() + "ms  " + err);
            shown++;
        }
        if (report.failed() - shown > 0) {
            out.println(color(DIM, "    ... and " + (report.failed() - shown) + " more failure(s)"));
        }
    }

    private static String formatDuration(long ms) {
        if (ms < 1000) return ms + "ms";
        if (ms < 60_000) return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
        long m = ms / 60_000;
        long s = (ms % 60_000) / 1000;
        return m + "m" + s + "s";
    }

    private String color(String code, String text) {
        return color ? code + text + RESET : text;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static String pad(long value) {
        return String.format(Locale.ROOT, "%6d", value);
    }
}