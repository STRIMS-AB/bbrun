package org.bbrun.json;

import java.util.List;
import java.util.Map;

/**
 * bbrun's JSON: text to values and values to text, with no library under it.
 *
 * <p>Reading is strict RFC 8259 and gives a tree: an object is a map in the document's order (the
 * last of duplicate names wins), an array a list, then strings, booleans and null. A whole number
 * is an {@code Integer} when it fits, then a {@code Long}, then a {@code BigInteger}; a number with
 * a fraction a {@code BigDecimal} ({@code 1.50} keeps its scale); a number with an exponent a
 * {@code Double}. A map or a list read from JSON prints as its JSON, so a script that joins one
 * to a string gets JSON.
 *
 * <p>Writing is compact, or pretty with tabs and no space after {@code :}. A null value in a map is
 * left out, a null in a list written. {@link Writer} has the rest.
 *
 * <p>For bbrun's own use: not part of its API, it may change in any release.
 */
public final class Json {

    private Json() {
    }

    /** The value of the text: a map, a list, a string, a number, a boolean, or null (for null, empty or blank text too). */
    public static Object parse(String text) {
        return Reader.parse(text);
    }

    /** As {@link #parse}, telling {@code taking} about how many bytes the values take, before they are made. */
    public static Object parse(String text, java.util.function.LongConsumer taking) {
        return Reader.parse(text, taking);
    }

    /** As {@link #parse}, when the text must be an object: null for null, empty or blank text and for {@code null}. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object value = Reader.parse(text);
        if (value == null || value instanceof Map<?, ?>) {
            return (Map<String, Object>) value;
        }
        throw new JsonException("The text is not a JSON object but " + kind(value));
    }

    /** As {@link #parse}, when the text must be an array: null for null, empty or blank text and for {@code null}. */
    @SuppressWarnings("unchecked")
    public static List<Object> parseArray(String text) {
        Object value = Reader.parse(text);
        if (value == null || value instanceof List<?>) {
            return (List<Object>) value;
        }
        throw new JsonException("The text is not a JSON array but " + kind(value));
    }

    /** The value as compact JSON. */
    public static String write(Object value) {
        return Writer.write(value, false);
    }

    /** The value as JSON with a member or an element a line, indented with tabs. */
    public static String writePretty(Object value) {
        return Writer.write(value, true);
    }

    private static String kind(Object value) {
        return value instanceof Map<?, ?> ? "an object" : value instanceof List<?> ? "an array"
                : value instanceof String ? "a string" : value instanceof Boolean ? "a boolean" : "a number";
    }
}
