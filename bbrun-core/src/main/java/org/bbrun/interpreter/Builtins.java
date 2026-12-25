package org.bbrun.interpreter;

import org.bbrun.ast.ExpressionNode;
import org.bbrun.ast.Expressions.IdentifierNode;
import org.bbrun.json.Json;
import org.bbrun.runtime.BinaryBody;
import org.bbrun.runtime.CallOptions;
import org.bbrun.runtime.RequestBody;
import org.bbrun.runtime.RequestHeaders;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The built-in functions beyond the core ones ({@code uuid}, {@code now}, {@code random},
 * {@code randomString}, {@code env}, {@code respond}) and the methods of strings.
 * File paths are relative to the folder of the script that names them.
 */
final class Builtins {

    /** The most bytes {@code unzip()} unpacks from one zip, all entries together. */
    private static final int UNZIP_MOST = 64 << 20;

    private Builtins() {}

    static Object call(Interpreter in, String name, List<ExpressionNode> args) {
        ExecutionContext ctx = in.getContext();
        return switch (name) {
            case "sleep" -> {
                long ms = number(in, args, 0, name).longValue();
                try {
                    Thread.sleep(Math.max(0, ms));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Cancelled while sleeping");
                }
                yield null;
            }
            case "authenticate" -> {
                if (args.size() != 2) throw new RuntimeException("authenticate(resource, {type, ...}) takes two arguments");
                Object target = args.get(0) instanceof IdentifierNode id && !ctx.hasVariable(id.name())
                        ? id.name() : in.evaluate(args.get(0));
                String resource = target instanceof ResourceRef ref ? ref.name() : in.text(target);
                Object auth = in.evaluate(args.get(1));
                if (auth != null && !(auth instanceof Map<?, ?>)) {
                    throw new RuntimeException("authenticate: the second argument is an object like {\"type\": \"bearer\", \"token\": t}");
                }
                if (auth != null) in.write(auth);
                ctx.getResourceContext().authenticate(resource, (Map<?, ?>) auth);
                yield null;
            }
            case "headers" -> new RequestHeaders(stringMap(in, map(in, args, 0, name)));
            case "form" -> {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<?, ?> e : map(in, args, 0, name).entrySet()) {
                    if (e.getValue() == null) continue;
                    if (!sb.isEmpty()) sb.append('&');
                    String field = encode(in, e.getKey()) + '=' + encode(in, e.getValue());
                    in.reserve(2 * ScriptMemory.text(field.length()));
                    sb.append(field);
                }
                yield new RequestBody(sb.toString(), "application/x-www-form-urlencoded");
            }
            case "file" -> {
                Path file = path(in, args, name);
                String type = args.size() > 1 ? in.text(in.evaluate(args.get(1))) : contentType(file);
                yield new RequestBody(read(in, file), type);
            }
            case "bytes" -> {
                Path file = path(in, args, name);
                String type = args.size() > 1 ? in.text(in.evaluate(args.get(1))) : contentType(file);
                try {
                    in.reserve(Files.size(file));
                    yield new BinaryBody(Files.readAllBytes(file), type);
                } catch (IOException e) {
                    throw new RuntimeException("Cannot read " + file + ": " + e.getMessage(), e);
                }
            }
            case "base64Bytes" -> {
                if (args.isEmpty()) throw new RuntimeException("base64Bytes(text [, type]) needs the base64 text");
                Object text = in.evaluate(args.get(0));
                if (text == null) throw new RuntimeException("base64Bytes(): the text is null");
                in.reserve(2 * ScriptMemory.text(length(text)));
                String b64 = in.text(text).replaceAll("\\s", "");
                byte[] decoded;
                try {
                    decoded = b64.contains("-") || b64.contains("_")
                            ? java.util.Base64.getUrlDecoder().decode(b64.replace("=", ""))
                            : java.util.Base64.getDecoder().decode(b64);
                } catch (IllegalArgumentException e) {
                    throw new RuntimeException("base64Bytes(): not base64: " + e.getMessage());
                }
                String type = args.size() > 1 ? in.text(in.evaluate(args.get(1))) : "application/octet-stream";
                yield new BinaryBody(decoded, type);
            }
            case "timeout" -> {
                Object v = args.isEmpty() ? null : in.evaluate(args.get(0));
                yield new CallOptions(duration(v));
            }
            case "readText" -> read(in, path(in, args, name));
            case "readJson" -> in.parseJson(read(in, path(in, args, name)));
            case "readCsv" -> csv(in, read(in, path(in, args, name)));
            case "parseJson" -> {
                Object text = in.evaluate(args.get(0));
                yield text == null ? null : in.parseJson(in.text(text));
            }
            case "toJson" -> {
                Object v = args.isEmpty() ? null : in.evaluate(args.get(0));
                in.write(v);
                yield Json.write(v);
            }
            case "keys" -> {
                Map<?, ?> m = map(in, args, 0, name);
                in.reserve(ScriptMemory.list(m.size()));
                yield new ArrayList<>(m.keySet().stream().map(String::valueOf).toList());
            }
            case "pluck" -> {
                List<?> items = list(in, args, 0, name);
                in.reserve(ScriptMemory.list(items.size()));
                List<Object> out = new ArrayList<>();
                String field = null;
                for (Object item : items) {
                    if (field == null && item instanceof Map<?, ?>) field = in.text(in.evaluate(args.get(1)));
                    out.add(item instanceof Map<?, ?> m ? m.get(field) : null);
                }
                yield out;
            }
            case "find" -> {
                if (args.size() != 3) throw new RuntimeException("find(list, field, value) takes three arguments");
                String field = in.text(in.evaluate(args.get(1)));
                Object value = in.evaluate(args.get(2));
                Object found = null;
                for (Object item : list(in, args, 0, name)) {
                    in.checkCancelled();
                    if (item instanceof Map<?, ?> m && in.same(m.get(field), value)) {
                        found = item;
                        break;
                    }
                }
                yield found;
            }
            case "base64Decode" -> {
                // standard or URL-safe alphabet, with or without padding
                Object encoded = in.evaluate(args.get(0));
                in.reserve(ScriptMemory.text(2 * length(encoded)));
                String text = in.text(encoded).replace("=", "").replace('+', '-').replace('/', '_');
                yield new String(java.util.Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8);
            }
            case "base64Encode" -> {
                byte[] bytes = utf8(in, in.evaluate(args.get(0)));
                in.reserve(ScriptMemory.text(bytes.length * 4L / 3 + 4));
                yield java.util.Base64.getEncoder().encodeToString(bytes);
            }
            case "jwtClaims" -> {
                String jwt = in.text(in.evaluate(args.get(0)));
                int from = jwt.indexOf('.') + 1;
                int to = jwt.indexOf('.', from);
                if (from == 0 || from == jwt.length() || to == from) throw new RuntimeException("jwtClaims(): not a JWT");
                in.reserve(2 * ScriptMemory.text(jwt.length()));
                String claims = jwt.substring(from, to < 0 ? jwt.length() : to).replace("=", "");
                yield in.parseJson(new String(java.util.Base64.getUrlDecoder().decode(claims), StandardCharsets.UTF_8));
            }
            case "unzip" -> {
                // A zip's entries by name, each as UTF-8 text: what an export or a download holds
                if (args.isEmpty()) throw new RuntimeException("unzip(bytes) needs the zip: response.bytes, or bytes(path)");
                Object v = in.evaluate(args.get(0));
                if (v == null) throw new RuntimeException("unzip(): the zip is null");
                byte[] zip;
                if (v instanceof BinaryBody b) {
                    zip = b.bytes();
                } else {
                    try {
                        in.reserve(2 * ScriptMemory.text(length(v)));
                        zip = java.util.Base64.getDecoder().decode(in.text(v).replaceAll("\\s", ""));
                    } catch (IllegalArgumentException e) {
                        throw new RuntimeException("unzip(): neither bytes nor base64: " + e.getMessage());
                    }
                }
                Map<String, Object> entries = new LinkedHashMap<>();
                long total = 0;
                try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
                    for (java.util.zip.ZipEntry e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                        if (e.isDirectory()) continue;
                        byte[] content = unzipped(in, z);
                        total += content.length;
                        if (total > UNZIP_MOST) throw new RuntimeException("unzip(): the zip holds more than " + (UNZIP_MOST >> 20) + " MiB");
                        in.reserve(80 + ScriptMemory.text(e.getName().length()) + ScriptMemory.text(content.length));
                        entries.put(e.getName(), new String(content, StandardCharsets.UTF_8));
                    }
                } catch (IOException e) {
                    throw new RuntimeException("unzip(): not a zip: " + e.getMessage());
                }
                if (entries.isEmpty() && (zip.length < 4 || zip[0] != 'P' || zip[1] != 'K')) throw new RuntimeException("unzip(): not a zip");
                yield entries;
            }
            case "sha256Hex" -> {
                Object v = in.evaluate(args.get(0));
                if (v instanceof BinaryBody b) yield b.sha256();
                yield java.util.HexFormat.of().formatHex(sha256(utf8(in, v)));
            }
            case "es256KeyPair" -> es256KeyPair();
            case "es256Sign" -> {
                if (args.size() != 2) throw new RuntimeException("es256Sign(privateKey, text) takes two arguments");
                String key = in.text(in.evaluate(args.get(0)));
                String text = in.text(in.evaluate(args.get(1)));
                in.reserve(2 * ScriptMemory.text(key.length()) + ScriptMemory.text(2L * text.length()));
                yield es256Sign(key, text);
            }
            case "urlEncode" -> encode(in, in.evaluate(args.get(0)));
            case "urlParam" -> {
                if (args.size() != 2) throw new RuntimeException("urlParam(url, name) takes two arguments");
                Object url = in.evaluate(args.get(0));
                String wanted = in.text(in.evaluate(args.get(1)));
                if (url == null) yield null;
                in.reserve(2 * ScriptMemory.text(length(url)));
                yield queryParam(in, in.text(url), wanted);
            }
            default -> throw new RuntimeException("Unknown function " + name + "()");
        };
    }

    /** The characters of a text, 0 for anything else. */
    private static long length(Object value) {
        return value instanceof String s ? s.length() : 0;
    }

    private static byte[] utf8(Interpreter in, Object value) {
        String text = in.text(value);
        in.reserve(3L * text.length());
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** One entry of a zip: what it holds is not known before it is read. */
    private static byte[] unzipped(Interpreter in, java.util.zip.ZipInputStream z) throws IOException {
        java.io.ByteArrayOutputStream content = new java.io.ByteArrayOutputStream();
        byte[] part;
        while (content.size() <= UNZIP_MOST && (part = z.readNBytes(1 << 16)).length > 0) {
            in.reserve(3L * part.length); // the buffer grows by twice, then is copied
            content.write(part, 0, part.length);
        }
        return content.toByteArray();
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A new P-256 key pair: {@code privateKey} (PKCS#8, PEM), {@code publicKey} (X.509, PEM), and the
     * public point as protocols send it, base64url: {@code x}, {@code y} (a JWK's) and {@code point}
     * (uncompressed, {@code 04 || x || y}).
     */
    private static Map<String, Object> es256KeyPair() {
        try {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            java.security.KeyPair pair = g.generateKeyPair();
            java.security.interfaces.ECPublicKey pub = (java.security.interfaces.ECPublicKey) pair.getPublic();
            byte[] x = unsigned(pub.getW().getAffineX(), 32);
            byte[] y = unsigned(pub.getW().getAffineY(), 32);
            byte[] point = new byte[65];
            point[0] = 4;
            System.arraycopy(x, 0, point, 1, 32);
            System.arraycopy(y, 0, point, 33, 32);
            java.util.Base64.Encoder b64url = java.util.Base64.getUrlEncoder().withoutPadding();
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("privateKey", pem("PRIVATE KEY", pair.getPrivate().getEncoded()));
            out.put("publicKey", pem("PUBLIC KEY", pub.getEncoded()));
            out.put("x", b64url.encodeToString(x));
            out.put("y", b64url.encodeToString(y));
            out.put("point", b64url.encodeToString(point));
            return out;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** ECDSA P-256 with SHA-256 of {@code text}, as {@code r || s} (64 bytes, as JWS's ES256), base64url without padding. */
    private static String es256Sign(String privateKeyPem, String text) {
        try {
            String b64 = privateKeyPem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            java.security.PrivateKey key = java.security.KeyFactory.getInstance("EC")
                    .generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(b64)));
            java.security.Signature sig = java.security.Signature.getInstance("SHA256withECDSAinP1363Format");
            sig.initSign(key);
            sig.update(text.getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
        } catch (IllegalArgumentException | java.security.GeneralSecurityException e) {
            throw new RuntimeException("es256Sign(): the private key is not a P-256 key in PKCS#8 PEM (" + e.getMessage() + ")");
        }
    }

    private static byte[] unsigned(java.math.BigInteger n, int size) {
        byte[] raw = n.toByteArray();
        byte[] out = new byte[size];
        int copy = Math.min(raw.length, size);
        System.arraycopy(raw, raw.length - copy, out, size - copy, copy);
        return out;
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + java.util.Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    static Object stringMethod(Interpreter in, String s, String method, List<Object> a, int line) {
        a.replaceAll(v -> v == null || v instanceof Number ? v : in.text(v));
        return switch (method) {
            case "toLowerCase", "toUpperCase", "trim" -> {
                in.reserve(ScriptMemory.text(s.length()));
                yield switch (method) {
                    case "toLowerCase" -> changeCase(in, s, part -> part.toLowerCase(Locale.ROOT));
                    case "toUpperCase" -> changeCase(in, s, part -> part.toUpperCase(Locale.ROOT));
                    default -> s.trim();
                };
            }
            case "length" -> s.length();
            case "startsWith" -> s.startsWith(arg(a, 0, method));
            case "endsWith" -> s.endsWith(arg(a, 0, method));
            case "contains" -> new TextSearch(in, arg(a, 0, method)).next(s, 0) >= 0;
            case "indexOf" -> new TextSearch(in, arg(a, 0, method)).next(s, 0);
            case "replace" -> {
                String what = arg(a, 0, method);
                String by = arg(a, 1, method);
                TextSearch search = new TextSearch(in, what);
                in.reserve(ScriptMemory.text(s.length() + Math.max(0L, (long) by.length() - what.length()) * times(s, what, search)));
                if (what.isEmpty()) yield s.replace(what, by);
                StringBuilder out = new StringBuilder(s.length());
                int from = 0;
                for (int i = search.next(s, 0); i >= 0; i = search.next(s, from)) {
                    out.append(s, from, i).append(by);
                    from = i + what.length();
                }
                yield from == 0 ? s : out.append(s, from, s.length()).toString();
            }
            case "split" -> {
                String by = arg(a, 0, method);
                TextSearch search = new TextSearch(in, by);
                long count = times(s, by, search) + 1;
                in.reserve(2 * ScriptMemory.list(count) + count * ScriptMemory.text(0) + 2L * s.length());
                List<Object> parts = new ArrayList<>();
                if (by.isEmpty()) {
                    // each character, and what is after the last one: nothing
                    for (int i = 0; i < s.length(); i++) parts.add(s.substring(i, i + 1));
                    parts.add("");
                    yield parts;
                }
                int from = 0;
                for (int i = search.next(s, 0); i >= 0; i = search.next(s, from)) {
                    parts.add(s.substring(from, i));
                    from = i + by.length();
                }
                parts.add(s.substring(from));
                yield parts;
            }
            case "substring" -> {
                in.reserve(ScriptMemory.text(s.length()));
                int from = ((Number) a.get(0)).intValue();
                yield a.size() > 1 ? s.substring(from, ((Number) a.get(1)).intValue()) : s.substring(from);
            }
            default -> throw new RuntimeException("No method " + method + "() on a string at line " + line);
        };
    }

    /** The characters Java changes the case of at once. */
    private static final int CASE_PART = 256;

    /**
     * {@code toLowerCase} or {@code toUpperCase}, part by part. Java moves the rest of a text after each
     * character that becomes two, and looks for the words of all of it at each sigma, whose lower case
     * is another at the end of a word: a million of them took it hours. A part ends after a space, so
     * it ends no word, but one longer than a part.
     */
    private static String changeCase(Interpreter in, String s, java.util.function.UnaryOperator<String> change) {
        if (s.length() <= CASE_PART) return change.apply(s);
        StringBuilder out = new StringBuilder(s.length());
        for (int from = 0, to; from < s.length(); from = to) {
            in.checkCancelled();
            to = Math.min(s.length(), from + CASE_PART);
            if (to < s.length()) {
                int space = to - 1;
                while (space > from && s.charAt(space) != ' ' && s.charAt(space) != '\n') space--;
                if (space > from) to = space + 1;
                else if (Character.isHighSurrogate(s.charAt(to - 1))) to--;
            }
            String part = change.apply(s.substring(from, to));
            in.reserve(2L * Math.max(0, part.length() - (to - from)));
            out.append(part);
        }
        return out.toString();
    }

    /** How often {@code what} stands in {@code s}: nothing stands around each character. */
    private static long times(String s, String what, TextSearch search) {
        if (what.isEmpty()) return s.length() + 1L;
        long times = 0;
        for (int i = search.next(s, 0); i >= 0; i = search.next(s, i + what.length())) times++;
        return times;
    }

    private static String arg(List<Object> a, int i, String method) {
        if (a.size() <= i || a.get(i) == null) {
            throw new RuntimeException(method + "() needs " + (i + 1) + " argument(s)");
        }
        return String.valueOf(a.get(i));
    }

    private static Number number(Interpreter in, List<ExpressionNode> args, int i, String fn) {
        Object v = args.size() > i ? in.evaluate(args.get(i)) : null;
        if (!(v instanceof Number n)) throw new RuntimeException(fn + "() expects a number");
        return n;
    }

    private static Map<?, ?> map(Interpreter in, List<ExpressionNode> args, int i, String fn) {
        Object v = args.size() > i ? in.evaluate(args.get(i)) : null;
        if (!(v instanceof Map<?, ?> m)) throw new RuntimeException(fn + "() expects an object");
        return m;
    }

    private static List<?> list(Interpreter in, List<ExpressionNode> args, int i, String fn) {
        Object v = args.size() > i ? in.evaluate(args.get(i)) : null;
        if (v == null) return List.of();
        if (!(v instanceof List<?> l)) throw new RuntimeException(fn + "() expects a list, not " + Interpreter.describe(v));
        return l;
    }

    private static Map<String, String> stringMap(Interpreter in, Map<?, ?> m) {
        in.reserve(ScriptMemory.object(m.size()));
        Map<String, String> out = new LinkedHashMap<>();
        m.forEach((k, v) -> {
            if (v != null) out.put(in.text(k), in.text(v));
        });
        return out;
    }

    private static Path path(Interpreter in, List<ExpressionNode> args, String fn) {
        if (args.isEmpty()) throw new RuntimeException(fn + "(path) needs a path");
        return in.getContext().file(in.text(in.evaluate(args.get(0))), fn);
    }

    private static String read(Interpreter in, Path file) {
        try {
            in.reserve(ScriptMemory.text(Files.size(file)));
            return Files.readString(file);
        } catch (IOException e) {
            throw new RuntimeException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    /** A timeout as a script writes it: a number of milliseconds, or "500ms", "30s", "2m". */
    static java.time.Duration duration(Object v) {
        if (v instanceof Number n && n.longValue() > 0) return java.time.Duration.ofMillis(n.longValue());
        if (v instanceof String s) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(ms|s|m)?").matcher(s.trim());
            if (m.matches() && Long.parseLong(m.group(1)) > 0) {
                long n = Long.parseLong(m.group(1));
                String unit = m.group(2) == null ? "ms" : m.group(2);
                return switch (unit) {
                    case "s" -> java.time.Duration.ofSeconds(n);
                    case "m" -> java.time.Duration.ofMinutes(n);
                    default -> java.time.Duration.ofMillis(n);
                };
            }
        }
        throw new RuntimeException("timeout() takes milliseconds (timeout(40000)) or a duration like \"40s\", not "
                + (v == null || v instanceof Number || v instanceof String s && s.length() <= 100 ? v : Interpreter.describe(v)));
    }

    private static String encode(Interpreter in, Object value) {
        String s = in.text(value);
        long encoded = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // a letter or a digit stays; a byte takes three characters, a character three bytes at most
            encoded += c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' ? 1 : c < 0x80 ? 3 : c < 0x800 ? 6 : 9;
        }
        in.reserve(2 * ScriptMemory.text(encoded));
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String queryParam(Interpreter in, String url, String name) {
        String query = url;
        int q = url.indexOf('?');
        if (q >= 0) query = url.substring(q + 1);
        else if (url.contains("://")) query = URI.create(url).getRawQuery();
        if (query == null) return null;
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        for (int from = 0, to; from == 0 || from < query.length(); from = to + 1) {
            in.checkCancelled();
            to = query.indexOf('&', from);
            if (to < 0) to = query.length();
            String pair = query.substring(from, to);
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, StandardCharsets.UTF_8);
            if (key.equals(name)) {
                return eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }

    static String contentType(Path file) {
        String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
        String ext = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1) : "";
        return switch (ext) {
            case "json" -> "application/json";
            case "csv" -> "text/csv";
            case "txt", "properties" -> "text/plain; charset=utf-8";
            case "md" -> "text/markdown; charset=utf-8";
            case "svg" -> "image/svg+xml";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "avif" -> "image/avif";
            case "ico" -> "image/x-icon";
            case "pdf" -> "application/pdf";
            case "zip" -> "application/zip";
            case "gz" -> "application/gzip";
            case "mp4" -> "video/mp4";
            case "mp3" -> "audio/mpeg";
            case "woff2" -> "font/woff2";
            case "html", "htm" -> "text/html; charset=utf-8";
            case "css" -> "text/css";
            case "xml" -> "application/xml";
            case "yaml", "yml" -> "application/yaml";
            default -> "application/octet-stream";
        };
    }

    /** RFC 4180 CSV: rows of string cells; quoted cells may hold commas, quotes ("") and line breaks. */
    static List<List<String>> csv(Interpreter in, String text) {
        long cells = 0;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == ',' || text.charAt(i) == '\n' || text.charAt(i) == '\r') cells++;
        in.reserve(ScriptMemory.text(text.length()) + cells * (ScriptMemory.text(0) + ScriptMemory.list(1)));
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        int i = 0;
        if (text.startsWith("﻿")) i = 1;
        for (; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                cell.append(c);
            }
        }
        if (!cell.isEmpty() || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }
}
