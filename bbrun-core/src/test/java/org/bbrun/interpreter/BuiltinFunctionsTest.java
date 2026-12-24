package org.bbrun.interpreter;

import org.bbrun.IntegrationEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Each built-in function of the reference's table, and what it says when it is given the wrong thing. */
class BuiltinFunctionsTest {

    @TempDir
    Path dir;

    private ExecutionResult run(String script) {
        return IntegrationEngine.create().files(dir).build().execute(script, Map.of(), Map.of(), ScriptOutput.NONE);
    }

    private void passes(String script) {
        ExecutionResult r = run(script);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    private Object value(String script) {
        ExecutionResult r = run(script);
        assertTrue(r.isSuccess(), r.errorMessage());
        return r.value();
    }

    private String failure(String script) {
        ExecutionResult r = run(script);
        assertFalse(r.isSuccess(), "should fail: " + script);
        return r.errorMessage();
    }

    @Test
    void uuidIsARandomUuid() {
        Object first = value("return uuid()");
        assertTrue(String.valueOf(first).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), String.valueOf(first));
        assertNotEquals(first, value("return uuid()"));
    }

    @Test
    void nowIsTheCurrentEpochMillis() {
        long before = System.currentTimeMillis();
        long now = ((Number) value("return now()")).longValue();
        assertTrue(now >= before && now <= System.currentTimeMillis(), String.valueOf(now));
    }

    @Test
    void randomIsBelowOneOrBelowItsMaximum() {
        passes("""
                for i in 1..50 {
                    let d = random()
                    assert d >= 0 and d < 1 : "random() is in [0, 1): " + d
                    let n = random(10)
                    assert n >= 0 and n < 10 : "random(10) is in [0, 10): " + n
                    assert n == n / 1 and "${n}".contains(".") == false : "a whole number: " + n
                }
                """);
    }

    @Test
    void randomStringIsAlphanumericOfEightCharactersByDefault() {
        String eight = String.valueOf(value("return randomString()"));
        assertTrue(eight.matches("[a-zA-Z0-9]{8}"), eight);
        assertTrue(String.valueOf(value("return randomString(3)")).matches("[a-zA-Z0-9]{3}"));
        assertNotEquals(value("return randomString(20)"), value("return randomString(20)"));
    }

    @Test
    void sleepTakesANumber() {
        assertEquals("sleep() expects a number", failure("sleep(\"1s\")"));
    }

    @Test
    void keysPluckAndFind() {
        passes("""
                assert keys({"b": 1, "a": 2}) == ["b", "a"] : "in the object's order"
                let items = [{"id": "a", "n": 1}, {"id": "b"}, "not an object"]
                assert pluck(items, "n") == [1, null, null]
                assert find(items, "id", "b") == {"id": "b"}
                assert find(items, "n", 1.0).id == "a" : "compares as == does"
                assert find(null, "id", "a") == null
                assert pluck(null, "id") == []
                """);
    }

    @Test
    void keysPluckAndFindRefuseWhatIsNotTheirs() {
        assertEquals("keys() expects an object", failure("return keys([1])"));
        assertEquals("find() expects a list, not a string", failure("return find(\"x\", \"id\", 1)"));
        assertEquals("find(list, field, value) takes three arguments", failure("return find([], \"id\")"));
        assertEquals("pluck() expects a list, not an object", failure("return pluck({}, \"id\")"));
    }

    @Test
    void parseJsonAndToJsonGoBothWays() {
        passes("""
                assert parseJson("{\\"a\\": [1, true, null]}") == {"a": [1, true, null]}
                assert toJson({"a": [1, "x", true]}) == '{"a":[1,"x",true]}'
                assert toJson("text") == '"text"'
                assert toJson(2.5) == "2.5"
                assert parseJson(null) == null
                """);
        assertTrue(failure("return parseJson(\"{bad\")").contains("(line 1, column 2)"));
    }

    @Test
    void urlParamReadsOneQueryParameterDecoded() {
        assertEquals(java.util.Arrays.asList("abc+1", "s", null, null, "", "2", null), value("""
                let url = "https://app.example/back?code=abc%2B1&state=s#frag"
                return [urlParam(url, "code"), urlParam(url, "state"), urlParam(url, "other"),
                        urlParam("https://app.example/back", "code"), urlParam("?flag", "flag"),
                        urlParam("a=1&code=2#x", "code"), urlParam(null, "code")]
                """));
        assertEquals("urlParam(url, name) takes two arguments", failure("return urlParam(\"https://x/?a=1\")"));
    }

    @Test
    void urlEncodeEncodesForAPathOrAQuery() {
        assertEquals("a%20b%2Fc%3Fd%3D%C3%A9%26", value("return urlEncode(\"a b/c?d=é&\")"));
    }

    @Test
    void base64TakesEitherAlphabetWithOrWithoutPadding() {
        passes("""
                assert base64Encode("hi???") == "aGk/Pz8="
                assert base64Decode("aGk/Pz8=") == "hi???"
                assert base64Decode("aGk_Pz8") == "hi???" : "URL-safe, no padding"
                assert base64Decode("aGk") == "hi"
                assert base64Decode(base64Encode("héllo 🙂")) == "héllo 🙂"
                """);
    }

    @Test
    void jwtClaimsReadsTheClaimsAndRefusesWhatIsNoJwt() {
        String claims = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"u1\",\"exp\":1700000000}".getBytes(StandardCharsets.UTF_8));
        assertEquals(Map.of("sub", "u1", "exp", 1700000000), value("return jwtClaims(\"eyJhbGciOiJub25lIn0." + claims + ".sig\")"));
        assertEquals("jwtClaims(): not a JWT", failure("return jwtClaims(\"abc\")"));
    }

    @Test
    void sha256HexOfTextAndOfBytes() throws IOException {
        Files.write(dir.resolve("logo.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G'});
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", value("return sha256Hex(\"abc\")"));
        passes("""
                let logo = bytes("logo.png")
                assert sha256Hex(logo) == logo.sha256 : "of the bytes themselves"
                assert sha256Hex(logo) != sha256Hex("" + logo)
                """);
    }

    @Test
    void unzipGivesEachEntryAsText() throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(out)) {
            z.putNextEntry(new java.util.zip.ZipEntry("team/notes.json"));
            z.write("{\"text\":\"h\u00e9llo\"}".getBytes(StandardCharsets.UTF_8));
            z.putNextEntry(new java.util.zip.ZipEntry("empty/"));
            z.putNextEntry(new java.util.zip.ZipEntry("readme.txt"));
            z.write("two".getBytes(StandardCharsets.UTF_8));
        }
        Files.write(dir.resolve("export.zip"), out.toByteArray());
        String base64 = java.util.Base64.getEncoder().encodeToString(out.toByteArray());
        passes("""
                let entries = unzip(bytes("export.zip"))
                assert keys(entries) == ["team/notes.json", "readme.txt"] : "files only, in their order"
                assert parseJson(entries["team/notes.json"]).text == "h\u00e9llo"
                assert unzip("%s")["readme.txt"] == "two" : "the base64 of response.bytes too"
                """.formatted(base64));
        assertEquals("unzip(): not a zip", failure("return unzip(\"aGVsbG8=\")"));
    }

    @Test
    void es256KeyPairGivesThePemsAndThePublicPoint() {
        passes("""
                let pair = es256KeyPair()
                assert pair.privateKey.startsWith("-----BEGIN PRIVATE KEY-----")
                assert pair.publicKey.startsWith("-----BEGIN PUBLIC KEY-----")
                assert pair.x.length == 43 and pair.y.length == 43 : "32 bytes each, base64url without padding"
                assert pair.point.length == 87 : "65 bytes: 04, x, y"
                assert es256Sign(pair.privateKey, "text").length == 86 : "64 bytes, r and s"
                assert es256KeyPair().x != pair.x
                """);
    }

    @Test
    void es256SignRefusesAKeyThatIsNotAP256Key() {
        assertTrue(failure("return es256Sign(\"nope\", \"x\")")
                .startsWith("es256Sign(): the private key is not a P-256 key in PKCS#8 PEM"));
        assertEquals("es256Sign(privateKey, text) takes two arguments", failure("return es256Sign(\"k\")"));
    }

    @Test
    void timeoutTakesMillisecondsOrADuration() {
        passes("""
                let a = timeout(40000)
                let b = timeout("40s")
                let c = timeout("500ms")
                let d = timeout("2m")
                let e = timeout("250")
                """);
        assertEquals("timeout() takes milliseconds (timeout(40000)) or a duration like \"40s\", not abc", failure("return timeout(\"abc\")"));
        assertEquals("timeout() takes milliseconds (timeout(40000)) or a duration like \"40s\", not 0", failure("return timeout(0)"));
        assertTrue(failure("return timeout(-5)").endsWith("not -5"));
        // A long text is read once: from each of its spaces again it would take minutes, which no time limit of a script stops
        String spaces = " ".repeat(1_000_000);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertEquals(Duration.ofMillis(5), Builtins.duration(spaces + "5" + spaces + "ms" + spaces));
            assertThrows(RuntimeException.class, () -> Builtins.duration("5" + spaces + "x"));
        });
    }

    @Test
    void readTextReadJsonAndReadCsvReadFilesRelativeToTheScript() throws IOException {
        Files.writeString(dir.resolve("note.txt"), "hello\n");
        Files.writeString(dir.resolve("stock.json"), "[{\"sku\": \"a1\", \"qty\": 2}]");
        passes("""
                assert readText("note.txt") == "hello\\n"
                assert readJson("stock.json")[0].qty == 2
                """);
    }

    @Test
    void readCsvReadsRowsOfStringCells() throws IOException {
        // a byte order mark, CRLF, an empty cell, a quoted line break and no line break at the end
        Files.writeString(dir.resolve("stores.csv"), "﻿code,name,city\r\nA1,,Berlin\r\nB2,\"two\nlines\",\"say \"\"hi\"\"\"");
        assertEquals(List.of(List.of("code", "name", "city"), List.of("A1", "", "Berlin"), List.of("B2", "two\nlines", "say \"hi\"")),
                value("return readCsv(\"stores.csv\")"));
    }

    @Test
    void aFileFunctionWithoutAPathOrAFileSaysWhich() {
        assertEquals("readText(path) needs a path", failure("return readText()"));
        assertTrue(failure("return readText(\"missing.txt\")").startsWith("Cannot read " + dir.resolve("missing.txt")));
        assertTrue(failure("return bytes(\"missing.png\")").startsWith("Cannot read "));
    }

    @Test
    void bytesTakeTheirContentTypeFromTheExtension() throws IOException {
        Map<String, String> types = new java.util.LinkedHashMap<>();
        types.put("a.json", "application/json");
        types.put("a.csv", "text/csv");
        types.put("a.txt", "text/plain; charset=utf-8");
        types.put("a.md", "text/markdown; charset=utf-8");
        types.put("a.svg", "image/svg+xml");
        types.put("a.png", "image/png");
        types.put("a.JPG", "image/jpeg");
        types.put("a.jpeg", "image/jpeg");
        types.put("a.gif", "image/gif");
        types.put("a.webp", "image/webp");
        types.put("a.pdf", "application/pdf");
        types.put("a.zip", "application/zip");
        types.put("a.gz", "application/gzip");
        types.put("a.html", "text/html; charset=utf-8");
        types.put("a.css", "text/css");
        types.put("a.xml", "application/xml");
        types.put("a.yaml", "application/yaml");
        types.put("a.mp3", "audio/mpeg");
        types.put("a.bin", "application/octet-stream");
        types.put("noextension", "application/octet-stream");
        for (Map.Entry<String, String> t : types.entrySet()) {
            Files.write(dir.resolve(t.getKey()), new byte[] {1, 2, 3});
            assertEquals(t.getValue(), value("return bytes(\"" + t.getKey() + "\").contentType"), t.getKey());
        }
        assertEquals("image/x-portable", value("return bytes(\"a.png\", \"image/x-portable\").contentType"), "a type given wins");
    }

    @Test
    void bytesHaveASizeAShaAndTheirBase64() throws IOException {
        byte[] raw = {(byte) 0xff, 0, 1, (byte) 0x80};
        Files.write(dir.resolve("raw.bin"), raw);
        assertEquals(List.of(4, "/wABgA==", 4), value("""
                let b = bytes("raw.bin")
                return [b.size, b.base64, b.length]
                """));
    }

    @Test
    void base64BytesAreTheBytesABase64TextHolds() {
        assertEquals(List.of(2, "application/octet-stream", "+/8="), value("""
                let b = base64Bytes("-_8")
                return [b.size, b.contentType, b.base64]
                """), "the URL-safe alphabet too");
        assertEquals("image/png", value("return base64Bytes(\"iVBORw==\", \"image/png\").contentType"));
        assertTrue(failure("return base64Bytes(\"!!!\")").startsWith("base64Bytes(): not base64: "));
        assertEquals("base64Bytes(): the text is null", failure("return base64Bytes(null)"));
        assertEquals("base64Bytes(text [, type]) needs the base64 text", failure("return base64Bytes()"));
    }

    @Test
    void authenticateTakesAResourceAndAnObject() {
        assertEquals("authenticate(resource, {type, ...}) takes two arguments", failure("authenticate(\"api\")"));
        assertEquals("authenticate: the second argument is an object like {\"type\": \"bearer\", \"token\": t}",
                failure("authenticate(\"api\", \"token\")"));
        assertEquals("Unknown resource 'api'. Available resources: []", failure("authenticate(api, {\"type\": \"bearer\", \"token\": \"t\"})"));
    }

    @Test
    void headersAndFormTakeAnObject() {
        assertEquals("headers() expects an object", failure("return headers(\"Accept: x\")"));
        assertEquals("form() expects an object", failure("return form([1])"));
    }
}
