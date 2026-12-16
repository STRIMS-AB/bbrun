package org.bbrun;

import org.bbrun.ast.Statements.ScriptNode;
import org.bbrun.config.*;
import org.bbrun.interpreter.ExecutionContext;
import org.bbrun.interpreter.ExecutionResult;
import org.bbrun.interpreter.Interpreter;
import org.bbrun.parser.ScriptParser;
import org.bbrun.runtime.ResourceContext;
import org.bbrun.validation.DrefRegistry;
import org.bbrun.validation.DrefValidatorBridge;
import org.bbrun.validation.MappingRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class BBRun {

    private final BBRunConfig config;
    private final String environmentName;
    private final DrefRegistry drefRegistry;
    private final MappingRegistry mappingRegistry;

    public BBRun(BBRunConfig config, String environmentName, DrefRegistry drefRegistry, MappingRegistry mappingRegistry) {
        this.config = config != null ? config : ConfigLoader.emptyConfig();
        this.environmentName = environmentName;
        this.drefRegistry = drefRegistry != null ? drefRegistry : new DrefRegistry();
        this.mappingRegistry = mappingRegistry != null ? mappingRegistry : new MappingRegistry();
        this.mappingRegistry.setDrefRegistry(this.drefRegistry);
    }

    public static Builder builder() {
        return new Builder();
    }

    public ExecutionResult execute(Path scriptPath) throws IOException {
        return execute(scriptPath, null);
    }

    /**
     * Runs a script file, sending its print, warn, goal and step lines to {@code output}
     * (standard output when null). Relative paths in the script (include, file, readText…)
     * resolve against the script's folder.
     */
    public ExecutionResult execute(Path scriptPath, org.bbrun.interpreter.ScriptOutput output) throws IOException {
        String content = Files.readString(scriptPath);
        return execute(content, String.valueOf(scriptPath.getFileName()),
                scriptPath.toAbsolutePath().getParent(), output);
    }

    public ExecutionResult execute(String scriptContent) {
        return execute(scriptContent, null, null, null);
    }

    private ExecutionResult execute(String scriptContent, String scriptName, Path scriptDir,
                                    org.bbrun.interpreter.ScriptOutput output) {
        ScriptNode script = ScriptParser.parse(scriptContent);
        EnvironmentConfig env = config.getEnvironment(environmentName);
        ResourceContext resCtx = new ResourceContext(env, config.baseDir());
        DrefValidatorBridge bridge = new DrefValidatorBridge(drefRegistry);

        ExecutionContext ctx = new ExecutionContext(resCtx, bridge, mappingRegistry);
        ctx.setScriptName(scriptName);
        if (scriptDir != null) ctx.pushScriptDir(scriptDir);
        if (output != null) ctx.setOutput(output);
        try {
            return new Interpreter(ctx).execute(script);
        } finally {
            resCtx.close();
        }
    }

    /**
     * A session: scripts run many times, at once from many threads, on one set of resources and
     * their connections, each run with its own variables and credentials. What a load test runs
     * on: a client's program keeps its connections, so a load test that opened new ones for every
     * run would time the handshakes. Each script is read and parsed once.
     */
    public Session session() {
        return new Session();
    }

    /** What a run starts from: variables and credentials, those a setup left ({@link Session#setUp}). */
    public record Start(java.util.Map<String, Object> variables, java.util.Map<String, java.util.Map<String, String>> credentials,
                        java.util.Map<String, java.util.Map<String, Object>> signIns) {
        public static final Start EMPTY = new Start(java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    /** A setup that ran: its result, what later runs start from, and its cleanups, run by {@link #tearDown}. */
    public static final class Setup {
        private final ExecutionResult result;
        private final Start start;
        private final Interpreter interpreter;
        private final ResourceContext resources;

        private Setup(ExecutionResult result, Start start, Interpreter interpreter, ResourceContext resources) {
            this.result = result;
            this.start = start;
            this.interpreter = interpreter;
            this.resources = resources;
        }

        public ExecutionResult result() {
            return result;
        }

        public Start start() {
            return start;
        }

        /** Runs the setup's cleanup blocks, last registered first: null, or the first failure. */
        public String tearDown() {
            try {
                return interpreter.cleanUp();
            } finally {
                resources.close();
            }
        }
    }

    public final class Session implements AutoCloseable {
        private final ResourceContext shared = new ResourceContext(config.getEnvironment(environmentName), config.baseDir());
        private final java.util.Map<Path, ScriptNode> parsed = new java.util.concurrent.ConcurrentHashMap<>();
        private final DrefValidatorBridge bridge = new DrefValidatorBridge(drefRegistry);

        private Session() {}

        /** Reads and parses {@code script} once; a syntax error throws. */
        public ScriptNode parse(Path script) {
            return parsed.computeIfAbsent(script.toAbsolutePath().normalize(), p -> {
                try {
                    return ScriptParser.parse(Files.readString(p));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException("Cannot read " + p + ": " + e.getMessage(), e);
                }
            });
        }

        private ExecutionContext context(Path script, ResourceContext resources, org.bbrun.interpreter.ScriptOutput output, Start start) {
            ExecutionContext ctx = new ExecutionContext(resources, bridge, mappingRegistry);
            ctx.setScriptName(String.valueOf(script.getFileName()));
            ctx.pushScriptDir(script.toAbsolutePath().getParent());
            ctx.setOutput(output);
            Start from = start != null ? start : Start.EMPTY;
            from.variables().forEach(ctx::setVariable);
            resources.restoreCredentials(from.credentials());
            resources.restoreSignIns(from.signIns());
            return ctx;
        }

        /** Runs {@code script} once on the session's connections, from {@code start} (null: nothing). */
        public ExecutionResult execute(Path script, org.bbrun.interpreter.ScriptOutput output, Start start) {
            ScriptNode node = parse(script);
            ResourceContext resources = shared.view();
            try {
                return new Interpreter(context(script, resources, output, start)).execute(node);
            } finally {
                resources.close();
            }
        }

        /**
         * Runs a setup script once: what it leaves (its variables, the credentials and sign-ins it
         * set) is what later runs start from; its cleanups wait for {@link Setup#tearDown}.
         */
        public Setup setUp(Path script, org.bbrun.interpreter.ScriptOutput output) {
            ScriptNode node = parse(script);
            ResourceContext resources = shared.view();
            ExecutionContext ctx = context(script, resources, output, null);
            Interpreter interpreter = new Interpreter(ctx);
            interpreter.keepCleanups();
            ExecutionResult result = interpreter.execute(node);
            java.util.Map<String, Object> variables = new java.util.HashMap<>(ctx.getVariables());
            variables.remove("response");
            return new Setup(result, new Start(variables, resources.credentials(), resources.signIns()), interpreter, resources);
        }

        @Override
        public void close() {
            shared.close();
        }
    }

    public void validateSyntax(Path scriptPath) throws IOException {
        String content = Files.readString(scriptPath);
        ScriptParser.parse(content);
    }

    public BBRunConfig getConfig() {
        return config;
    }

    public String getEnvironmentName() {
        return environmentName;
    }

    public DrefRegistry getDrefRegistry() {
        return drefRegistry;
    }

    public MappingRegistry getMappingRegistry() {
        return mappingRegistry;
    }

    public static class Builder {
        private BBRunConfig config;
        private String environmentName;
        private DrefRegistry drefRegistry = new DrefRegistry();
        private MappingRegistry mappingRegistry = new MappingRegistry();

        public Builder withConfig(BBRunConfig config) {
            this.config = config;
            return this;
        }

        public Builder withConfigFile(Path configPath) {
            this.config = ConfigLoader.loadOrDefaults(configPath);
            return this;
        }

        public Builder withEnvironment(String envName) {
            this.environmentName = envName;
            return this;
        }

        public Builder withDrefRegistry(DrefRegistry registry) {
            this.drefRegistry = registry;
            return this;
        }

        public Builder withMappingRegistry(MappingRegistry registry) {
            this.mappingRegistry = registry;
            return this;
        }

        /**
         * Resolves a config-relative path against the config file's directory
         * (falling back to the current working directory when the config was
         * loaded without a file).
         */
        private Path resolve(String configValue, String defaultValue) {
            String value = configValue != null ? configValue : defaultValue;
            Path base = config != null && config.basePath() != null ? config.basePath() : Path.of("");
            Path p = Path.of(value);
            return p.isAbsolute() || base == null ? p : base.resolve(p).normalize();
        }

        public BBRun build() {
            if (config != null && config.dref() != null) {
                // The domain model document; default "domain.json" next to the config file.
                // Mappings come from the models' own "mapsFrom" entries.
                Path domainFile = resolve(config.dref().domain(), "domain.json");
                if (Files.exists(domainFile)) {
                    drefRegistry.loadFromFile(domainFile);
                }
            }
            mappingRegistry.setDrefRegistry(drefRegistry);
            mappingRegistry.registerInlineMappings();
            bindResourceMappings(config);
            return new BBRun(config, environmentName, drefRegistry, mappingRegistry);
        }

        private void bindResourceMappings(BBRunConfig cfg) {
            if (cfg == null || cfg.environments() == null) return;
            for (EnvironmentConfig env : cfg.environments().values()) {
                if (env.resources() == null) continue;
                for (ResourceDefinition resource : env.resources().values()) {
                    mappingRegistry.bindResource(resource.name(), resource.mapping());
                }
            }
        }
    }
}
