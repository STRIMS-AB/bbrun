package org.bbrun.interpreter;

import org.bbrun.runtime.BinaryBody;
import org.bbrun.runtime.RequestBody;
import org.bbrun.runtime.RequestHeaders;
import org.bbrun.runtime.ResponseObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * The memory one run of a script takes, when its host sets a limit
 * ({@code IntegrationEngine.Builder.memory}).
 *
 * <p>What a script is about to make is counted before it is made ({@link #reserve}). When what was
 * counted since the last time is as much as the script held then, everything it still holds is
 * measured anew: what a loop made and dropped does not count, and measuring costs a small part of
 * the work that made the values. The script fails when it holds more than the limit.
 *
 * <p>A value may stand in another many times, so a few lines make one that takes little memory and
 * would never end when written ({@code l = [l, l]}, sixty times). Whatever writes a value out, or
 * copies it, asks {@link #written} first, which refuses one that holds more than the limit that way.
 * Comparing two such values takes no memory, only time: it stops when the script is stopped.
 *
 * <p>The sizes are those of a 64-bit JVM without compressed references, rounded up: a character
 * counts for two bytes.
 */
final class ScriptMemory {

    /** A script fails with this: its words are the script author's. */
    static final class Exceeded extends RuntimeException {
        Exceeded(String message) {
            super(message);
        }
    }

    /** Memory taken by something being made, which no value of the script holds yet. */
    private record Reserved(long bytes) {}

    /** What is held is not measured again before this much was made. */
    private static final long STEP = 1 << 20;
    /** Deeper values are refused, as the JSON writer does. */
    private static final int MAX_DEPTH = 512;
    /** A text counts once however often it is held, from this length: shorter ones are not worth finding. */
    private static final int SHARED_TEXT = 256;

    private static final int REFERENCE = 8;
    static final int NUMBER = 24;

    private final long most;
    /** Told what the script may hold until it is measured again; may refuse by throwing. */
    private final LongConsumer held;
    private final Supplier<List<Object>> roots;

    /** The values of the expressions that are being evaluated: held, though no variable has them yet. */
    private final ArrayList<Object> pending = new ArrayList<>();
    /** What is held until the script ends and no root shows: the texts of its steps and calls. */
    private long kept;
    /** What was held when last measured, and what was made since. */
    private long live;
    private long made;
    private long next = STEP;
    private int line;

    ScriptMemory(long most, LongConsumer held, Supplier<List<Object>> roots) {
        this.most = most;
        this.held = held;
        this.roots = roots;
    }

    // ---- sizes ----

    static long text(long characters) {
        return 56 + 2 * characters;
    }

    static long list(long items) {
        return items == 0 ? 40 : 136 + 12 * items;
    }

    static long object(long fields) {
        return fields == 0 ? 80 : 224 + 80 * fields;
    }

    // ---- the values being evaluated ----

    int mark() {
        return pending.size();
    }

    /** Drops what was held since {@code mark}. */
    void release(int mark) {
        for (int i = pending.size() - 1; i >= mark; i--) pending.remove(i);
    }

    void hold(Object value) {
        if (value != null && !(value instanceof Number) && !(value instanceof Boolean)) pending.add(value);
    }

    void at(int line) {
        this.line = line;
    }

    // ---- counting ----

    /** Before {@code bytes} are taken, for as long as the expression being evaluated goes on. */
    void reserve(long bytes) {
        count(bytes);
        if (bytes >= SHARED_TEXT) pending.add(new Reserved(bytes));
    }

    /** Before {@code bytes} are taken that a variable of the script, or a value in one, will hold. */
    void count(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("A size below 0: " + bytes);
        made += bytes;
        if (made <= next) return;
        live = measure() + bytes;
        made = 0;
        if (live > most) throw exceeded();
        // As much again before the next time, but never far past the limit
        next = Math.max(Math.min(Math.max(live, STEP), most - live), Math.max(1, most / 16));
        if (held != null) held.accept(live + next);
    }

    /** Before {@code bytes} are taken that are held until the script ends. */
    void keep(long bytes) {
        kept += bytes;
        count(bytes);
    }

    Exceeded exceeded() {
        return new Exceeded("Out of memory at line " + line + ": a script holds at most " + size(most));
    }

    private static String size(long bytes) {
        return bytes >= 1 << 20 && bytes % (1 << 20) == 0 ? (bytes >> 20) + " MiB" : bytes / 1024 + " KiB";
    }

    /** Everything the script holds: its roots, and what is being evaluated. */
    private long measure() {
        List<Object> from = roots.get();
        from.addAll(pending);
        return kept + REFERENCE * (long) pending.size() + sizeOf(from, Long.MAX_VALUE);
    }

    /** Before the script holds {@code value}, which came from outside it: a call's answer. */
    void arrived(Object value) {
        if (value == null) return;
        long bytes = sizeOf(List.of(value), most);
        if (bytes > most) throw exceeded();
        count(bytes);
    }

    /** The bytes that values take, each counted once; stops soon after {@code enough}. */
    private static long sizeOf(Collection<?> values, long enough) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> left = new ArrayDeque<>();
        long bytes = 0;
        for (Object value : values) {
            bytes += sizeOf(value, seen, left);
            while (!left.isEmpty() && bytes <= enough) {
                Object container = left.pop();
                if (container instanceof Map<?, ?> map) {
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        bytes += sizeOf(e.getKey(), seen, left) + sizeOf(e.getValue(), seen, left);
                    }
                } else {
                    for (Object item : (Iterable<?>) container) bytes += sizeOf(item, seen, left);
                }
            }
            if (bytes > enough) break;
        }
        return bytes;
    }

    /** What {@code value} takes itself; what it holds is put in {@code left}. */
    private static long sizeOf(Object value, Set<Object> seen, Deque<Object> left) {
        return switch (value) {
            case null -> 0;
            case Boolean b -> 0;
            case String s -> s.length() < SHARED_TEXT || seen.add(s) ? text(s.length()) : 0;
            case BigDecimal d -> 40 + 64 + d.unscaledValue().bitLength() / 8;
            case BigInteger i -> 64 + i.bitLength() / 8;
            case Number n -> NUMBER;
            case Reserved r -> r.bytes();
            case Map<?, ?> map -> {
                if (!seen.add(map)) yield 0;
                left.push(map);
                yield object(map.size());
            }
            case Collection<?> items -> {
                if (!seen.add(items)) yield 0;
                left.push(items);
                yield list(items.size());
            }
            case BinaryBody b -> 64 + (seen.add(b.bytes()) ? b.bytes().length : 0) + sizeOf(b.contentType(), seen, left);
            case RequestBody b -> 64 + sizeOf(b.content(), seen, left) + sizeOf(b.contentType(), seen, left);
            case RequestHeaders h -> 64 + sizeOf(h.values(), seen, left);
            case ResponseObject r -> {
                if (!seen.add(r)) yield 0;
                long bytes = 64 + sizeOf(r.headers(), seen, left) + sizeOf(r.headerValues(), seen, left) + sizeOf(r.body(), seen, left);
                yield r.raw() != null && seen.add(r.raw()) ? bytes + r.raw().length : bytes;
            }
            default -> 64;
        };
    }

    // ---- values written out ----

    /**
     * About how many characters {@code value} has as text or as JSON, at least as many as it does; refused when they
     * are more than the bytes the script may hold.
     */
    long written(Object value) {
        long characters = characters(value, 0, 0);
        if (characters > most) {
            throw new Exceeded("Line " + line + ": " + Interpreter.describe(value) + " holds more than " + size(most) + " written out");
        }
        return characters;
    }

    /** Before the text of {@code value} is made. */
    void write(Object value) {
        reserve(text(written(value)));
    }

    /** {@code before} and the characters of {@code value}; stops soon after the limit. */
    private long characters(Object value, long before, int depth) {
        if (depth > MAX_DEPTH) {
            throw new Exceeded("A value nested deeper than " + MAX_DEPTH + " levels: does it hold itself?");
        }
        long all = before;
        switch (value) {
            case null -> all += 5;
            case String s -> all += quoted(s);
            case BigDecimal d -> all += 24L + Math.max(d.precision(), d.scale());
            case BigInteger i -> all += 8L + i.bitLength() / 3;
            case Map<?, ?> map -> {
                all += 2;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (all > most) break;
                    all = characters(e.getValue(), all + 2 + (e.getKey() instanceof String k ? quoted(k) : 24), depth + 1);
                }
            }
            case Iterable<?> items -> {
                all += 2;
                for (Object item : items) {
                    if (all > most) break;
                    all = characters(item, all + 2, depth + 1);
                }
            }
            case ResponseObject r -> {
                all = characters(r.headerValues(), characters(r.headers(), all + 120, depth + 1), depth + 1);
                all = characters(r.body(), all + bytes(r.raw()), depth + 1);
            }
            case RequestBody b -> all = characters(b.contentType(), characters(b.content(), all + 40, depth + 1), depth + 1);
            case RequestHeaders h -> all = characters(h.values(), all + 20, depth + 1);
            case BinaryBody b -> all = characters(b.contentType(), all + 40 + bytes(b.bytes()), depth + 1);
            default -> all += 26; // a number, a boolean, or what is written by its name
        }
        return all;
    }

    /** The characters of bytes written as numbers: {@code -128,}. */
    private static long bytes(byte[] raw) {
        return raw == null ? 0 : 5L * raw.length;
    }

    /** The characters of {@code s} in quotes: one that is escaped takes two, or six. */
    private static long quoted(String s) {
        long all = s.length() + 2L;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20) all += 5;
            else if (c == '"' || c == '\\') all++;
        }
        return all;
    }
}
