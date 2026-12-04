package org.bbrun.json;

import org.bbrun.runtime.BinaryBody;
import org.bbrun.runtime.CallOptions;
import org.bbrun.runtime.ResponseObject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The values read from JSON and the text written: what bbrun 1.2.0 gave scripts, byte for byte. */
class JsonTest {

    // ---------------------------------------------------------------- reading

    @Test
    void aWholeNumberIsAnIntegerThenALongThenABigInteger() {
        // Integer 0 does not equal Long 0: the list compares the types too
        assertEquals(List.of(0, 0, 2147483647, 2147483648L, -2147483647, -2147483648L, 9223372036854775807L,
                        new BigInteger("9223372036854775808"), new BigInteger("-9223372036854775808"),
                        new BigInteger("123456789012345678901234567890")),
                Json.parseArray("[0, -0, 2147483647, 2147483648, -2147483647, -2147483648, 9223372036854775807,"
                        + " 9223372036854775808, -9223372036854775808, 123456789012345678901234567890]"));
    }

    @Test
    void aFractionIsABigDecimalThatKeepsItsScaleAndAnExponentADouble() {
        // BigDecimal.equals compares the scale: 1.50 is not 1.5
        assertEquals(List.of(new BigDecimal("1.50"), new BigDecimal("0.0000001"), new BigDecimal("-0.0"), 100.0, 1e-7, 1500.0, 1e20),
                Json.parseArray("[1.50, 0.0000001, -0.0, 1e2, 1E-7, 1.5e+3, 1.0E20]"));
    }

    @Test
    void anObjectKeepsItsOrderAndTheLastOfANameWins() {
        Map<String, Object> object = Json.parseObject("{\"b\": 1, \"a\": [true, null, \"x\"], \"b\": 2}");
        assertEquals(List.of("b", "a"), List.copyOf(object.keySet()));
        assertEquals(2, object.get("b"));
        assertEquals(Arrays.asList(true, null, "x"), object.get("a"));
        assertEquals("é/😀\u0001", Json.parse("\"\\u00e9\\/\\ud83d\\ude00\\u0001\""));
    }

    @Test
    void aMapOrAListReadPrintsAsItsCompactJson() {
        Object value = Json.parse("{ \"a\" : [1, 2.50, \"q\\\"\"], \"b\": {}, \"c\": null }");
        assertEquals("{\"a\":[1,2.50,\"q\\\"\"],\"b\":{}}", value.toString());
        assertEquals("order {\"a\":[1,2.50,\"q\\\"\"],\"b\":{}}", "order " + value);
        assertEquals("[1,2.50,\"q\\\"\"]", ((Map<?, ?>) value).get("a").toString());
    }

    @Test
    void emptyOrBlankTextAndNullAreNull() {
        assertNull(Json.parse(null));
        assertNull(Json.parse(""));
        assertNull(Json.parse(" \n"));
        assertNull(Json.parse("null"));
        assertNull(Json.parseObject("null"));
        assertNull(Json.parseArray(""));
        assertEquals(Map.of("a", 1), Json.parse("\uFEFF{\"a\": 1}"), "a byte order mark is skipped");
    }

    @Test
    void textThatIsNotStrictJsonIsRefusedWithWhereItGoesWrong() {
        for (String text : List.of("{'a': 1}", "[1,]", "{\"a\": 1,}", "// note\n[1]", "/* note */ [1]", "[01]", "[+1]", "[.5]",
                "{a: 1}", "[1] x", "[1 2]", "\"tab\there\"", "\"\\x41\"", "hello", "<html>")) {
            assertThrows(JsonException.class, () -> Json.parse(text), text);
        }
        JsonException e = assertThrows(JsonException.class, () -> Json.parse("{\n  \"a\": [1, 2,]\n}"));
        assertEquals("Expected a value (line 2, column 14)", e.getMessage());
        assertEquals(2, e.line());
        assertEquals(14, e.column());
    }

    @Test
    void parseObjectAndParseArraySayWhatTheTextIsInstead() {
        assertEquals("The text is not a JSON object but an array", assertThrows(JsonException.class, () -> Json.parseObject("[1]")).getMessage());
        assertEquals("The text is not a JSON array but a string", assertThrows(JsonException.class, () -> Json.parseArray("\"x\"")).getMessage());
    }

    // ---------------------------------------------------------------- writing

    @Test
    void compactTextIsTheOneBbrunWrote() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("text", "quote \" backslash \\ slash / tab \t line \n nul \u0000 unit \u001f del \u007f ls \u2028 é 😀");
        value.put("nothing", null);
        value.put("list", Arrays.asList(1, null, true));
        value.put("long", 9007199254740993L);
        value.put("double", 180.0);
        value.put("big", 1e20);
        value.put("small", 1e-7);
        value.put("nan", Double.NaN);
        value.put("float", 1.5f);
        value.put("decimal", new BigDecimal("1.50"));
        value.put("tiny", new BigDecimal("0.0000001"));
        value.put("thousand", new BigDecimal("1E+3"));
        value.put("zeros", new BigDecimal("0E-8"));
        value.put("long decimal", new BigDecimal("0.000000001234567890123456789"));
        value.put("huge", new BigInteger("123456789012345678901234567890"));
        value.put("bytes", new byte[] {1, -2});
        value.put("enum", DayOfWeek.MONDAY);
        value.put("optional", Optional.of("o"));
        value.put("character", 'c');
        assertEquals("{\"text\":\"quote \\\" backslash \\\\ slash / tab \\t line \\n nul \\u0000 unit \\u001f del \u007f ls \u2028 é 😀\","
                + "\"list\":[1,null,true],\"long\":9007199254740993,\"double\":180.0,\"big\":1.0E20,\"small\":1.0E-7,\"nan\":null,"
                + "\"float\":1.5,\"decimal\":1.50,\"tiny\":0.0000001,\"thousand\":1E+3,\"zeros\":0.00000000,"
                + "\"long decimal\":1.234567890123456789E-9,\"huge\":123456789012345678901234567890,\"bytes\":[1,-2],"
                + "\"enum\":\"MONDAY\",\"optional\":\"o\",\"character\":\"c\"}", Json.write(value));
    }

    @Test
    void numbersReadAreWrittenBackAsTheyCame() {
        String text = "{\"int\":1,\"long\":2147483648,\"big\":12345678901234567890,\"decimal\":1.50,\"tiny\":0.0000001,"
                + "\"exponent\":1.0E20,\"negative\":-0.5,\"zero\":0.000}";
        assertEquals(text, Json.write(Json.parse(text)));
    }

    @Test
    void mapKeysAreAlwaysStrings() {
        // the one change: bbrun 1.2.0 wrote {200:"ok"}, which is not JSON
        assertEquals("{\"200\":\"ok\"}", Json.write(Map.of(200, "ok")));
        assertEquals("{\"null\":1}", Json.write(Collections.singletonMap(null, 1)));
        assertEquals("{\"MONDAY\":1}", Json.write(Map.of(DayOfWeek.MONDAY, 1)));
    }

    @Test
    void prettyTextIndentsWithTabsAndPutsNoSpaceAfterTheColon() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", "x");
        value.put("items", List.of(1, Map.of("a", List.of())));
        value.put("empty", Map.of());
        value.put("allNull", Collections.singletonMap("gone", null));
        value.put("set", new TreeSet<>());
        value.put("array", new String[0]);
        value.put("bytes", new byte[] {1, 2});
        assertEquals("{\n\t\"name\":\"x\",\n\t\"items\":[\n\t\t1,\n\t\t{\n\t\t\t\"a\":[]\n\t\t}\n\t],\n\t\"empty\":{},"
                + "\n\t\"allNull\":{\n\t\t\n\t},\n\t\"set\":[\n\t\t\n\t],\n\t\"array\":[\n\t\t\n\t],\n\t\"bytes\":[1,2]\n}", Json.writePretty(value));
        assertEquals("[]", Json.writePretty(List.of()));
        assertEquals("{}", Json.writePretty(Map.of()));
    }

    /** Written as its components and its isX() and getX() methods; summary() is neither. */
    public record Order(String id, Integer total, List<String> lines, byte[] raw) {
        public boolean isPaid() {
            return true;
        }

        public String getLabel() {
            return "order " + id;
        }

        public String summary() {
            return "left out";
        }
    }

    @Test
    void aRecordIsItsComponentsAndItsIsAndGetMethodsEachByItsName() {
        Order order = new Order("o-1", null, List.of(), new byte[] {7});
        assertEquals("{\"getLabel\":\"order o-1\",\"id\":\"o-1\",\"isPaid\":true,\"lines\":[],\"raw\":[7]}", Json.write(order));
        // a List or a primitive array declared as a member is laid out like a list, even when empty
        assertEquals("{\n\t\"getLabel\":\"order o-1\",\n\t\"id\":\"o-1\",\n\t\"isPaid\":true,\n\t\"lines\":[\n\t\t\n\t],"
                + "\n\t\"raw\":[\n\t\t7\n\t]\n}", Json.writePretty(order));
    }

    @Test
    void bbrunsOwnValuesAreWrittenAsBefore() {
        ResponseObject response = new ResponseObject(200, Map.of("Content-Type", "application/json"), Map.of("k", 1), 12);
        assertEquals("{\"body\":{\"k\":1},\"headerValues\":{\"Content-Type\":[\"application/json\"]},"
                + "\"headers\":{\"Content-Type\":\"application/json\"},\"isSuccess\":true,\"status\":200,\"time\":12}", Json.write(response));
        assertEquals("{\"bytes\":[1,2],\"contentType\":\"image/png\"}", Json.write(new BinaryBody(new byte[] {1, 2}, "image/png")));
        assertEquals("{\"timeout\":\"PT5S\"}", Json.write(new CallOptions(Duration.ofSeconds(5))));
    }

    /** Written as its public fields and getters. */
    public static class Gauge {
        public int reading = 3;

        public String getURL() {
            return "https://x";
        }

        public boolean isOn() {
            return true;
        }

        public String isNotABoolean() {
            return "left out";
        }

        public String getNothing() {
            return null;
        }

        public static String getShared() {
            return "left out";
        }
    }

    @Test
    void anotherObjectIsItsPublicFieldsAndGetters() {
        assertEquals("{\"URL\":\"https://x\",\"on\":true,\"reading\":3}", Json.write(new Gauge()));
        assertEquals("{}", Json.write(new Object()));
        assertEquals("{\n\t\n}", Json.writePretty(new Object()));
    }

    @Test
    void datesAndTimesAreWrittenAsBefore() {
        assertEquals("\"2026-12-04 10:05:06.007\"", Json.write(LocalDateTime.of(2026, 12, 4, 10, 5, 6, 7_000_000)));
        assertEquals("\"2026-12-04 00:00:00\"", Json.write(LocalDateTime.of(2026, 12, 4, 0, 0)));
        assertEquals("\"10:05:00\"", Json.write(LocalTime.of(10, 5)));
        assertEquals("\"2026-12-04\"", Json.write(LocalDate.of(2026, 12, 4)));
        assertEquals("\"2026-12-04T10:05:06.123Z\"", Json.write(Instant.parse("2026-12-04T10:05:06.123Z")));
        assertEquals("\"2026-01-02T03:04:00Z\"", Json.write(OffsetDateTime.of(2026, 1, 2, 3, 4, 0, 0, ZoneOffset.UTC)));
        assertEquals("\"2026-12-04T10:05:06[Europe/Stockholm]\"",
                Json.write(ZonedDateTime.of(2026, 12, 4, 10, 5, 6, 0, ZoneId.of("Europe/Stockholm"))));
        assertEquals("\"PT1.5S\"", Json.write(Duration.ofMillis(1500)));
        // a java.util.Date in the JVM's time zone, its milliseconds without their trailing zeros
        long at = 1764842706120L;
        String day = LocalDateTime.ofInstant(Instant.ofEpochMilli(at), ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertEquals("\"" + day + ".12\"", Json.write(new Date(at)));
    }

    @Test
    void aValueThatHoldsItselfFailsInsteadOfOverflowingTheStack() throws InterruptedException {
        List<Object> list = new ArrayList<>();
        list.add(list);
        // On a thread with Linux's default stack (1 MB on x64): a Mac gives its threads more
        Throwable[] thrown = new Throwable[1];
        Thread small = new Thread(null, () -> {
            try {
                Json.write(list);
            } catch (Throwable t) {
                thrown[0] = t;
            }
        }, "1 MB stack", 1 << 20);
        small.start();
        small.join();
        JsonException e = assertInstanceOf(JsonException.class, thrown[0]);
        assertTrue(e.getMessage().contains("does it hold itself?"), e.getMessage());
    }
}
