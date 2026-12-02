package org.bbrun.worker;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The lines a script wrote that srun does not have yet.
 *
 * <p>The script's thread adds lines; the run's reporter takes them a batch at a time
 * ({@link #next}), sends the batch and, once srun has it, removes it ({@link #sent}). A batch
 * that was not sent stays, and comes again with the next call.
 *
 * <p>A batch fits one log call of srun: at most 500 lines, each cut to 4,000 characters,
 * and small enough for srun's request limit. When srun cannot be reached for long, only the
 * latest {@value #MAX_WAITING} lines are kept (srun itself keeps the 5,000 latest of a run)
 * and the next batch starts by saying how many were dropped.
 */
final class LogBuffer {

    static final int MAX_LINES = 500;
    static final int MAX_MESSAGE = 4_000;
    static final int MAX_BATCH_BYTES = 256 * 1024;      // srun takes a body of 1 MiB; JSON escaping may grow a message
    static final int MAX_WAITING = 5_000;

    /** A line as srun takes it. */
    record Line(String level, String message, long at) {}

    /** Lines to send in one call; {@code from}, {@code until} and {@code dropped} are for {@link #sent}. */
    record Batch(List<Line> lines, long from, long until, long dropped) {
        boolean isEmpty() {
            return lines.isEmpty();
        }
    }

    private final ArrayDeque<Line> waiting = new ArrayDeque<>();
    private long first;          // the number of the first waiting line, counted from the run's first line
    private long dropped;        // lines dropped that no batch reported yet

    /** A line of the log of a script or a task, as bbrun gives it. */
    void add(String bbrunLevel, String message) {
        add(Lines.of(bbrunLevel, message, System.currentTimeMillis()));
    }

    synchronized void add(Line line) {
        if (line.message() == null || line.message().isEmpty()) return;      // srun drops a line without message
        String message = line.message().length() > MAX_MESSAGE ? line.message().substring(0, MAX_MESSAGE) : line.message();
        waiting.addLast(new Line(line.level(), message, line.at()));
        while (waiting.size() > MAX_WAITING) {
            waiting.removeFirst();
            first++;
            dropped++;
        }
    }

    synchronized boolean isEmpty() {
        return waiting.isEmpty();
    }

    /** The next batch, oldest lines first. The lines stay here until {@link #sent}. */
    synchronized Batch next() {
        List<Line> lines = new ArrayList<>();
        long reported = dropped;
        if (reported > 0) {
            long at = waiting.isEmpty() ? System.currentTimeMillis() : waiting.peekFirst().at();
            lines.add(new Line("WARN", reported + " earlier lines were dropped: srun was not reached for too long", at));
        }
        int bytes = 0;
        long until = first;
        for (Line line : waiting) {
            int size = line.message().getBytes(StandardCharsets.UTF_8).length + 64;
            if (lines.size() >= MAX_LINES || (until > first && bytes + size > MAX_BATCH_BYTES)) break;
            lines.add(line);
            bytes += size;
            until++;
        }
        return new Batch(lines, first, until, reported);
    }

    /** srun has the batch: its lines leave. */
    synchronized void sent(Batch batch) {
        // lines of the batch that were dropped while it travelled arrived after all
        long arrived = Math.max(0, Math.min(first, batch.until()) - batch.from());
        dropped -= Math.min(dropped, arrived + batch.dropped());
        while (first < batch.until() && !waiting.isEmpty()) {
            waiting.removeFirst();
            first++;
        }
    }
}
