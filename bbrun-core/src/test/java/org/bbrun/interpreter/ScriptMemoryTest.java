package org.bbrun.interpreter;

import org.bbrun.IntegrationEngine;
import org.bbrun.runtime.BinaryBody;
import org.bbrun.runtime.ServiceHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A script holds no more than its host allows, whatever it is written to do; what it dropped does not count. */
class ScriptMemoryTest {

    private static final long LIMIT = 16 << 20;
    private static final long MIB = 1 << 20;

    /** Gives back what it is given, a large text, a zip. */
    private static final ServiceHandler HOST = (operation, args) -> switch (operation) {
        case "echo" -> args.isEmpty() ? null : args.get(0);
        case "large" -> "x".repeat(((Number) args.get(0)).intValue());
        case "zip" -> zip(((Number) args.get(0)).intValue());
        default -> throw new ServiceHandler.ServiceException(404, "no " + operation);
    };

    private static ExecutionResult run(String script) {
        return run(script, LIMIT, null);
    }

    private static ExecutionResult run(String script, long limit, LongConsumer held) {
        return IntegrationEngine.create().env(Map.of()).noFiles().memory(limit, held).service("host", HOST).build()
                .execute(script, Map.of(), Map.of(), ScriptOutput.NONE);
    }

    private static BinaryBody zip(int bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(out)) {
            z.putNextEntry(new java.util.zip.ZipEntry("zeros.txt"));
            z.write(new byte[bytes]);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return new BinaryBody(out.toByteArray(), "application/zip");
    }

    // Each of these took all the memory of the process, or a processor for good
    @ParameterizedTest
    @ValueSource(strings = {
            "let s = \"abcdefgh\"\nfor i in 1..40 { s = s + s }",
            "let s = \"abcdefgh\"\nfor i in 1..40 { s = \"${s}${s}\" }",
            "let l = [1, 2, 3, 4]\nfor i in 1..40 { l = l + l }",
            "let l = [randomString(100)]\nfor i in 1..100000000 { l[l.length] = i }",
            "let o = {}\nfor i in 1..100000000 { o[\"k${i}\"] = i }",
            "let o = {}\nfor i in 1..100000000 { o = {\"before\": o, \"text\": randomString(1000)} }",
            "return randomString(1000000000)",
            "let s = randomString(60000)\nreturn s.replace(\"\", s).length",
            "let s = randomString(3000000)\nreturn s.split(\"\").length",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nreturn toJson(l).length",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nprint l",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nreturn \"\" + l",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nreturn l",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nreturn urlEncode(l)",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nreturn \"x\".contains(l)",
            "let l = [1]\nfor i in 1..40 { l = [l, l] }\nhost.echo(l)",
            "let s = \"[\" + randomString(0)\nfor i in 1..18 { s = s + (s + \"[],\").replace(\"[[\", \"[\") }\nreturn parseJson(s + \"1]\").length",
            "function deep(n) {\n if n == 0 { return [] }\n return [randomString(200000), deep(n - 1)]\n}\nreturn deep(150).length",
            "function deep(n) {\n if n == 0 { return \"\" }\n return \"${[randomString(200000)]}${deep(n - 1).length}\"\n}\nreturn deep(150).length",
            "for i in 1..100000000 { step \"x\" { let a = 1 } }",
            "for i in 1..100000000 { goal \"reach it\" }",
            "for i in 1..100000000 { warn false : \"again\" }",
            "for i in 1..100000000 { host.echo(1) }",
            "for i in 1..100000000 { cleanup { print 1 } }",
            "for i in 1..100000000 { header(\"x-${i}\", \"v\") }",
            "return host.large(20000000).length",
            "let l = []\nfor i in 1..1000 { l = l + [host.large(1000000)] }",
            "return unzip(host.zip(60000000)).length",
            "let b = base64Encode(randomString(5000000))\nreturn base64Encode(b).length",
            "return urlEncode(randomString(8000000)).length",
            "let l = [1]\nfor i in 1..60 { l = [l, l] }\nreturn base64Bytes(\"\", l)",
            "let l = [1]\nfor i in 1..60 { l = [l, l] }\nreturn find([{}], l, 1)",
            "let l = [1]\nfor i in 1..60 { l = [l, l] }\nauthenticate(l, {})",
            "let l = [1]\nfor i in 1..60 { l = [l, l] }\nauthenticate(\"host\", {\"type\": l})",
            "let l = [1]\nfor i in 1..60 { l = [l, l] }\nauthenticate(\"host\", {\"type\": \"bearer\", \"token\": l})",
            "let big = randomString(1000000)\nlet l = []\nfor i in 1..200 { l[l.length] = headers({\"a\": big + i}) }",
            "let big = randomString(1000000)\nlet l = []\nfor i in 1..200 { l[l.length] = base64Bytes(\"\", big + i) }",
            "let h = headers({\"a\": randomString(1000000)})\nlet l = []\nfor i in 1..1000 { l[l.length] = h }\nreturn toJson(l).length",
            "let b = base64Bytes(base64Encode(randomString(1000000)))\nlet l = []\nfor i in 1..1000 { l[l.length] = b }\nreturn toJson(l).length",
            "let s = randomString(100000)\nlet o = {}\nfor i in 0..999 { o[\"k${i}\"] = s }\nreturn \"\" + headers(o)",
            "let z = \"0\"\nfor i in 1..9 { z = z + z }\nlet l = [parseJson(\"0.${z}1\")]\nfor i in 1..17 { l = l + l }\nreturn toJson(l).length",
            "for i in 1..200 { authenticate(\"host\", {\"type\": \"bearer\", \"token\": randomString(1000000)})\ncleanup { print 1 } }",
            "let s = \"a&\"\nfor i in 1..21 { s = s + s }\nreturn urlParam(s, \"b\")",
            "warn false : randomString(100000000)",
            "let b = base64Bytes(base64Encode(randomString(2000000)))\nhost.echo(%s1)",
    })
    void aScriptThatWouldTakeTooMuchFails(String script) {
        long started = System.nanoTime();
        ExecutionResult r = run(script.replace("%s", "b, ".repeat(400)));
        assertFalse(r.isSuccess(), () -> "it gave " + String.valueOf(r.value()).length() + " characters");
        assertTrue(r.reason().contains("a script holds at most 16 MiB") || r.reason().contains("holds more than 16 MiB written out"), r.reason());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(20), "it took too long to refuse");
    }

    @Test
    void theFailureNamesTheLine() {
        assertEquals("Out of memory at line 3: a script holds at most 16 MiB",
                run("let s = \"x\"\n\nlet t = randomString(100000000)").reason());
    }

    @Test
    void whatIsDroppedDoesNotCount() {
        // 60 MB of texts and a million numbers, one at a time
        ExecutionResult r = run("""
                let last = ""
                let sum = 0
                for i in 1..30 { last = randomString(1000000) }
                for i in 1..1000000 { sum = sum + i }
                return {"length": last.length, "sum": sum}
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("length", 1000000, "sum", 500000500000L), r.value());
    }

    @Test
    void oneValueHeldManyTimesCountsOnce() {
        ExecutionResult r = run("""
                let s = randomString(1000000)
                let l = []
                for i in 1..1000 { l = l + [{"n": i, "text": s}] }
                function pass(v, n) {
                    if n == 0 { return v.length }
                    return pass(v, n - 1)
                }
                return pass(l, 150)
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(1000, r.value());
    }

    @Test
    void aScriptUnderItsLimitGivesWhatItGivesWithoutOne() {
        String script = """
                let orders = []
                for i in 1..2000 { orders[orders.length] = {"id": "o-${i}", "qty": i, "tags": ["a", "b"]} }
                let text = toJson(orders)
                let again = parseJson(text)
                assert again == orders
                let o = {"first": orders[0]} + {"last": orders[1999]}
                o.count = keys(o).length
                o["text"] = "a,b,,c".split(",")
                o.found = find(orders, "id", "o-7").qty
                o.ids = pluck([orders[0], 1, orders[2]], "id")
                o.words = ["Aé€".toUpperCase(), " x ".trim(), "banana".replace("an", "AN"), "ab".replace("", "-"), "hello".substring(1, 3)]
                o.coded = [base64Encode("é€"), base64Decode(base64Encode("é€")), urlEncode("a b&é"), sha256Hex("abc")]
                o.shown = "of ${orders[1]} and ${[1, null, 'x']}"
                o.echoed = host.echo({"a": [1, 2]})
                o.status = response.status
                o.size = response.size
                o.inside = [1, [2]] contains [2]
                o.in = [[1], [2]].indexOf([2])
                return o
                """;
        ExecutionResult free = IntegrationEngine.create().env(Map.of()).noFiles().service("host", HOST).build()
                .execute(script, Map.of(), Map.of(), ScriptOutput.NONE);
        ExecutionResult limited = run(script);
        assertTrue(free.isSuccess(), free.errorMessage());
        assertTrue(limited.isSuccess(), limited.errorMessage());
        assertEquals(free.value(), limited.value());
    }

    @Test
    void theHostIsToldWhatAScriptMayHold() {
        List<Long> told = new ArrayList<>();
        ExecutionResult r = run("let s = randomString(3000000)\nlet n = 0\nfor i in 1..300000 { n = n + 1 }\nreturn n", LIMIT, told::add);
        assertTrue(r.isSuccess(), r.errorMessage());
        long most = told.stream().mapToLong(Long::longValue).max().orElse(0);
        assertTrue(most > 6 * MIB && most <= LIMIT * 17 / 16, "told " + most);
        List<Long> small = new ArrayList<>();
        assertTrue(run("return {\"a\": 1}", LIMIT, small::add).isSuccess());
        assertEquals(List.of(), small, "a small script is not counted");
    }

    @Test
    void whatTheHostThrowsFailsTheScript() {
        ExecutionResult r = run("let s = randomString(3000000)\nreturn 1", LIMIT, held -> {
            throw new IllegalStateException("no memory left here");
        });
        assertFalse(r.isSuccess());
        assertEquals("no memory left here", r.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for i in 1..2147483647 { }",
            "let l = [1, 2, 3]\nfor i in 1..2147483647 { for x in l { } }",
            "return randomString(4000000).length + randomString(4000000).length",
            "function f(n) { return f(n - 1) + f(n - 1) }\nfor i in 1..1000000 { let a = [i] == [i] }",
    })
    void aStoppedScriptEndsAtOnce(String script) throws Exception {
        try (ExecutorService runs = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ExecutionResult> run = runs.submit(() -> run(script));
            Thread.sleep(100);
            run.cancel(true);
            runs.shutdown();
            assertTrue(runs.awaitTermination(2, TimeUnit.SECONDS), "it still runs");
        }
    }

    /** Any of these went on for minutes after its script was stopped, or for good. */
    @ParameterizedTest
    @ValueSource(strings = {
            "let l = [1]\nlet m = [1]\nfor i in 1..60 { l = [l, l]\nm = [m, m] }\nreturn l == m",
            "let l = [1]\nlet m = [1]\nfor i in 1..60 { l = [l, l]\nm = [m, m] }\nreturn [l].contains(m)",
            "let l = [1]\nlet m = [1]\nfor i in 1..60 { l = [l, l]\nm = [m, m] }\nreturn [l] contains m",
            "let l = [1]\nlet m = [1]\nfor i in 1..60 { l = [l, l]\nm = [m, m] }\nreturn find([{\"f\": l}], \"f\", m)",
            "let s = \"a\"\nfor i in 1..21 { s = s + s }\nlet t = s.substring(0, 1000000) + \"b\"\nfor i in 1..100000 { let x = s.indexOf(t) }",
            "let s = \"a\"\nfor i in 1..20 { s = s + s }\nlet t = s + \"b\"\nlet u = s + \"c\"\nlet l = [t]\nfor i in 1..18 { l = l + l }\nreturn l.contains(u)",
            "let s = \"Σ\"\nfor i in 1..22 { s = s + s }\nfor i in 1..100 { let x = s.toLowerCase() }",
            "let b = []\nfor i in 1..100000 { b[i - 1] = i }\nlet c = b + []\nc[99999] = 0\nlet l = [{\"f\": b}]\nfor i in 1..17 { l = l + l }\nreturn find(l, \"f\", c)",
            "let s = randomString(2000000)\nreturn [%s]",
            "host.echo([1])\nlet r1 = response\nhost.echo([1])\nlet r2 = response\nlet l = [1]\nlet m = [1]\nfor i in 1..60 { l = [l, l]\nm = [m, m] }\nlet a = r1.body\nlet b = r2.body\na[0] = l\nb[0] = m\nfor i in 1..1000000 { let x = [r1.body] == [r2.body] }",
    })
    void aStoppedScriptEndsInTheMiddleOfAnything(String script) throws Exception {
        String whole = script.replace("%s", "sha256Hex(s), ".repeat(4000) + "1");
        try (ExecutorService runs = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ExecutionResult> run = runs.submit(() -> run(whole, 64 * MIB, null));
            Thread.sleep(1000);
            assertFalse(run.isDone(), () -> "it ended by itself: " + run.resultNow().errorMessage());
            run.cancel(true);
            runs.shutdown();
            assertTrue(runs.awaitTermination(2, TimeUnit.SECONDS), "it still runs");
        }
    }

    /** A search takes as long as its texts are, not as many times as they fit in each other. */
    @Test
    void aLongTextIsFoundInALongerOneAtOnce() {
        long started = System.nanoTime();
        ExecutionResult r = run("""
                let s = "a"
                for i in 1..20 { s = s + s }
                let t = s.substring(0, 500000) + "b"
                let u = s + "b" + s
                return [s.indexOf(t), s contains t, u.indexOf(t), u contains t, u.split(t).length, u.replace(t, "").length, s.replace(t, "x") == s]
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        int a = 1 << 20;
        assertEquals(List.of(-1, false, a - 500000, true, 2, 2 * a + 1 - 500001, true), r.value());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "it took too long");
    }

    @Test
    void searchesGiveWhatJavaGives() {
        java.util.Random random = new java.util.Random(7);
        Interpreter in = new Interpreter(new ExecutionContext(null, null));
        for (int i = 0; i < 300; i++) {
            StringBuilder b = new StringBuilder();
            for (int n = random.nextInt(9000, 12000); n > 0; n--) b.append((char) ('a' + (random.nextInt(40) == 0 ? 1 : 0)));
            String text = b.toString();
            int at = random.nextInt(text.length() - 2000);
            String what = text.substring(at, at + random.nextInt(450, 2000)) + (random.nextBoolean() ? "" : "b");
            int from = random.nextInt(text.length());
            TextSearch search = new TextSearch(in, what);
            assertEquals(text.indexOf(what), search.next(text, 0));
            assertEquals(text.indexOf(what, from), search.next(text, from));
        }
        for (String[] t : new String[][]{{"a,b,,c,", ","}, {"", ","}, {"abc", ""}, {"", ""}, {"aé𝄞b", ""}, {"--a--", "--"}, {"aaa", "aa"}, {"x.y|z", "."}}) {
            assertEquals(List.of(t[0].split(java.util.regex.Pattern.quote(t[1]), -1)), Builtins.stringMethod(in, t[0], "split", new ArrayList<>(List.of(t[1])), 1), t[0]);
            assertEquals(t[0].replace(t[1], "+"), Builtins.stringMethod(in, t[0], "replace", new ArrayList<>(List.of(t[1], "+")), 1), t[0]);
        }
    }

    @Test
    void theCaseOfALongTextIsJavas() {
        java.util.Random random = new java.util.Random(11);
        Interpreter in = new Interpreter(new ExecutionContext(null, null));
        String[] signs = {"a", "Z", "ß", "İ", "Σ", "σ", "ΐ", "ﬁ", "\uD801\uDC00", "\uD801\uDC28", " ", ".", "\u0307", "é", "I"};
        for (int i = 0; i < 200; i++) {
            StringBuilder b = new StringBuilder();
            for (int n = random.nextInt(1000, 4000); n > 0; n--) b.append(signs[random.nextInt(signs.length)]);
            String s = b.toString();
            assertEquals(s.toUpperCase(java.util.Locale.ROOT), Builtins.stringMethod(in, s, "toUpperCase", new ArrayList<>(), 1));
            assertEquals(s.toLowerCase(java.util.Locale.ROOT), Builtins.stringMethod(in, s, "toLowerCase", new ArrayList<>(), 1));
        }
        long started = System.nanoTime();
        assertEquals(4_000_000L, run("let s = \"ß\"\nfor i in 1..20 { s = s + s }\nreturn s.substring(0, 1000000).toUpperCase().length + s.replace(\"ß\", \"İ\").substring(0, 1000000).toLowerCase().length", 64 * MIB, null).value());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "it took too long");
    }

    @Test
    void lettersAndNamesMadeToBeSlowAreNot() {
        long started = System.nanoTime();
        ExecutionResult r = run("""
                let s = "aΣ."
                for i in 1..17 { s = s + s }
                let names = ["Aa", "BB"]
                for i in 1..3 {
                    let longer = []
                    for a in names { for b in names { longer[longer.length] = a + b } }
                    names = longer
                }
                let o = {}
                for a in names { for b in names { o[a + b] = 1 } }
                return [s.toLowerCase().length, headers(o) == headers(o)]
                """, 64 * MIB, null);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of(3 << 17, true), r.value());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(8), "it took too long");
    }

    /** Fifteen thousand characters of this took the parser half a minute and all the memory there was, limit or not. */
    @Test
    void aScriptThatTeachesTheParserWithoutEndIsRefused() {
        java.util.Random random = new java.util.Random(5);
        String[][] around = {{"f(", ")"}, {"[", "]"}, {"-", ""}, {"1+", ""}, {"a[", "]"}, {"(", ")"}, {"not ", ""}, {"f(1,", ")"}, {"{\"k\": ", "}"}, {"a.b(", ")"}, {"2*", ""}};
        StringBuilder script = new StringBuilder();
        while (script.length() < 60_000) {
            StringBuilder end = new StringBuilder();
            script.append("let a = ");
            for (int i = 0; i < 30; i++) {
                String[] one = around[random.nextInt(around.length)];
                script.append(one[0]);
                end.insert(0, one[1]);
            }
            script.append("1").append(end).append('\n');
        }
        long started = System.nanoTime();
        try {
            org.bbrun.parser.ScriptParser.parse(script.toString());
        } catch (RuntimeException e) {
            assertTrue(e.getMessage().startsWith("Script syntax errors:"), e.getMessage());
        }
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "it took too long");
        assertEquals(3L, run("return 1 + 2").value());
    }

    /** What a failure says is kept until the script ends, in as many places as it passes. */
    @ParameterizedTest
    @ValueSource(strings = {
            "let s = randomString(2000000)\nfor i in 1..200 { cleanup { abort s } }\nassert false : s",
            "let s = randomString(2000000)\nfunction f(n) { step \"in ${n}\" { if n == 0 { abort s }\nf(n - 1) } }\nf(100)",
            "let s = randomString(2000000)\nfunction f(n) { step s + n { if n == 0 { abort \"x\" }\nf(n - 1) } }\nf(3)",
            "let s = randomString(2000000)\nlet o = {}\no[s] = o\no%s[1][1] = 1",
    })
    void aFailureKeepsNoLongTexts(String script) {
        ExecutionResult r = run(script.replace("%s", "[s]".repeat(400)));
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().length() <= 50_100, r.errorMessage().length() + " characters");
        assertTrue(r.reason().length() <= 50_100, r.reason().length() + " characters");
        assertTrue(r.warnings().stream().mapToLong(String::length).sum() < LIMIT);
    }

    @Test
    void aShortFailureSaysAllItSaid() {
        assertEquals("Step \"pay\" failed: Aborted at line 1: no money", run("step \"pay\" { abort \"no money\" }").errorMessage());
        assertEquals("randomString(-5): a length is 0 or more", run("return randomString(-5)").reason());
        assertEquals("randomString(-5): a length is 0 or more", run("warn false : \"a\"\nreturn randomString(-5)").reason());
    }

    /** A failure without a message of its own was a success without a value. */
    @Test
    void aListThatChangesUnderItsLoopFailsTheScript() {
        ExecutionResult r = run("let l = [1, 2]\nfor x in l { l[l.length] = 3 }\nreturn \"end\"");
        assertFalse(r.isSuccess());
        assertEquals("Line 2: what a for goes through cannot get or lose items inside it: go through a copy (+ [] for a list, + {} for an object)", r.reason());
        assertEquals(4, run("let l = [1, 2]\nfor x in l + [] { l[l.length] = 3 }\nreturn l.length").value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", "[", "1+", "if 1 { "})
    void aScriptNestedTooDeepToReadIsRefusedAsAnyOther(String open) {
        String close = switch (open) { case "(" -> ")"; case "[" -> "]"; case "1+" -> ""; default -> "\n}"; };
        String script = (open.startsWith("if") ? "" : "let a = ") + open.repeat(50_000) + "1" + close.repeat(50_000);
        RuntimeException e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> run(script));
        assertTrue(e.getMessage().startsWith("Script syntax errors:"), e.getMessage());
        assertEquals(3L, run("return 1 + 2").value());
    }

    @Test
    void aScriptThatRunsTooDeepFailsAndCleansUp() {
        List<String> lines = new ArrayList<>();
        String script = "cleanup { print \"cleaned\" }\nfunction f(n) {\n" + "if n > 0 { ".repeat(60) + "\nreturn f(n - 1)\n" + "}\n".repeat(60) + "return 0\n}\nreturn f(199)";
        ExecutionResult r = IntegrationEngine.create().env(Map.of()).noFiles().memory(LIMIT).build()
                .execute(script, Map.of(), Map.of(), (level, line) -> lines.add(line));
        if (!r.isSuccess()) assertTrue(r.reason().endsWith("functions and blocks nested too deep"), r.reason());
        assertTrue(lines.contains("cleaned"), lines.toString());
    }

    @Test
    void whatIsLearnedOfScriptsHasAnEnd() {
        java.util.Random random = new java.util.Random(3);
        String[] words = {"let", "a", "=", "1", "(", ")", "[", "]", "{", "}", "if", "for", "in", "..", "+", "\"s\"", ",", ".", ":", "return", "==", "not", "and", "\n", "step", "x"};
        for (int i = 0; i < 400; i++) {
            StringBuilder b = new StringBuilder();
            for (int n = 0; n < 500; n++) b.append(words[random.nextInt(words.length)]).append(' ');
            try {
                org.bbrun.parser.ScriptParser.parse(b.toString());
            } catch (RuntimeException expected) {
                assertTrue(expected.getMessage().length() < 25_000, "an error to read");
            }
        }
        assertEquals(3L, run("return 1 + 2").value());
    }

    @Test
    void aLoopReachesTheLargestNumber() {
        ExecutionResult r = run("let n = 0\nfor i in 2147483645..2147483647 { n = n + 1 }\nreturn n");
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(3L, r.value());
    }

    @Test
    void aLogKeepsNoMoreCharactersThanItIsGiven() {
        LogCollector log = new LogCollector(100, 1000);
        for (int i = 0; i < 50; i++) log.line("INFO", "x".repeat(300));
        assertEquals(3, log.entries().size());
        assertEquals(47, log.dropped());
        log.line("INFO", "y".repeat(5000));
        assertEquals(1, log.entries().size(), "the latest line is kept, however long");
    }

    @Test
    void aTextInAnotherAlphabetIsKeptAsItIs() {
        assertEquals("é€𝄞".getBytes(StandardCharsets.UTF_8).length, 9);
        assertEquals("é€𝄞", run("return base64Decode(base64Encode(\"é€𝄞\"))").value());
    }
}
