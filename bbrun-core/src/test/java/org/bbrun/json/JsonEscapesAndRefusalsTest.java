package org.bbrun.json;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Every escape of a JSON string read and written, each way a text is refused, and the other kinds of values written. */
class JsonEscapesAndRefusalsTest {

    private static String refused(String text) {
        return assertThrows(JsonException.class, () -> Json.parse(text), text).getMessage();
    }

    @Test
    void everyEscapeOfAStringIsRead() {
        assertEquals("\"\\/\b\f\n\r\t\u00e9A", Json.parse("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\\u0041\""));
        assertEquals("plain", Json.parse("\"plain\""), "a string without an escape");
    }

    @Test
    void everyCharacterThatMustBeEscapedIsWrittenEscaped() {
        assertEquals("\"\\\"\\\\\\b\\f\\n\\r\\t\\u0001\"", Json.write("\"\\\b\f\n\r\t\u0001"));
        assertEquals("\"a/b é\"", Json.write("a/b é"), "a slash and other characters stay as they are");
        for (String s : List.of("\"\\b\f\n\r\t\u0001x", "quote \" and \\ back")) {
            assertEquals(s, Json.parse(Json.write(s)), "written then read is the same");
        }
    }

    @Test
    void aBrokenStringSaysWhere() {
        assertEquals("The string that starts here has no closing quote (line 1, column 1)", refused("\"abc"));
        assertEquals("The string that starts here has no closing quote (line 1, column 2)", refused("[\"a\\"));
        assertTrue(refused("\"a\u0001\"").startsWith("A control character in a string must be escaped"));
        assertTrue(refused("\"\\x\"").startsWith("Unknown escape \\x in a string"));
        assertTrue(refused("\"\\u12zz\"").startsWith("A \\u escape needs four hexadecimal digits"));
        assertTrue(refused("\"\\u12").startsWith("The text ends inside a \\u escape"));
    }

    @Test
    void aBrokenObjectOrArraySaysWhatWasExpected() {
        assertEquals("Expected ':' after the name (line 1, column 6)", refused("{\"a\" 1}"));
        assertTrue(refused("{\"a\": 1 \"b\": 2}").startsWith("Expected ',' or '}'"));
        assertTrue(refused("[").startsWith("The text ends where a value should be"));
        assertTrue(refused("{\"a\":").startsWith("The text ends where a value should be"));
    }

    @Test
    void aBrokenNumberSaysWhichDigitIsMissing() {
        assertTrue(refused("-").startsWith("The text ends where a digit should be"));
        assertTrue(refused("[-x]").startsWith("Expected a digit"));
        assertTrue(refused("1.").startsWith("The text ends where a digit after '.' should be"));
        assertTrue(refused("[1.x]").startsWith("Expected a digit after '.'"));
        assertTrue(refused("[1e]").startsWith("Expected a digit in the exponent"));
        assertTrue(refused("1" + "0".repeat(Reader.MAX_NUMBER_LENGTH)).startsWith("A number longer than 1000 characters"));
    }

    @Test
    void nestingHasALimit() {
        String deep = "[".repeat(Reader.MAX_DEPTH + 1) + "]".repeat(Reader.MAX_DEPTH + 1);
        assertTrue(refused(deep).startsWith("Nesting deeper than 512 levels"));
        String deepest = "[".repeat(Reader.MAX_DEPTH) + "]".repeat(Reader.MAX_DEPTH);
        assertInstanceOf(List.class, Json.parse(deepest), "512 levels are read");
    }

    @Test
    void otherKindsOfValuesAreWrittenAsText() {
        UUID id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        assertEquals("\"123e4567-e89b-12d3-a456-426614174000\"", Json.write(id));
        assertEquals("\"https://example.com/a?b=1\"", Json.write(URI.create("https://example.com/a?b=1")));
        assertEquals("\"P1Y2M\"", Json.write(Period.of(1, 2, 0)));
        assertEquals("\"Europe/Stockholm\"", Json.write(ZoneId.of("Europe/Stockholm")));
        assertEquals("\"built\"", Json.write(new StringBuilder("built")));
        assertEquals("\"10:05:06+02:00\"", Json.write(OffsetTime.of(LocalTime.of(10, 5, 6), ZoneOffset.ofHours(2))));
        assertEquals("\"2026-12-04\"", Json.write(java.sql.Date.valueOf("2026-12-04")));
        assertEquals("\"10:05:06\"", Json.write(java.sql.Time.valueOf("10:05:06")));
        assertEquals("\"2026-12-04 10:05:06.12\"", Json.write(java.sql.Timestamp.valueOf("2026-12-04 10:05:06.120")));
        assertEquals("[null,null]", Json.write(Arrays.asList(Double.NaN, Float.POSITIVE_INFINITY)), "a number JSON cannot hold is null");
        assertEquals("{\"k\":null}", Json.write(Map.of("k", Double.NEGATIVE_INFINITY)));
    }
}
