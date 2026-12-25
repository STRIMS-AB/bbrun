package org.bbrun.runtime;

import org.bbrun.config.ConfigurationException;
import org.bbrun.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A member's sign-in in the browser, for a resource that answers 401: OAuth 2.0 for programs on
 * the member's own computer (RFC 8252), as the Model Context Protocol has it. The resource's
 * {@code WWW-Authenticate} names its metadata (RFC 9728), which names the authorization server;
 * its metadata (RFC 8414) gives the endpoints. bbrun registers itself there (RFC 7591) unless the
 * script gives a {@code clientId}, opens the browser at the sign-in page with a PKCE challenge
 * (RFC 7636) and the resource it wants a token for (RFC 8707), and takes the code on
 * {@code http://127.0.0.1:<port>/callback}.
 *
 * <p>One sign-in per resource and run of bbrun: the token, and a refresh token when the server
 * gives one, are kept for the run, so many scripts and threads share them. The registration is
 * kept per authorization server, so the member who allowed bbrun once is usually not asked again
 * for the next resource: the browser comes straight back.
 *
 * <p>Settings, from {@code authenticate(r, {type: "oauth", ...})}: {@code clientId},
 * {@code clientName} (for the registration; default {@code bbrun}), {@code scope} (default the
 * one the resource's 401 names).
 */
public final class OAuthSignIn {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern PARAM = Pattern.compile("(?<!\\w)(\\w+)=\"([^\"]*)\"");
    private static final Duration WAIT = Duration.ofMinutes(5);

    /** A token for a resource indicator, and how to renew it. */
    private record Grant(String accessToken, String refreshToken, String tokenEndpoint, String clientId, String resource) {}

    private static final Map<String, Grant> GRANTS = new ConcurrentHashMap<>();
    private static final Map<String, String> CLIENTS = new ConcurrentHashMap<>();

    /** Opens the sign-in page; tests answer it themselves. */
    private static volatile Consumer<String> browser = OAuthSignIn::openBrowser;

    private OAuthSignIn() {}

    /** Puts another way of opening the sign-in page in place (tests); null restores the system's browser. */
    public static void useBrowser(Consumer<String> opener) {
        browser = opener != null ? opener : OAuthSignIn::openBrowser;
    }

    /** Forgets every token and registration (tests). */
    public static void forget() {
        GRANTS.clear();
        CLIENTS.clear();
    }

    /**
     * A token for the resource at {@code baseUrl}, which answered 401 with {@code challenge}:
     * the one kept for it unless that is {@code rejected} (the token the 401 refused), then a
     * renewed one, then a new sign-in.
     */
    static synchronized String token(String baseUrl, String challenge, String rejected, Map<String, Object> settings) {
        Map<String, String> params = new HashMap<>();
        if (challenge != null) {
            Matcher m = PARAM.matcher(challenge);
            while (m.find()) params.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2));
        }
        try {
            String metadataUrl = params.getOrDefault("resource_metadata", protectedResourceMetadata(baseUrl));
            Map<String, Object> resourceMeta = getJson(metadataUrl, "the resource's metadata");
            String resource = text(resourceMeta.get("resource"), baseUrl);
            Grant kept = GRANTS.get(resource);
            if (kept != null && !kept.accessToken().equals(rejected)) return kept.accessToken();
            if (kept != null && kept.refreshToken() != null) {
                Grant renewed = renew(kept);
                if (renewed != null) {
                    GRANTS.put(resource, renewed);
                    return renewed.accessToken();
                }
            }
            Grant fresh = signIn(resourceMeta, resource, settings, params.get("scope"));
            GRANTS.put(resource, fresh);
            return fresh.accessToken();
        } catch (IOException e) {
            throw new ConfigurationException("oauth sign-in for " + baseUrl + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfigurationException("oauth sign-in for " + baseUrl + " was interrupted");
        }
    }

    /** RFC 9728: {@code https://host/.well-known/oauth-protected-resource/path}. */
    static String protectedResourceMetadata(String baseUrl) {
        URI u = URI.create(baseUrl);
        String path = u.getRawPath() == null || u.getRawPath().equals("/") ? "" : u.getRawPath();
        return u.getScheme() + "://" + u.getRawAuthority() + "/.well-known/oauth-protected-resource" + path;
    }

    private static Grant signIn(Map<String, Object> resourceMeta, String resource, Map<String, Object> settings, String askedScope)
            throws IOException, InterruptedException {
        if (!(resourceMeta.get("authorization_servers") instanceof java.util.List<?> servers) || servers.isEmpty()) {
            throw new IOException("the resource's metadata names no authorization server");
        }
        URI issuer = URI.create(String.valueOf(servers.getFirst()));
        String issuerPath = issuer.getRawPath() == null || issuer.getRawPath().equals("/") ? "" : issuer.getRawPath();
        String origin = issuer.getScheme() + "://" + issuer.getRawAuthority();
        Map<String, Object> server;
        try {
            server = getJson(origin + "/.well-known/oauth-authorization-server" + issuerPath, "the authorization server's metadata");
        } catch (IOException notThere) {
            server = getJson(issuer.toString().replaceAll("/$", "") + "/.well-known/openid-configuration", "the authorization server's metadata");
        }
        String authorize = text(server.get("authorization_endpoint"), null);
        String tokenEndpoint = text(server.get("token_endpoint"), null);
        if (authorize == null || tokenEndpoint == null) throw new IOException("the authorization server names no authorization or token endpoint");

        try (ServerSocket back = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            String redirect = "http://127.0.0.1:" + back.getLocalPort() + "/callback";
            String clientId = settings.get("clientId") != null ? String.valueOf(settings.get("clientId"))
                    : register(server, text(settings.get("clientName"), "bbrun"));
            String verifier = random(32);
            String state = random(16);
            String scope = text(settings.get("scope"), askedScope);
            Map<String, String> query = new LinkedHashMap<>();
            query.put("response_type", "code");
            query.put("client_id", clientId);
            query.put("redirect_uri", redirect);
            if (scope != null) query.put("scope", scope);
            query.put("state", state);
            query.put("code_challenge", challenge(verifier));
            query.put("code_challenge_method", "S256");
            query.put("resource", resource);
            String address = authorize + (authorize.contains("?") ? "&" : "?") + form(query);

            System.err.println("Sign in for " + resource + " in the browser (it opens by itself): " + address);
            browser.accept(address);
            Map<String, String> answer = waitForCode(back);
            if (!state.equals(answer.get("state"))) throw new IOException("the sign-in's answer is not this sign-in's (state)");
            if (answer.get("code") == null) {
                throw new IOException("the sign-in answered " + answer.getOrDefault("error", "no code")
                        + (answer.get("error_description") != null ? ": " + answer.get("error_description") : ""));
            }
            Map<String, String> exchange = new LinkedHashMap<>();
            exchange.put("grant_type", "authorization_code");
            exchange.put("code", answer.get("code"));
            exchange.put("redirect_uri", redirect);
            exchange.put("code_verifier", verifier);
            exchange.put("client_id", clientId);
            exchange.put("resource", resource);
            Map<String, Object> got = postForm(tokenEndpoint, exchange);
            String access = text(got.get("access_token"), null);
            if (access == null) throw new IOException("the token endpoint gave no token: " + text(got.get("error_description"), text(got.get("error"), "")));
            return new Grant(access, text(got.get("refresh_token"), null), tokenEndpoint, clientId, resource);
        }
    }

    /** A new token from the refresh token, or null when the server refuses it. */
    private static Grant renew(Grant kept) throws InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", kept.refreshToken());
        form.put("client_id", kept.clientId());
        form.put("resource", kept.resource());
        try {
            Map<String, Object> got = postForm(kept.tokenEndpoint(), form);
            String access = text(got.get("access_token"), null);
            if (access == null) return null;
            return new Grant(access, text(got.get("refresh_token"), kept.refreshToken()), kept.tokenEndpoint(), kept.clientId(), kept.resource());
        } catch (IOException refused) {
            return null;
        }
    }

    /** RFC 7591: a public client whose answers come back to this computer; once per authorization server. */
    private static String register(Map<String, Object> server, String name) throws IOException, InterruptedException {
        String endpoint = text(server.get("registration_endpoint"), null);
        if (endpoint == null) throw new IOException("the authorization server takes no registration: give authenticate(...) a clientId");
        String known = CLIENTS.get(endpoint);
        if (known != null) return known;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("client_name", name);
        body.put("redirect_uris", java.util.List.of("http://127.0.0.1/callback"));
        body.put("token_endpoint_auth_method", "none");
        body.put("grant_types", java.util.List.of("authorization_code", "refresh_token"));
        body.put("response_types", java.util.List.of("code"));
        HttpResponse<String> made = HTTP.send(HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(), HttpResponse.BodyHandlers.ofString());
        if (made.statusCode() / 100 != 2) throw new IOException("the registration answered " + made.statusCode() + ": " + made.body());
        String id = text(Json.parseObject(made.body()).get("client_id"), null);
        if (id == null) throw new IOException("the registration gave no client_id");
        CLIENTS.put(endpoint, id);
        return id;
    }

    /** The query of the one request the browser sends back to {@code /callback}; answers it with a line to close the tab. */
    private static Map<String, String> waitForCode(ServerSocket back) throws IOException {
        long until = System.nanoTime() + WAIT.toNanos();
        while (true) {
            long left = (until - System.nanoTime()) / 1_000_000;
            if (left <= 0) throw new IOException("no answer from the sign-in within " + WAIT.toMinutes() + " minutes");
            back.setSoTimeout((int) Math.min(Integer.MAX_VALUE, left));
            try (Socket s = back.accept()) {
                s.setSoTimeout(10_000);
                String line = firstLine(s.getInputStream());
                String target = line.split(" ").length > 1 ? line.split(" ")[1] : "";
                boolean ours = target.startsWith("/callback");
                String text = ours ? "Signed in. You can close this tab and go back to bbrun." : "Not found";
                byte[] body = text.getBytes(StandardCharsets.UTF_8);
                OutputStream out = s.getOutputStream();
                out.write(((ours ? "HTTP/1.1 200 OK" : "HTTP/1.1 404 Not Found") + "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                        + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
                if (!ours) continue;
                Map<String, String> query = new HashMap<>();
                int q = target.indexOf('?');
                if (q >= 0) {
                    for (String pair : target.substring(q + 1).split("&")) {
                        int eq = pair.indexOf('=');
                        if (eq <= 0) continue;
                        query.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                                URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                    }
                }
                return query;
            } catch (SocketTimeoutException timeout) {
                throw new IOException("no answer from the sign-in within " + WAIT.toMinutes() + " minutes");
            }
        }
    }

    private static String firstLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n' && line.length() < 8192) {
            if (c != '\r') line.append((char) c);
        }
        return line.toString();
    }

    private static Map<String, Object> getJson(String url, String what) throws IOException, InterruptedException {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException(what + " at " + url + " answered " + r.statusCode());
        return Json.parseObject(r.body());
    }

    private static Map<String, Object> postForm(String url, Map<String, String> form) throws IOException, InterruptedException {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form(form))).build(), HttpResponse.BodyHandlers.ofString());
        Map<String, Object> body;
        try {
            body = Json.parseObject(r.body());
        } catch (RuntimeException notJson) {
            body = Map.of();
        }
        if (r.statusCode() / 100 != 2) {
            throw new IOException("the token endpoint answered " + r.statusCode() + " " + text(body.get("error_description"), text(body.get("error"), "")));
        }
        return body;
    }

    private static String form(Map<String, String> values) {
        StringBuilder out = new StringBuilder();
        values.forEach((k, v) -> {
            if (!out.isEmpty()) out.append('&');
            out.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
        return out.toString();
    }

    private static String challenge(String verifier) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    /** The system's browser: open on macOS, xdg-open elsewhere, the address printed in any case. */
    private static void openBrowser(String address) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String[] command = os.contains("mac") ? new String[] {"open", address}
                : os.contains("win") ? new String[] {"rundll32", "url.dll,FileProtocolHandler", address}
                : new String[] {"xdg-open", address};
        try {
            new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            System.err.println("Open the address above in a browser: " + e.getMessage());
        }
    }
}
