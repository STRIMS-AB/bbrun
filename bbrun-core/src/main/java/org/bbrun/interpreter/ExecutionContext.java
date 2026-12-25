package org.bbrun.interpreter;

import org.bbrun.ast.Statements;
import org.bbrun.runtime.MockResponseSink;
import org.bbrun.runtime.ResourceContext;
import org.bbrun.runtime.ResponseObject;
import org.bbrun.validation.DrefValidatorBridge;
import org.bbrun.validation.MappingRegistry;

import java.util.*;

public class ExecutionContext {

    private final ResourceContext resourceContext;
    private final DrefValidatorBridge drefBridge;
    private final MappingRegistry mappingRegistry;
    private final Map<String, Object> variables = new HashMap<>();

    private String lastResponseResource;
    private MockResponseSink mockSink;
    private String scriptName;
    private Integer statusCode;
    private final Map<String, String> responseHeaders = new LinkedHashMap<>();

    private int passedAssertions = 0;
    private int failedAssertions = 0;
    private int requestCount = 0;
    private final List<Call> calls = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private final long startTime = System.currentTimeMillis();
    private ScriptOutput output = ScriptOutput.STANDARD;

    public ExecutionContext(ResourceContext resourceContext, DrefValidatorBridge drefBridge) {
        this(resourceContext, drefBridge, null);
    }

    public ExecutionContext(ResourceContext resourceContext, DrefValidatorBridge drefBridge, MappingRegistry mappingRegistry) {
        this.resourceContext = resourceContext;
        this.drefBridge = drefBridge;
        this.mappingRegistry = mappingRegistry != null ? mappingRegistry : new MappingRegistry();
    }

    public void setOutput(ScriptOutput output) {
        this.output = output != null ? output : ScriptOutput.STANDARD;
    }

    public ScriptOutput getOutput() {
        return output;
    }

    public String getScriptName() {
        return scriptName;
    }

    public void setScriptName(String scriptName) {
        this.scriptName = scriptName;
    }

    public ResourceContext getResourceContext() {
        return resourceContext;
    }

    public DrefValidatorBridge getDrefBridge() {
        return drefBridge;
    }

    public MappingRegistry getMappingRegistry() {
        return mappingRegistry;
    }

    public void setMockSink(MockResponseSink sink) {
        this.mockSink = sink;
    }

    public MockResponseSink getMockSink() {
        return mockSink;
    }

    public void setStatusCode(int statusCode) {
        this.statusCode = statusCode;
    }

    public Integer getStatusCode() {
        return statusCode;
    }

    public void setResponseHeader(String name, String value) {
        responseHeaders.put(name, value);
    }

    public Map<String, String> getResponseHeaders() {
        return responseHeaders;
    }

    public String getLastResponseResource() {
        return lastResponseResource;
    }

    public void setLastResponseResource(String resourceName) {
        this.lastResponseResource = resourceName;
    }

    /**
     * Sets a variable: inside a function, one of its own (its parameters and what it declares), except
     * {@code response}, which every call sets for the whole script.
     */
    public void setVariable(String name, Object value) {
        Map<String, Object> frame = frames.peek();
        if (frame != null && !"response".equals(name)) {
            frame.put(name, value);
        } else {
            variables.put(name, value);
        }
    }

    /** A variable: inside a function, its own first, then the script's. */
    public Object getVariable(String name) {
        Map<String, Object> frame = frames.peek();
        if (frame != null && frame.containsKey(name)) return frame.get(name);
        return variables.get(name);
    }

    public boolean hasVariable(String name) {
        Map<String, Object> frame = frames.peek();
        return (frame != null && frame.containsKey(name)) || variables.containsKey(name);
    }

    /** The variables in sight: the script's, and inside a function its own over them. */
    public Map<String, Object> getVariables() {
        Map<String, Object> frame = frames.peek();
        if (frame == null) return Collections.unmodifiableMap(variables);
        Map<String, Object> all = new HashMap<>(variables);
        all.putAll(frame);
        return Collections.unmodifiableMap(all);
    }

    // ---- functions ----

    private final Map<String, Statements.FunctionDeclNode> functions = new HashMap<>();
    private final Deque<Map<String, Object>> frames = new ArrayDeque<>();

    public void defineFunction(Statements.FunctionDeclNode function) {
        functions.put(function.name(), function);
    }

    public Statements.FunctionDeclNode getFunction(String name) {
        return functions.get(name);
    }

    /** Enters a function: its parameters are its first variables. */
    public void pushFrame(Map<String, Object> parameters) {
        frames.push(new HashMap<>(parameters));
    }

    public void popFrame() {
        frames.pop();
    }

    /** Leaves every function a failure broke off in. */
    void leaveFunctions() {
        frames.clear();
    }

    public int functionDepth() {
        return frames.size();
    }

    // ---- WebSockets the script opened, closed when it ends ----

    private final List<org.bbrun.runtime.WebSocketConnection> sockets = new ArrayList<>();

    public void registerSocket(org.bbrun.runtime.WebSocketConnection socket) {
        sockets.add(socket);
    }

    /** Closes every WebSocket the script left open. */
    public void closeSockets() {
        for (org.bbrun.runtime.WebSocketConnection socket : sockets) {
            try {
                socket.close();
            } catch (RuntimeException ignored) {
                // a socket that cannot close cleanly is dropped
            }
        }
        sockets.clear();
    }

    // ---- memory ----

    /** What the script holds, for its host's limit; null when there is none. */
    ScriptMemory memory() {
        org.bbrun.runtime.HostAccess host = host();
        return host.memory() <= 0 ? null : new ScriptMemory(host.memory(), host.held(), this::roots);
    }

    /** Everything the script can still reach. */
    private List<Object> roots() {
        List<Object> all = new ArrayList<>(frames);
        all.add(variables);
        all.add(responseHeaders);
        for (Cleanup cleanup : cleanups) {
            all.add(cleanup.variables());
            all.add(cleanup.credentials());
        }
        if (resourceContext != null) {
            all.add(resourceContext.credentials());
            all.add(resourceContext.signIns());
        }
        return all;
    }

    public void recordPass() {
        passedAssertions++;
    }

    public void recordFail() {
        failedAssertions++;
    }

    public void recordRequest(Call call) {
        requestCount++;
        calls.add(call);
    }

    /** Every call the script made, in order. */
    public List<Call> getCalls() {
        return Collections.unmodifiableList(calls);
    }

    public void recordWarning(String warning) {
        warnings.add(warning);
    }

    public int getPassedAssertions() {
        return passedAssertions;
    }

    public int getFailedAssertions() {
        return failedAssertions;
    }

    public int getRequestCount() {
        return requestCount;
    }

    public List<String> getWarnings() {
        return Collections.unmodifiableList(warnings);
    }

    public long getDurationMs() {
        return System.currentTimeMillis() - startTime;
    }

    // ---- goals, steps, cleanups, includes ----

    private final List<String> goals = new ArrayList<>();
    private final List<StepResult> steps = new ArrayList<>();
    private final Deque<Cleanup> cleanups = new ArrayDeque<>();

    /** A cleanup block, where it was registered ({@code journey.bbrun line 12}), with the variables and credentials of that moment. */
    public record Cleanup(List<org.bbrun.ast.StatementNode> body, String where, Map<String, Object> variables,
                          Map<String, Map<String, String>> credentials) {}
    private final Deque<java.nio.file.Path> scriptDirs = new ArrayDeque<>();

    public void addGoal(String goal) {
        goals.add(goal);
    }

    public List<String> getGoals() {
        return Collections.unmodifiableList(goals);
    }

    public void addStep(StepResult step) {
        steps.add(step);
    }

    public List<StepResult> getSteps() {
        return Collections.unmodifiableList(steps);
    }

    /**
     * Registers a cleanup block; they run last registered first when the script ends, each with the
     * variables and credentials of the moment it was registered.
     */
    public void pushCleanup(List<org.bbrun.ast.StatementNode> body, String where) {
        cleanups.push(new Cleanup(body, where, new HashMap<>(getVariables()),
                resourceContext != null ? resourceContext.credentials() : Map.of()));
    }

    /** The next cleanup to run, or null when none is left. */
    public Cleanup popCleanup() {
        return cleanups.poll();
    }

    /** Puts the variables and credentials of a cleanup back, for it to run. */
    public void restore(Cleanup cleanup) {
        variables.clear();
        variables.putAll(cleanup.variables());
        if (resourceContext != null) resourceContext.restoreCredentials(cleanup.credentials());
    }

    /** The folder that relative paths (include, file, readText…) resolve against. */
    public java.nio.file.Path getScriptDir() {
        java.nio.file.Path dir = scriptDirs.peek();
        if (dir != null) return dir;
        return host().folder() != null ? host().folder() : java.nio.file.Path.of("").toAbsolutePath();
    }

    /** What this script may see of the machine: the host's choice, the CLI's when there is none. */
    public org.bbrun.runtime.HostAccess host() {
        return resourceContext != null ? resourceContext.host() : org.bbrun.runtime.HostAccess.OPEN;
    }

    /** The file {@code path} names for {@code what}, when the host lets scripts read it. */
    public java.nio.file.Path file(String path, String what) {
        return host().file(getScriptDir(), path, what);
    }

    public void pushScriptDir(java.nio.file.Path dir) {
        scriptDirs.push(dir);
    }

    public void popScriptDir() {
        scriptDirs.poll();
    }
}
