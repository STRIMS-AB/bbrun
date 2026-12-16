package org.bbrun.runtime;

import org.bbrun.config.ConfigurationException;
import org.bbrun.config.EnvironmentConfig;
import org.bbrun.config.ResourceDefinition;
import dev.iconn.api.Resource;
import dev.iconn.api.ResourceManager;
import dev.iconn.core.DefaultResourceManager;

import java.nio.file.Path;
import java.util.*;

public class ResourceContext implements AutoCloseable {

    private final EnvironmentConfig environment;
    private final ResourceManager resourceManager;
    private final Map<String, ResourceHandler> handlers;
    private final Map<String, Map<String, String>> credentials = new HashMap<>();
    /** The resources whose sign-in authenticate(..., {type: oauth}) left to the first 401: their settings. */
    private final Map<String, Map<String, Object>> oauth = new HashMap<>();
    /** False for a {@link #view()}: the connections are its owner's, which closes them. */
    private final boolean owner;
    private HostAccess host = HostAccess.OPEN;

    public ResourceContext(EnvironmentConfig environment) {
        this(environment, null);
    }

    public ResourceContext(EnvironmentConfig environment, Path baseDir) {
        this.environment = environment;
        this.handlers = new LinkedHashMap<>();
        this.owner = true;

        Map<String, dev.iconn.api.ResourceDefinition> iconnDefs = new LinkedHashMap<>();
        if (environment != null && environment.resources() != null) {
            environment.resources().forEach((name, def) -> {
                String type = def.resolvedType();
                if ("mock".equals(type)) {
                    ResourceHandler handler = def.mockKind().equals("http")
                            ? new MockResourceHandler(def)
                            : new RoutedMockResourceHandler(def);
                    if (handler instanceof ResourceContextAware aware) {
                        aware.attachResourceContext(this);
                    }
                    handlers.put(name, handler);
                } else {
                    iconnDefs.put(name, def.toIconnDefinition(baseDir));
                }
            });
        }

        DefaultResourceManager defaultMgr = new DefaultResourceManager(iconnDefs);
        if (!iconnDefs.isEmpty()) {
            try {
                defaultMgr.start();
            } catch (dev.iconn.api.MissingLibraryException missing) {
                throw new org.bbrun.config.MissingLibraryException(missing.getMessage(), missing.artifacts(), missing);
            }
        }
        this.resourceManager = defaultMgr;

        if (environment != null && environment.resources() != null) {
            environment.resources().forEach((name, def) -> {
                if (!handlers.containsKey(name)) {
                    Resource res = defaultMgr.get(name);
                    IconnResourceHandler handler = new IconnResourceHandler(def, res);
                    handler.attachResourceContext(this);
                    handlers.put(name, handler);
                }
            });
        }
    }

    /** A view of {@code base}: its resources and their connections, with credentials of its own. */
    private ResourceContext(ResourceContext base) {
        this.environment = base.environment;
        this.resourceManager = base.resourceManager;
        this.handlers = base.handlers;
        this.host = base.host;
        this.owner = false;
    }

    /**
     * The same resources on the same connections, with credentials of their own: one run of a
     * load test among many at once. Closing a view keeps the connections; its owner closes them.
     */
    public ResourceContext view() {
        return new ResourceContext(this);
    }

    /** What scripts run with these resources may see of the machine (mock handler scripts too). */
    public HostAccess host() {
        return host;
    }

    public void setHost(HostAccess host) {
        this.host = host != null ? host : HostAccess.OPEN;
    }

    public ResourceManager getResourceManager() {
        return resourceManager;
    }

    public EnvironmentConfig getEnvironment() {
        return environment;
    }

    public ResourceHandler getHandler(String resourceName) {
        if (resourceName == null || resourceName.isBlank()) {
            throw new ConfigurationException(
                    "Resource calls must target an explicit resource: use '<resource>.<op>(...)' or '<verb> <resource>.\"/path\"'");
        }
        ResourceHandler handler = handlers.get(resourceName);
        if (handler == null) {
            throw new ConfigurationException("Unknown resource '" + resourceName + "'. Available resources: " + handlers.keySet());
        }
        return handler;
    }

    public ResponseObject invoke(String resourceName, String operation, List<Object> args, Map<String, String> headers) {
        ResourceHandler handler = getHandler(resourceName);
        if ("websocket".equalsIgnoreCase(operation) && !(handler instanceof IconnResourceHandler)) {
            throw new ConfigurationException("Resource '" + resourceName + "' cannot open a WebSocket: only an HTTP service can (a resource with a baseUrl)");
        }
        Map<String, String> sent = new LinkedHashMap<>();
        if (headers != null) sent.putAll(headers);
        // What authenticate(...) set goes to the resource's own origin only, never to an address an answer handed back
        boolean elsewhere = !args.isEmpty() && args.get(0) instanceof String target
                && dev.iconn.api.http.HttpResource.isAbsolute(target)
                && !sameOrigin(handler.getDefinition().baseUrl(), target);
        if (!elsewhere) sent.putAll(credentials.getOrDefault(resourceName, Map.of()));
        CallOptions options = CallOptions.NONE;
        boolean binaryOnTheWire = handler instanceof IconnResourceHandler;
        List<Object> plain = new ArrayList<>(args.size());
        for (Object arg : args) {
            if (arg instanceof RequestHeaders h) {
                sent.putAll(h.values());
            } else if (arg instanceof CallOptions o) {
                options = options.with(o);
            } else if (arg instanceof RequestBody b) {
                if (b.contentType() != null) sent.put("Content-Type", b.contentType());
                plain.add(b.content());
            } else if (arg instanceof BinaryBody b) {
                if (b.contentType() != null) sent.put("Content-Type", b.contentType());
                // A mock reads the bytes as base64 text; a real service gets them as they are
                plain.add(binaryOnTheWire ? b : b.base64());
            } else {
                plain.add(arg);
            }
        }
        ResponseObject response = handler.execute(operation, plain, sent.isEmpty() ? null : sent, options);
        Map<String, Object> signIn = oauth.get(resourceName);
        if (response.status() == 401 && signIn != null && !elsewhere) {
            // The resource says where to sign in: the member signs in in the browser, the call goes again with the token
            String used = credentials.getOrDefault(resourceName, Map.of()).get("Authorization");
            String rejected = used == null ? null : used.substring(used.indexOf(' ') + 1);
            // Twice at most: the token kept from an earlier sign-in may be refused too, then it is renewed
            for (int attempt = 0; attempt < 2 && response.status() == 401; attempt++) {
                String token = OAuthSignIn.token(handler.getDefinition().baseUrl(), response.headers().get("WWW-Authenticate"),
                        rejected, signIn);
                if (token.equals(rejected)) break;
                credentials.computeIfAbsent(resourceName, k -> new LinkedHashMap<>()).put("Authorization", "Bearer " + token);
                sent.put("Authorization", "Bearer " + token);
                response = handler.execute(operation, plain, sent, options);
                rejected = token;
            }
        }
        return response;
    }

    /** True when {@code target} (an absolute URL) is on the origin of {@code baseUrl}: scheme, host and port. */
    static boolean sameOrigin(String baseUrl, String target) {
        if (baseUrl == null) return false;
        try {
            java.net.URI base = java.net.URI.create(baseUrl.trim());
            java.net.URI to = java.net.URI.create(target.trim());
            if (base.getHost() == null || to.getHost() == null) return false;
            return secure(base) == secure(to) && base.getHost().equalsIgnoreCase(to.getHost()) && port(base) == port(to);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean secure(java.net.URI u) {
        String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        return s.equals("https") || s.equals("wss");
    }

    private static int port(java.net.URI u) {
        return u.getPort() >= 0 ? u.getPort() : (secure(u) ? 443 : 80);
    }

    /**
     * Sends these credentials with every later call to the resource, in place of the configured
     * ones: {@code {type: bearer, token}}, {@code {type: apikey, headerName, headerValue}},
     * {@code {type: basic, username, password}}, {@code {type: headers, headers: {...}}},
     * {@code {type: oauth}} (a member signs in in the browser when the resource first answers 401:
     * {@link OAuthSignIn}), or {@code {type: none}} to stop sending what an earlier call set.
     */
    public void authenticate(String resourceName, Map<?, ?> auth) {
        getHandler(resourceName);
        String type = auth == null || auth.get("type") == null ? "none" : String.valueOf(auth.get("type")).toLowerCase(Locale.ROOT);
        Map<String, String> headers = new LinkedHashMap<>();
        oauth.remove(resourceName);
        switch (type) {
            case "none" -> { }
            case "oauth" -> {
                Map<String, Object> settings = new LinkedHashMap<>();
                auth.forEach((k, v) -> { if (v != null && !"type".equals(k)) settings.put(String.valueOf(k), v); });
                oauth.put(resourceName, settings);
            }
            case "bearer" -> headers.put("Authorization", "Bearer " + required(auth, "token", type));
            case "apikey", "api_key" -> headers.put(
                    auth.get("headerName") != null ? String.valueOf(auth.get("headerName")) : "X-API-Key",
                    required(auth, "headerValue", type));
            case "basic" -> headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (required(auth, "username", type) + ":" + required(auth, "password", type))
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            case "headers" -> {
                if (!(auth.get("headers") instanceof Map<?, ?> m)) {
                    throw new ConfigurationException("authenticate: type headers needs a 'headers' object");
                }
                m.forEach((k, v) -> headers.put(String.valueOf(k), String.valueOf(v)));
            }
            default -> throw new ConfigurationException("authenticate: unknown type '" + type
                    + "'; use bearer, apikey, basic, headers, oauth or none");
        }
        credentials.put(resourceName, headers);
    }

    /** The credentials authenticate(...) set, per resource: a copy. */
    public Map<String, Map<String, String>> credentials() {
        Map<String, Map<String, String>> copy = new HashMap<>();
        credentials.forEach((k, v) -> copy.put(k, new LinkedHashMap<>(v)));
        return copy;
    }

    /** Puts back credentials taken with {@link #credentials()}. */
    public void restoreCredentials(Map<String, Map<String, String>> saved) {
        credentials.clear();
        saved.forEach((k, v) -> credentials.put(k, new LinkedHashMap<>(v)));
    }

    /** The oauth sign-ins authenticate(...) set, per resource: a copy, for a view to sign in as its source does. */
    public Map<String, Map<String, Object>> signIns() {
        Map<String, Map<String, Object>> copy = new HashMap<>();
        oauth.forEach((k, v) -> copy.put(k, new LinkedHashMap<>(v)));
        return copy;
    }

    /** Puts back sign-ins taken with {@link #signIns()}. */
    public void restoreSignIns(Map<String, Map<String, Object>> saved) {
        oauth.clear();
        saved.forEach((k, v) -> oauth.put(k, new LinkedHashMap<>(v)));
    }

    private static String required(Map<?, ?> auth, String field, String type) {
        Object value = auth.get(field);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new ConfigurationException("authenticate: type " + type + " needs '" + field + "'");
        }
        return String.valueOf(value);
    }

    /** Adds a service the host provides in Java, reachable as {@code name}. */
    public void registerService(String name, ServiceHandler service) {
        if (handlers.containsKey(name)) {
            throw new ConfigurationException("Duplicate resource name: '" + name + "'");
        }
        handlers.put(name, new ServiceResourceHandler(name, service));
    }

    public boolean hasHandler(String resourceName) {
        return resourceName != null && handlers.containsKey(resourceName);
    }

    public Map<String, ResourceHandler> getHandlers() {
        return Map.copyOf(handlers);
    }

    // ---------------------------------------------------------------
    // Transactions: one per database, for a run that keeps them
    // ---------------------------------------------------------------

    private boolean oneTransactionPerDatabase;
    /** The databases this run wrote or read in a transaction, in the order it first used them. */
    private final List<IconnResourceHandler> transactions = new ArrayList<>();

    /**
     * Runs every statement of this run on one connection per database, in a transaction that
     * {@link #finishTransactions} commits when the run succeeds and rolls back when it fails.
     * Without it, each statement commits as it runs.
     */
    public void keepOneTransactionPerDatabase() {
        this.oneTransactionPerDatabase = true;
    }

    public boolean keepsOneTransactionPerDatabase() {
        return oneTransactionPerDatabase;
    }

    void enlist(IconnResourceHandler database) {
        transactions.add(database);
    }

    /**
     * Ends the run's transactions: commits each database, in the order the run first used them,
     * when the run succeeded; rolls them all back when it failed. The commits are not one
     * atomic step: when one fails, the databases after it are rolled back, those before it stay
     * committed, and the result is a failure that names both. A read-only database
     * ({@link ResourceDefinition#asReadOnly()}) is rolled back in every case.
     */
    public org.bbrun.interpreter.ExecutionResult finishTransactions(org.bbrun.interpreter.ExecutionResult result) {
        if (transactions.isEmpty()) return result;
        try {
            if (!result.isSuccess()) {
                transactions.forEach(IconnResourceHandler::rollbackAndRelease);
                return result;
            }
            List<String> committed = new ArrayList<>();
            for (int i = 0; i < transactions.size(); i++) {
                IconnResourceHandler database = transactions.get(i);
                if (database.readOnly()) {
                    // Only read: whatever a statement did there all the same is not kept
                    database.rollbackAndRelease();
                    continue;
                }
                try {
                    database.commit();
                    database.release();
                    committed.add(database.getDefinition().name());
                } catch (java.sql.SQLException e) {
                    for (int j = i; j < transactions.size(); j++) {
                        transactions.get(j).rollbackAndRelease();
                    }
                    String names = transactions.subList(i, transactions.size()).stream()
                            .map(h -> h.getDefinition().name()).toList().toString();
                    return result.asFailureWithoutResult("The commit of " + database.getDefinition().name()
                            + " failed: " + e.getMessage() + ". Rolled back: " + names
                            + (committed.isEmpty() ? "" : "; already committed: " + committed));
                }
            }
            return result;
        } finally {
            transactions.clear();
        }
    }

    @Override
    public void close() {
        // A run that ended without finishing its transactions (an error in the host) keeps nothing
        transactions.forEach(IconnResourceHandler::rollbackAndRelease);
        transactions.clear();
        if (owner && resourceManager != null) {
            resourceManager.close();
        }
    }
}
