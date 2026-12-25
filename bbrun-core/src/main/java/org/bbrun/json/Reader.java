package org.bbrun.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.function.LongConsumer;

/**
 * The parser: strict RFC 8259. Objects become {@link JsonMap}s (in document order, the last of
 * duplicate names wins), arrays {@link JsonList}s. A whole number is an {@code Integer} when it
 * fits, then a {@code Long}, then a {@code BigInteger}; a number with a fraction and no exponent a
 * {@code BigDecimal} (its scale kept, so {@code 1.50} stays {@code 1.50}); a number with an exponent
 * a {@code Double}. No comments, no trailing commas, no single quotes, no bare names.
 */
final class Reader {

    /** Deeper nesting is refused: a body cannot exhaust the stack. */
    static final int MAX_DEPTH = 512;
    /** Longer numbers are refused: a body cannot make BigInteger parsing slow. */
    static final int MAX_NUMBER_LENGTH = 1000;
    private static final int SOME = 1 << 16;

    private static final char END = '￿';

    private final String text;
    private final int end;
    private int pos;
    private int depth;
    /** Told what the values take, some at a time; null: nobody asks. */
    private final LongConsumer taking;
    private long taken;

    private Reader(String text, LongConsumer taking) {
        this.taking = taking;
        this.text = text;
        this.end = text.length();
    }

    /** The value of the whole text; null for null, empty or blank text. */
    static Object parse(String text) {
        return parse(text, null);
    }

    static Object parse(String text, LongConsumer taking) {
        if (text == null) {
            return null;
        }
        Reader reader = new Reader(text, taking);
        if (reader.end > 0 && text.charAt(0) == '﻿') {
            reader.pos = 1; // a byte order mark, which RFC 8259 lets a parser ignore
        }
        reader.skipSpace();
        if (reader.pos == reader.end) {
            return null;
        }
        Object value = reader.value();
        reader.skipSpace();
        if (reader.pos != reader.end) {
            throw reader.error("Unexpected text after the JSON value");
        }
        if (taking != null) taking.accept(reader.taken);
        return value;
    }

    /** Before {@code bytes} are taken. */
    private void take(long bytes) {
        if (taking == null) {
            return;
        }
        taken += bytes;
        if (taken >= SOME) {
            taking.accept(taken);
            taken = 0;
        }
    }

    private Object value() {
        char c = peek();
        switch (c) {
            case '{':
                return object();
            case '[':
                return array();
            case '"':
                return string();
            case 't':
                literal("true");
                return Boolean.TRUE;
            case 'f':
                literal("false");
                return Boolean.FALSE;
            case 'n':
                literal("null");
                return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return number();
                }
                throw expected("a value");
        }
    }

    private JsonMap object() {
        enter();
        pos++;
        take(224);
        JsonMap object = new JsonMap();
        skipSpace();
        if (peek() == '}') {
            pos++;
            depth--;
            return object;
        }
        while (true) {
            if (peek() != '"') {
                throw expected("a name in double quotes");
            }
            String name = string();
            skipSpace();
            if (peek() != ':') {
                throw expected("':' after the name");
            }
            pos++;
            skipSpace();
            take(80);
            object.put(name, value());
            skipSpace();
            char c = peek();
            if (c == ',') {
                pos++;
                skipSpace();
            } else if (c == '}') {
                pos++;
                depth--;
                return object;
            } else {
                throw expected("',' or '}'");
            }
        }
    }

    private JsonList array() {
        enter();
        pos++;
        take(136);
        JsonList array = new JsonList();
        skipSpace();
        if (peek() == ']') {
            pos++;
            depth--;
            return array;
        }
        while (true) {
            take(12);
            array.add(value());
            skipSpace();
            char c = peek();
            if (c == ',') {
                pos++;
                skipSpace();
            } else if (c == ']') {
                pos++;
                depth--;
                return array;
            } else {
                throw expected("',' or ']'");
            }
        }
    }

    private String string() {
        int start = ++pos;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c == '"') {
                pos = i + 1;
                take(56 + 2L * (i - start));
                return text.substring(start, i);
            }
            if (c == '\\' || c < 0x20) {
                return escapedString(start, i);
            }
        }
        throw unclosed(start);
    }

    /** A string that the text ends inside: the error points at its opening quote. */
    private JsonException unclosed(int start) {
        pos = start - 1;
        return error("The string that starts here has no closing quote");
    }

    /** The rest of a string from {@code i}, the first escape or control character. */
    private String escapedString(int start, int i) {
        StringBuilder sb = new StringBuilder(i - start + 16).append(text, start, i);
        while (i < end) {
            char c = text.charAt(i);
            if (c == '"') {
                pos = i + 1;
                take(56 + 2L * sb.length());
                return sb.toString();
            }
            if (c < 0x20) {
                pos = i;
                throw error("A control character in a string must be escaped");
            }
            if (c != '\\') {
                sb.append(c);
                i++;
                continue;
            }
            if (i + 1 >= end) {
                break;
            }
            char e = text.charAt(i + 1);
            switch (e) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    sb.append((char) hex4(i + 2));
                    i += 4;
                }
                default -> {
                    pos = i;
                    throw error("Unknown escape \\" + e + " in a string");
                }
            }
            i += 2;
        }
        throw unclosed(start);
    }

    private int hex4(int at) {
        if (at + 4 > end) {
            pos = end;
            throw error("The text ends inside a \\u escape");
        }
        int value = 0;
        for (int i = at; i < at + 4; i++) {
            int digit = Character.digit(text.charAt(i), 16);
            if (digit < 0) {
                pos = i;
                throw error("A \\u escape needs four hexadecimal digits");
            }
            value = value * 16 + digit;
        }
        return value;
    }

    private Object number() {
        int start = pos;
        if (text.charAt(pos) == '-') {
            pos++;
        }
        char c = peek();
        if (c == '0') {
            pos++;
        } else if (c >= '1' && c <= '9') {
            digits();
        } else {
            throw expected("a digit");
        }
        boolean fraction = false;
        boolean exponent = false;
        if (peek() == '.') {
            fraction = true;
            pos++;
            if (!isDigit(peek())) {
                throw expected("a digit after '.'");
            }
            digits();
        }
        c = peek();
        if (c == 'e' || c == 'E') {
            exponent = true;
            pos++;
            c = peek();
            if (c == '+' || c == '-') {
                pos++;
            }
            if (!isDigit(peek())) {
                throw expected("a digit in the exponent");
            }
            digits();
        }
        if (pos - start > MAX_NUMBER_LENGTH) {
            pos = start;
            throw error("A number longer than " + MAX_NUMBER_LENGTH + " characters");
        }
        take(fraction && !exponent || pos - start > 18 ? 104 + (pos - start) / 2 : 24);
        if (exponent) {
            return Double.parseDouble(text.substring(start, pos));
        }
        if (fraction) {
            return new BigDecimal(text.substring(start, pos));
        }
        return integer(start, pos);
    }

    /**
     * The type follows the magnitude, as it always has in bbrun: -2147483648 is a Long and
     * -9223372036854775808 a BigInteger, though they would fit the smaller type.
     */
    private Object integer(int start, int stop) {
        boolean negative = text.charAt(start) == '-';
        int first = negative ? start + 1 : start;
        if (stop - first <= 18) {
            long magnitude = 0;
            for (int i = first; i < stop; i++) {
                magnitude = magnitude * 10 + (text.charAt(i) - '0');
            }
            if (magnitude <= Integer.MAX_VALUE) {
                return (int) (negative ? -magnitude : magnitude);
            }
            return negative ? -magnitude : magnitude;
        }
        try {
            long magnitude = Long.parseLong(text, first, stop, 10);
            return negative ? -magnitude : magnitude;
        } catch (NumberFormatException tooLong) {
            return new BigInteger(text.substring(start, stop));
        }
    }

    private void digits() {
        while (pos < end && isDigit(text.charAt(pos))) {
            pos++;
        }
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private void literal(String word) {
        if (!text.startsWith(word, pos)) {
            throw expected("a value");
        }
        pos += word.length();
    }

    private void skipSpace() {
        while (pos < end) {
            char c = text.charAt(pos);
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                return;
            }
            pos++;
        }
    }

    private char peek() {
        return pos < end ? text.charAt(pos) : END;
    }

    private void enter() {
        if (++depth > MAX_DEPTH) {
            throw error("Nesting deeper than " + MAX_DEPTH + " levels");
        }
    }

    private JsonException expected(String what) {
        return pos >= end ? error("The text ends where " + what + " should be") : error("Expected " + what);
    }

    /**
     * An error at {@code pos}, with its line and column counted from 1. When the text ends too early
     * the error points at its last character.
     */
    private JsonException error(String message) {
        int at = Math.max(0, Math.min(pos, end - 1));
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < at; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return new JsonException(message, line, at - lineStart + 1);
    }
}
