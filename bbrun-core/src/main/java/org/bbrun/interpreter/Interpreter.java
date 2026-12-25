package org.bbrun.interpreter;

import org.bbrun.ast.ExpressionNode;
import org.bbrun.ast.Expressions.*;
import org.bbrun.ast.Node;
import org.bbrun.ast.StatementNode;
import org.bbrun.ast.Statements;
import org.bbrun.ast.Statements.*;
import org.bbrun.json.Json;
import org.bbrun.runtime.MockResponseSink;
import org.bbrun.runtime.ResponseObject;
import org.bbrun.validation.DrefValidationException;
import dev.dref.DomainModel;

import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Interpreter {


    private static final class BreakSignal extends RuntimeException {}

    /** {@code return} inside a function: ends the function with its value. */
    private static final class FunctionReturnSignal extends RuntimeException {
        private final Object value;
        FunctionReturnSignal(Object value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    /** How deep functions may call each other (a function that calls itself without end stops here). */
    private static final int MAX_FUNCTION_DEPTH = 200;

    /** Signals that a mock handler script produced its response via `return`. */
    public static final class MockReturnSignal extends RuntimeException {}

    /** Signals that a script produced its flow value via `return <expr>`. */
    public static final class TopLevelReturnSignal extends RuntimeException {
        private final Object value;
        TopLevelReturnSignal(Object value) {
            super(null, null, false, false);
            this.value = value;
        }
        public Object value() { return value; }
    }
    private final ExecutionContext context;
    private final SecureRandom random = new SecureRandom();
    /** What the script holds, when its host limits it; null: no limit. */
    private final ScriptMemory memory;

    public Interpreter(ExecutionContext context) {
        this.context = context;
        this.memory = context.memory();
    }

    /** Before {@code bytes} are taken, for as long as the running expression goes on. */
    void reserve(long bytes) {
        if (memory != null) memory.reserve(bytes);
    }

    /** Before the script goes through {@code value} once for each place its parts stand in: refused when that has no end. */
    private void goThrough(Object value) {
        if (memory != null && holdsOthers(value)) memory.written(value);
    }

    /** Before {@code value} is checked against a model: a text is read as JSON. */
    private void check(Object value) {
        goThrough(value);
        if (value instanceof String s) reserve(10L * s.length());
    }

    private static boolean holdsOthers(Object value) {
        return value instanceof Map<?, ?> || value instanceof Collection<?> || value instanceof ResponseObject
                || value instanceof org.bbrun.runtime.RequestHeaders;
    }

    /** {@code String.valueOf(value)}. */
    String text(Object value) {
        if (memory != null && holdsOthers(value)) memory.write(value);
        return String.valueOf(value);
    }

    /** Before the text or the JSON of {@code value} is made. */
    void write(Object value) {
        if (memory != null) memory.write(value);
    }

    /** The value of a JSON text. */
    Object parseJson(String text) {
        return memory == null ? Json.parse(text) : Json.parse(text, memory::reserve);
    }

    private static void checkCancelled(int line) {
        if (Thread.currentThread().isInterrupted()) throw new RuntimeException("Cancelled before line " + line);
    }

    /** In the middle of something long: a stopped script ends there, not at its next statement. */
    void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new RuntimeException("Cancelled at line " + line);
    }

    /** The line that runs. */
    private int line;

    /** The longest message a failure keeps, of a script whose memory has a limit. */
    private static final int MESSAGE = 10_000;

    private String cut(String message, int most) {
        return memory == null || message == null || message.length() <= most ? message : message.substring(0, most) + "…";
    }

    /** What a failure says: never nothing, or it would look like none. */
    private String said(Throwable e) {
        if (e instanceof StackOverflowError) return "Line " + line + ": functions and blocks nested too deep";
        return cut(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), MESSAGE);
    }

    public ExecutionContext getContext() {
        return context;
    }

    private boolean keepCleanups;
    /** The file an {@code include} runs now, for a cleanup to say where it was registered; null in the script itself. */
    private String includedFile;

    /**
     * Leaves the {@code cleanup} blocks registered when {@link #execute} ends, for {@link #cleanUp}
     * to run later: a load test's setup, whose cleanups run once the load is over.
     */
    public void keepCleanups() {
        this.keepCleanups = true;
    }

    /** Runs the cleanup blocks {@link #keepCleanups} left: null, or the first failure's message. */
    public String cleanUp() {
        return runCleanups(false);
    }

    public ExecutionResult execute(ScriptNode script) {
        boolean returned = false;
        Object value = null;
        String error = null;
        String reason = null;
        try {
            defineFunctions(script.statements());
            for (StatementNode stmt : script.statements()) {
                executeStatement(stmt);
            }
        } catch (BreakSignal b) {
            // a break outside a loop ends the flow
        } catch (TopLevelReturnSignal r) {
            returned = true;
            value = r.value();
        } catch (Exception | AssertionError | StackOverflowError e) {
            error = said(e);
            reason = reasonOf(e);
        }
        if (memory != null) memory.release(0);
        context.leaveFunctions();
        String cleanupError = keepCleanups ? null : runCleanups(error != null);
        context.closeSockets();
        if (error == null && cleanupError != null) {
            error = cleanupError;
            reason = cleanupError;
        }
        ExecutionResult result;
        if (error != null) {
            result = ExecutionResult.failure(context.getDurationMs(), context.getPassedAssertions(),
                    context.getFailedAssertions(), context.getWarnings(), context.getRequestCount(), error);
        } else if (returned) {
            result = ExecutionResult.successWithOutcome(context.getDurationMs(), context.getPassedAssertions(),
                    context.getFailedAssertions(), context.getWarnings(), context.getRequestCount(), value,
                    context.getStatusCode(),
                    context.getResponseHeaders().isEmpty() ? null : context.getResponseHeaders());
        } else {
            result = ExecutionResult.success(context.getDurationMs(), context.getPassedAssertions(),
                    context.getFailedAssertions(), context.getWarnings(), context.getRequestCount());
        }
        if (result.isSuccess()) {
            context.getOutput().line("DONE", "passed in " + result.durationMs() + " ms · "
                    + plural(result.passedAssertions(), "assertion") + " · " + plural(result.requestCount(), "request"));
        } else {
            context.getOutput().line("ERROR", result.errorMessage());
        }
        return result.withScenario(context.getGoals(), context.getSteps()).withReason(reason).withCalls(context.getCalls());
    }

    /** A value's kind, as an error names it. */
    private static String kind(Object v) {
        if (v == null) return "null";
        if (v instanceof java.util.List<?>) return "a list";
        if (v instanceof java.util.Map<?, ?>) return "an object";
        if (v instanceof Boolean) return "a boolean";
        return v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
    }

    private static String plural(int n, String word) {
        return n + " " + word + (n == 1 ? "" : "s");
    }

    /** {@code shopApi.post /orders → 201 (12 ms)}: one resource call, as the log has it. */
    private void logCall(String resource, String operation, Object target, ResponseObject resp) {
        String what = target instanceof String s && !s.isBlank() ? " " + s : "";
        context.getOutput().line("CALL", resource + "." + operation + what + " → " + resp.status() + " (" + resp.time() + " ms)");
    }

    /** A failure in the script author's words: an assertion's own message, without diagnostics. */
    private String reasonOf(Throwable e) {
        if (e instanceof StepFailure && e.getCause() != null) return reasonOf(e.getCause());
        if (e instanceof ScriptAssertionError a) return a.reason();
        return said(e);
    }

    /** A failed {@code assert}: its message carries the diagnostics, {@link #reason()} the author's words. */
    public static final class ScriptAssertionError extends AssertionError {
        private final String reason;

        ScriptAssertionError(String message, String reason) {
            super(message);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    /**
     * Runs the registered {@code cleanup} blocks, last first, each to its end or its first failure.
     * Answers the first failure's message; when the script failed already, failures are only warnings.
     */
    private String runCleanups(boolean scriptFailed) {
        String first = null;
        ExecutionContext.Cleanup cleanup;
        while ((cleanup = context.popCleanup()) != null) {
            context.restore(cleanup);
            context.getOutput().line("CLEAN", "cleanup of " + cleanup.where());
            try {
                for (StatementNode s : cleanup.body()) executeStatement(s);
            } catch (BreakSignal | TopLevelReturnSignal ignored) {
                // ends this cleanup block
            } catch (Exception | AssertionError | StackOverflowError e) {
                String message = "cleanup: " + said(e);
                context.leaveFunctions();
                if (scriptFailed || first != null) {
                    try {
                        if (memory != null) memory.keep(ScriptMemory.text(message.length()));
                        context.recordWarning(message);
                    } catch (RuntimeException full) {
                        // no memory left to keep it: the log has it
                    }
                    context.getOutput().line("WARN", message);
                } else {
                    first = message;
                }
            }
        }
        return first;
    }

    private void executeGoal(GoalNode n) {
        String text = text(evaluate(n.text()));
        if (memory != null) memory.keep(ScriptMemory.text(text.length()));
        context.addGoal(text);
        context.getOutput().line("GOAL", text);
    }

    /**
     * {@code step "name" { ... }}: runs the block as one named part of the flow. A failure inside it
     * fails the script with a message that names the step.
     */
    private void executeStep(StepNode n) {
        String name = text(evaluate(n.name()));
        if (memory != null) memory.keep(64 + ScriptMemory.text(name.length()));
        context.getOutput().line("STEP", name);
        long start = System.currentTimeMillis();
        try {
            for (StatementNode s : n.body()) executeStatement(s);
        } catch (BreakSignal | TopLevelReturnSignal | MockReturnSignal signal) {
            context.addStep(new StepResult(name, true, System.currentTimeMillis() - start, null));
            throw signal;
        } catch (Exception | AssertionError e) {
            String message = said(e);
            if (memory != null) memory.keep(ScriptMemory.text(message.length()));
            context.addStep(new StepResult(name, false, System.currentTimeMillis() - start, message));
            throw new StepFailure(cut("Step \"" + cut(name, 200) + "\" failed: " + message, MESSAGE), e);
        }
        context.addStep(new StepResult(name, true, System.currentTimeMillis() - start, null));
    }

    /** A failure inside a step, already named after it. */
    public static final class StepFailure extends RuntimeException {
        StepFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** {@code include "file"}: parses another script and runs it here, in the same context. */
    private void executeInclude(IncludeNode n) {
        java.nio.file.Path file = context.file(n.path(), "include");
        if (!java.nio.file.Files.isRegularFile(file)) {
            throw new RuntimeException("include at line " + n.line() + ": no file " + file);
        }
        ScriptNode included;
        try {
            included = org.bbrun.parser.ScriptParser.parse(java.nio.file.Files.readString(file));
        } catch (java.io.IOException e) {
            throw new RuntimeException("include at line " + n.line() + ": cannot read " + file + ": " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new RuntimeException("include " + n.path() + ": " + e.getMessage(), e);
        }
        context.pushScriptDir(file.getParent());
        String including = includedFile;
        includedFile = String.valueOf(file.getFileName());
        try {
            defineFunctions(included.statements());
            for (StatementNode s : included.statements()) executeStatement(s);
        } finally {
            includedFile = including;
            context.popScriptDir();
        }
    }

    public void executeStatement(StatementNode stmt) {
        checkCancelled(stmt.line());
        line = stmt.line();
        if (memory == null) {
            run(stmt);
            return;
        }
        memory.at(stmt.line());
        int mark = memory.mark();
        try {
            run(stmt);
        } finally {
            memory.release(mark);
        }
    }

    private void run(StatementNode stmt) {
        if (stmt instanceof VariableNode n) {
            Object val = evaluate(n.value());
            context.setVariable(n.name(), val);
        } else if (stmt instanceof AssignNode n) {
            executeAssign(n);
        } else if (stmt instanceof FunctionDeclNode n) {
            context.defineFunction(n);
        } else if (stmt instanceof TypedVariableDeclNode n) {
            executeTypedVariableDecl(n);
        } else if (stmt instanceof VerbRequestNode n) {
            executeVerbRequest(n);
        } else if (stmt instanceof MapNode n) {
            executeMap(n);
        } else if (stmt instanceof ValidateNode n) {
            executeValidate(n);
        } else if (stmt instanceof AssertNode n) {
            executeAssert(n);
        } else if (stmt instanceof WarnNode n) {
            executeWarn(n);
        } else if (stmt instanceof PrintNode n) {
            Object val = evaluate(n.message());
            context.getOutput().line("INFO", formatOutput(val));
        } else if (stmt instanceof IfNode n) {
            executeIf(n);
        } else if (stmt instanceof ForNode n) {
            executeFor(n);
        } else if (stmt instanceof BreakNode n) {
            throw new BreakSignal();
        } else if (stmt instanceof ReturnNode n) {
            executeReturn(n);
        } else if (stmt instanceof AbortNode n) {
            executeAbort(n);
        } else if (stmt instanceof SetStatusNode n) {
            executeSetStatus(n);
        } else if (stmt instanceof SetHeaderNode n) {
            executeSetHeader(n);
        } else if (stmt instanceof GoalNode n) {
            executeGoal(n);
        } else if (stmt instanceof StepNode n) {
            executeStep(n);
        } else if (stmt instanceof CleanupNode n) {
            if (memory != null) {
                int signedIn = context.getResourceContext() != null ? context.getResourceContext().credentials().size() : 0;
                memory.count(ScriptMemory.object(context.getVariables().size()) + (1 + signedIn) * ScriptMemory.object(3));
            }
            context.pushCleanup(n.body(), (includedFile != null ? includedFile
                    : context.getScriptName() != null ? context.getScriptName() : "the script") + " line " + n.line());
        } else if (stmt instanceof IncludeNode n) {
            executeInclude(n);
        } else if (stmt instanceof ExpressionStatementNode n) {
            evaluate(n.expression());
        }
    }

    /**
     * {@code return <expr>} inside a mock handler script is the simple form of
     * a response: it sets the response body (status 200) and stops the script.
     * Equivalent to {@code respond(200, expr)}. At the top level of a script it
     * ends the flow and yields its value ({@link ExecutionResult#value()}) —
     * the embedded integration-flow contract.
     */
    private void executeReturn(ReturnNode n) {
        Object value = n.value() != null ? evaluate(n.value()) : null;
        if (context.functionDepth() > 0) {
            throw new FunctionReturnSignal(value);
        }
        if (context.getMockSink() != null) {
            // Inside a mock handler script: `return <expr>` is shorthand for respond(200, expr)
            context.getMockSink().respond(200, value, Map.of());
            throw new MockReturnSignal();
        }
        // Top level (embedded integration flow): ends the flow, yields the value, which the host writes out
        goThrough(value);
        throw new TopLevelReturnSignal(value);
    }

    /**
     * `abort` (with an optional reason expression) throws an error and ends
     * the execution prematurely.
     */
    private void executeAbort(AbortNode n) {
        String reason = null;
        if (n.message() != null) {
            Object value = evaluate(n.message());
            reason = value != null ? cut(text(value), MESSAGE) : "";
        }
        String message = "Aborted at line " + n.line()
                + (reason != null && !reason.isEmpty() ? ": " + reason : "");
        throw new RuntimeException(message);
    }

    /**
     * {@code status(code)} sets the HTTP status code for the top-level return
     * value. This is an integration-flow signal: the Java host reads it from
     * {@link ExecutionResult#statusCode()} and sends it as the HTTP response
     * status. Without this call, the host infers status: non-null value → 200,
     * null → 204.
     */
    private void executeSetStatus(SetStatusNode n) {
        Object val = evaluate(n.statusValue());
        if (val instanceof Number num) {
            context.setStatusCode(num.intValue());
        } else {
            throw new RuntimeException("'status' expects a number at line " + n.line());
        }
    }

    /**
     * {@code header(name, value)} adds a response header to the top-level
     * return. The host applies these to its HTTP response via
     * {@link ExecutionResult#responseHeaders()}.
     */
    private void executeSetHeader(SetHeaderNode n) {
        Object name = evaluate(n.name());
        Object value = evaluate(n.value());
        if (name == null) {
            throw new RuntimeException("'header' name must not be null at line " + n.line());
        }
        String header = text(name);
        if (memory != null) memory.count(80 + ScriptMemory.text(header.length()));
        context.setResponseHeader(header, value != null ? text(value) : "");
    }

    /**
     * A resource call in expression position (`paymentsApi.get("/payments")`,
     * `db.query("select ...")`, `queue.receive()`). Runs the request (so
     * `response` stays updated) and yields the raw response body as its value.
     */
    private Object executeResourceCallExpression(String resourceName, String operation, List<ExpressionNode> args) {
        List<Object> evaluated = new ArrayList<>(args.size());
        // The path as the script wrote it, before ${...} is filled in: calls of one line count together
        String written = null;
        for (ExpressionNode arg : args) {
            Object value = evaluate(arg);
            if (written == null && evaluated.isEmpty() && value instanceof String s) {
                written = arg instanceof LiteralNode lit && lit.value() instanceof String raw ? raw : s;
            }
            evaluated.add(value);
        }
        ResponseObject resp = invoke(resourceName, operation, evaluated);
        if (resp.body() instanceof org.bbrun.runtime.WebSocketConnection socket) {
            context.registerSocket(socket);
        }
        logCall(resourceName, operation, evaluated.isEmpty() ? null : evaluated.get(0), resp);
        context.setVariable("response", resp);
        context.setLastResponseResource(resourceName);
        record(new Call(resourceName, operation.toUpperCase(java.util.Locale.ROOT), written, resp.status(), resp.time()));
        return resp.body();
    }

    private ResponseObject invoke(String resource, String operation, List<Object> args) {
        // What is called writes its arguments out, or copies them
        if (memory != null) {
            for (Object arg : args) {
                if (holdsOthers(arg)) memory.write(arg);
                else if (arg instanceof String s) reserve(ScriptMemory.text(s.length()));
                else if (arg instanceof org.bbrun.runtime.BinaryBody b) reserve(ScriptMemory.text(b.size() * 4L / 3 + 4));
            }
        }
        ResponseObject resp = context.getResourceContext().invoke(resource, operation, args, scriptHeaders());
        if (memory != null) memory.arrived(resp);
        return resp;
    }

    private void record(Call call) {
        if (memory != null) memory.keep(128 + ScriptMemory.text(call.path() != null ? call.path().length() : 0));
        context.recordRequest(call);
    }

    private java.util.Map<String, String> scriptHeaders() {
        String name = context.getScriptName();
        return name != null ? java.util.Map.of("x-bbrun-script", name) : null;
    }

    private void executeVerbRequest(VerbRequestNode n) {
        String targetRes = n.targetResource();
        if (targetRes == null || targetRes.isBlank()) {
            throw new RuntimeException("Verb requests must target a resource: use '" + n.verb() +
                    " resource.\"/path\"' (like resource.get(\"/path\"))");
        }
        if (context.hasVariable(targetRes) && context.getVariable(targetRes) instanceof ResourceRef ref) {
            targetRes = ref.name();
        }
        String path = interpolatePath(n.path());
        Object body = n.body() != null ? evaluate(n.body()) : null;
        List<Object> args = new ArrayList<>();
        args.add(path);
        if (body != null) {
            args.add(body);
        }
        ResponseObject resp = invoke(targetRes, n.verb(), args);
        logCall(targetRes, n.verb(), path, resp);
        context.setVariable("response", resp);
        context.setLastResponseResource(targetRes);
        record(new Call(targetRes, n.verb().toUpperCase(java.util.Locale.ROOT), n.path(), resp.status(), resp.time()));
    }

    private void executeMap(MapNode n) {
        Object source = evaluate(n.source());
        goThrough(source);
        String varName = n.varName();
        if (varName == null || varName.isBlank()) {
            org.bbrun.validation.Mapping mapping = context.getMappingRegistry().getMapping(n.mappingKey());
            varName = decapitalize(mapping.targetModel() != null ? mapping.targetModel() : mapping.name());
        }
        context.setVariable(varName, context.getMappingRegistry().apply(n.mappingKey(), source));
    }

    /**
     * A typed declaration (`PaymentIntent p = paymentsApi.get(...)` or
     * `PaymentIntent[] list = paymentsApi.get(...)`) binds the declared model.
     * When the value comes from the response of a resource that maps that model,
     * the raw response is mapped into our model first; the mapped value is then
     * validated against the model. If either step fails, the statement throws.
     */
    private void executeTypedVariableDecl(TypedVariableDeclNode n) {
        DomainModel model = context.getDrefBridge().getRegistry().getModel(n.typeName());
        if (model == null) {
            throw new RuntimeException("Unknown model type '" + n.typeName() + "' at line " + n.line());
        }

        Object value = evaluate(n.value());
        check(value);

        if (isResponseDerived(n.value())) {
            String resName = context.getLastResponseResource();
            if (resName != null) {
                value = applyMappingFor(resName, n.typeName(), value);
            }
        }

        if (n.array()) {
            if (!(value instanceof List<?> list)) {
                throw new RuntimeException("Expected an array response for '" + n.typeName() + "[] " + n.name() + "' at line " + n.line());
            }
            for (Object item : list) {
                validateTyped(item, n.typeName(), n.line());
            }
        } else {
            validateTyped(value, n.typeName(), n.line());
        }

        context.setVariable(n.name(), value);
    }

    private void validateTyped(Object value, String modelName, int line) {
        try {
            context.getDrefBridge().validateOrThrow(value, modelName);
        } catch (DrefValidationException e) {
            throw new RuntimeException("Typed assignment to '" + modelName + "' failed at line " + line + ": " + e.getMessage(), e);
        }
    }

    private Object applyMappingFor(String resourceName, String modelName, Object value) {
        org.bbrun.validation.Mapping mapping = context.getMappingRegistry().findMappingFor(resourceName, modelName);
        if (mapping == null) {
            return value;
        }
        org.bbrun.validation.MappingRegistry registry = context.getMappingRegistry();
        if (value instanceof List<?> list) {
            List<Object> mapped = new ArrayList<>();
            for (Object item : list) {
                mapped.add(registry.apply(mapping, item));
            }
            return mapped;
        }
        return registry.apply(mapping, value);
    }

    private boolean isResponseDerived(ExpressionNode expression) {
        return isResourceMethodCall(expression) || isRawResponseBody(expression);
    }

    /**
     * True when the expression is a method call made on the name of a configured
     * resource (e.g. {@code paymentsApi.get("/payments")}): value comes from the
     * raw response of a resource call.
     */
    private boolean isResourceMethodCall(ExpressionNode expression) {
        return expression instanceof MethodCallNode n
                && n.object() instanceof IdentifierNode id
                && (context.getResourceContext().hasHandler(id.name())
                    || context.hasVariable(id.name()) && context.getVariable(id.name()) instanceof ResourceRef);
    }

    private String decapitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private void executeValidate(ValidateNode n) {
        Object target = resolveForModel(n.target(), n.modelName());
        check(target);
        try {
            context.getDrefBridge().validateOrThrow(target, n.modelName());
            context.recordPass();
        } catch (DrefValidationException e) {
            context.recordFail();
            String prefix = n.message() != null ? n.message() + "\n" : "";
            throw new RuntimeException(prefix + e.getMessage(), e);
        }
    }

    private void executeAssert(AssertNode n) {
        Object left = null;
        Object right = null;
        boolean comparison = n.condition() instanceof BinaryOpNode b
                && List.of("==", "!=", "<", ">", "<=", ">=").contains(b.operator());
        Object res;
        if (comparison) {
            BinaryOpNode b = (BinaryOpNode) n.condition();
            left = evaluate(b.left());
            right = evaluate(b.right());
            res = compareValues(b.operator(), left, right);
        } else {
            res = evaluate(n.condition());
        }
        if (isTruthy(res)) {
            context.recordPass();
            return;
        }
        context.recordFail();
        String message = n.message() != null ? cut(messageOf(n.message()), MESSAGE) : null;
        StringBuilder msg = new StringBuilder();
        msg.append(message != null ? message : "Assertion failed");
        msg.append(" (line ").append(n.line());
        if (n.source() != null) msg.append(": ").append(n.source());
        msg.append(")");
        if (comparison) {
            msg.append("; got ").append(shortText(left));
            BinaryOpNode b = (BinaryOpNode) n.condition();
            if (!(b.right() instanceof LiteralNode)) msg.append(" against ").append(shortText(right));
        }
        if (context.getVariable("response") instanceof ResponseObject r) {
            msg.append("; last response ").append(r.status()).append(" ").append(shortText(r.body()));
        }
        String reason = message != null ? message
                : "Assertion failed (line " + n.line() + (n.source() != null ? ": " + n.source() : "") + ")";
        throw new ScriptAssertionError(msg.toString(), reason);
    }

    /** An assert's or warn's message, evaluated when it fails; a message that cannot be evaluated says so. */
    private String messageOf(ExpressionNode message) {
        try {
            return formatOutput(evaluate(message));
        } catch (ScriptMemory.Exceeded e) {
            throw e;
        } catch (RuntimeException e) {
            return "(the message could not be evaluated: " + e.getMessage() + ")";
        }
    }

    private Object compareValues(String op, Object left, Object right) {
        return binary(op, left, right);
    }

    private String shortText(Object o) {
        if (o instanceof String s && s.length() > 300) return "\"" + s.substring(0, 299) + "…";
        String text = o instanceof String s ? "\"" + s + "\"" : formatOutput(o);
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }

    private void executeWarn(WarnNode n) {
        Object res = evaluate(n.condition());
        if (!isTruthy(res)) {
            String msg = n.message() != null ? messageOf(n.message()) : "Warning condition failed at line " + n.line();
            if (memory != null) memory.keep(ScriptMemory.text(msg.length()));
            context.recordWarning(msg);
            context.getOutput().line("WARN", msg);
        }
    }

    private void executeIf(IfNode n) {
        Object cond = evaluate(n.condition());
        if (isTruthy(cond)) {
            for (StatementNode s : n.thenBody()) executeStatement(s);
        } else if (n.elseBody() != null) {
            for (StatementNode s : n.elseBody()) executeStatement(s);
        }
    }

    private void executeFor(ForNode n) {
        try {
            if (n.start() != null) {
                int from = toInt(evaluate(n.start()));
                int to = toInt(evaluate(n.end()));
                for (long v = from; v <= to; v++) {   // a long: an int never passes the largest int
                    checkCancelled(n.line());
                    context.setVariable(n.varName(), (int) v);
                    for (StatementNode s : n.body()) executeStatement(s);
                }
            } else {
                Object coll = evaluate(n.collection());
                if (coll instanceof List<?> list) {
                    runForEach(n, list);
                } else if (coll instanceof Map<?, ?> map) {
                    runForEach(n, map.values());
                } else {
                    context.setVariable(n.varName(), coll);
                    for (StatementNode s : n.body()) executeStatement(s);
                }
            }
        } catch (BreakSignal b) {
            // break exits the innermost for loop
        }
    }

    private void runForEach(ForNode n, Collection<?> items) {
        Iterator<?> left = items.iterator();
        while (true) {
            checkCancelled(n.line());
            Object item;
            try {
                if (!left.hasNext()) return;
                item = left.next();
            } catch (ConcurrentModificationException e) {
                throw new RuntimeException("Line " + n.line() + ": what a for goes through cannot get or lose items inside it:"
                        + " go through a copy (+ [] for a list, + {} for an object)");
            }
            context.setVariable(n.varName(), item);
            for (StatementNode s : n.body()) executeStatement(s);
        }
    }

    private int toInt(Object value) {
        return value instanceof Number num ? num.intValue() : 0;
    }

    /**
     * True when the number carries a fractional part in its type, so mixed
     * integral/fractional math must run in {@code double}, not {@code long}.
     * JSON decimals are read as BigDecimal (not Double), so this is
     * broader than an {@code instanceof Double} check.
     */
    private static boolean isFloatingPoint(Number n) {
        return n instanceof Double || n instanceof Float || n instanceof java.math.BigDecimal;
    }

    // ========== Expression Evaluation ==========

    public Object evaluate(ExpressionNode expr) {
        checkCancelled();
        if (memory == null) return valueOf(expr);
        int mark = memory.mark();
        Object value = valueOf(expr);
        // What it took to make the value is over; the value is held by the expression around it
        memory.release(mark);
        memory.hold(value);
        return value;
    }

    private Object valueOf(ExpressionNode expr) {
        if (expr == null) return null;

        if (expr instanceof LiteralNode n) {
            return n.value() instanceof String text && text.contains("${") ? interpolate(text) : n.value();
        } else if (expr instanceof IdentifierNode n) {
            return evaluateIdentifier(n.name());
        } else if (expr instanceof MemberAccessNode n) {
            return evaluateMemberAccess(n);
        } else if (expr instanceof IndexAccessNode n) {
            return evaluateIndexAccess(n);
        } else if (expr instanceof FunctionCallNode n) {
            return evaluateFunctionCall(n);
        } else if (expr instanceof MethodCallNode n) {
            return evaluateMethodCall(n);
        } else if (expr instanceof BinaryOpNode n) {
            return evaluateBinaryOp(n);
        } else if (expr instanceof UnaryOpNode n) {
            return evaluateUnaryOp(n);
        } else if (expr instanceof MatchesModelNode n) {
            Object val = resolveForModel(n.expression(), n.modelName());
            check(val);
            return context.getDrefBridge().matches(val, n.modelName());
        } else if (expr instanceof ContainsNode n) {
            return evaluateContains(n);
        } else if (expr instanceof ObjectLiteralNode n) {
            reserve(ScriptMemory.object(n.entries().size()));
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, ExpressionNode> entry : n.entries().entrySet()) {
                String key = entry.getKey();
                map.put(key.contains("${") ? interpolate(key) : key, evaluate(entry.getValue()));
            }
            return map;
        } else if (expr instanceof ArrayLiteralNode n) {
            reserve(ScriptMemory.list(n.items().size()));
            List<Object> list = new ArrayList<>();
            for (ExpressionNode item : n.items()) {
                list.add(evaluate(item));
            }
            return list;
        } else if (expr instanceof PathNode n) {
            return interpolatePath(n.rawPath());
        }

        return null;
    }

    private Object evaluateIdentifier(String name) {
        if (context.hasVariable(name)) {
            return context.getVariable(name);
        }
        // The name of a configured resource is a value: passed to a function, its calls still go to it
        if (context.getResourceContext() != null && context.getResourceContext().hasHandler(name)) {
            return new ResourceRef(name);
        }
        return null;
    }

    private Object evaluateMemberAccess(MemberAccessNode n) {
        Object obj = evaluate(n.object());
        String member = n.member();
        if (obj instanceof ResponseObject resp) {
            return responseMember(resp, member);
        }
        if (obj instanceof org.bbrun.runtime.BinaryBody bytes) {
            return switch (member) {
                case "size", "length" -> bytes.size();
                case "sha256" -> bytes.sha256();
                case "base64" -> {
                    reserve(ScriptMemory.text(bytes.size() * 4L / 3 + 4));
                    yield bytes.base64();
                }
                case "contentType" -> bytes.contentType();
                default -> null;
            };
        }
        if (obj instanceof org.bbrun.runtime.WebSocketConnection socket) {
            return switch (member) {
                case "open" -> socket.isOpen();
                case "closeCode" -> socket.closeCode();
                case "closeReason" -> socket.closeReason();
                default -> null;
            };
        }
        if (obj instanceof List<?> list) {
            if ("length".equals(member) || "size".equals(member)) return list.size();
            return null;
        }
        if (obj instanceof String s) {
            return "length".equals(member) ? s.length() : null;
        }
        if (obj instanceof Map<?, ?> map) {
            return map.get(member);
        }
        return null;
    }

    private Object evaluateIndexAccess(IndexAccessNode n) {
        Object obj = evaluate(n.object());
        Object idx = evaluate(n.index());
        if (obj instanceof List<?> list && idx instanceof Number num) {
            int i = num.intValue();
            if (i >= 0 && i < list.size()) return list.get(i);
        }
        if (obj instanceof Map<?, ?> map) {
            return holdsOthers(idx) ? null : map.get(idx);   // no object or list is a key, and hashing one may not end
        }
        return null;
    }

    private Object evaluateMethodCall(MethodCallNode n) {
        // A method call on the name of a configured resource (`payments.get(...)`,
        // `db.query(...)`, `queue.receive()`) dispatches to the resource handler,
        // unless a variable shadows the resource name.
        if (n.object() instanceof IdentifierNode id
                && !context.hasVariable(id.name())
                && context.getResourceContext().hasHandler(id.name())) {
            return executeResourceCallExpression(id.name(), n.methodName(), n.arguments());
        }
        if (n.object() instanceof IdentifierNode id && !context.hasVariable(id.name())) {
            context.getResourceContext().getHandler(id.name()); // names the configured resources
        }
        Object obj = evaluate(n.object());
        String method = n.methodName();
        if (obj instanceof ResourceRef ref) {
            return executeResourceCallExpression(ref.name(), method, n.arguments());
        }
        if (obj instanceof String s) {
            List<Object> a = new ArrayList<>();
            for (ExpressionNode arg : n.arguments()) a.add(evaluate(arg));
            return Builtins.stringMethod(this, s, method, a, n.line());
        }
        if (obj instanceof List<?> l) {
            List<Object> a = new ArrayList<>();
            for (ExpressionNode arg : n.arguments()) a.add(evaluate(arg));
            return listMethod(l, method, a, n.line());
        }
        if (obj instanceof org.bbrun.runtime.WebSocketConnection socket) {
            return socketMethod(socket, method, n);
        }
        throw new RuntimeException("No method " + method + "() on " + describe(obj) + " at line " + n.line());
    }

    private Object evaluateFunctionCall(FunctionCallNode n) {
        String name = n.name();
        List<ExpressionNode> args = n.arguments();
        FunctionDeclNode function = context.getFunction(name);
        if (function != null) {
            List<Object> values = new ArrayList<>(args.size());
            for (ExpressionNode arg : args) values.add(evaluate(arg));
            return callFunction(function, values, n.line());
        }
        return switch (name) {
            case "uuid" -> UUID.randomUUID().toString();
            case "now" -> System.currentTimeMillis();
            case "random" -> {
                if (args.isEmpty()) yield random.nextDouble();
                Object maxObj = evaluate(args.get(0));
                yield (maxObj instanceof Number num) ? random.nextInt(num.intValue()) : random.nextInt(1000);
            }
            case "randomString" -> {
                int len = !args.isEmpty() && evaluate(args.get(0)) instanceof Number num ? num.intValue() : 8;
                yield generateRandomString(len);
            }
            case "env" -> {
                if (args.isEmpty()) yield null;
                String varName = text(evaluate(args.get(0)));
                String envVal = context.host().env(varName);
                if (envVal != null) yield envVal;
                yield (args.size() > 1) ? evaluate(args.get(1)) : null;
            }
            case "respond" -> {
                MockResponseSink sink = context.getMockSink();
                if (sink == null) {
                    throw new RuntimeException("'respond' can only be used inside a mock handler script");
                }
                if (args.size() < 2) {
                    throw new RuntimeException("'respond' expects respond(status, body[, headers])");
                }
                Object statusObj = evaluate(args.get(0));
                if (!(statusObj instanceof Number num)) {
                    throw new RuntimeException("'respond' status must be a number");
                }
                Object bodyObj = evaluate(args.get(1));
                Map<String, String> respHeaders = Map.of();
                if (args.size() > 2) {
                    Object h = evaluate(args.get(2));
                    Map<String, String> hdrs = new LinkedHashMap<>();
                    if (h instanceof Map<?, ?> hm) {
                        for (Map.Entry<?, ?> e : hm.entrySet()) hdrs.put(text(e.getKey()), text(e.getValue()));
                    } else if (h != null) {
                        throw new RuntimeException("'respond' headers must be a map");
                    }
                    respHeaders = hdrs;
                }
                sink.respond(num.intValue(), bodyObj, respHeaders);
                yield null;
            }
            default -> Builtins.call(this, name, args);
        };
    }

    /** A list's methods: {@code contains} and {@code indexOf} compare as {@code ==} does. */
    private Object listMethod(List<?> l, String method, List<Object> a, int line) {
        return switch (method) {
            case "length", "size" -> l.size();
            case "contains", "indexOf" -> {
                if (a.size() != 1) {
                    throw new RuntimeException(method + "() on a list takes one argument, not " + a.size() + " (line " + line + ")");
                }
                int index = -1;
                for (int i = 0; i < l.size() && index < 0; i++) {
                    checkCancelled();
                    if (same(l.get(i), a.get(0))) index = i;
                }
                yield "contains".equals(method) ? (Object) (index >= 0) : (Object) index;
            }
            default -> throw new RuntimeException("No method " + method + "() on a list at line " + line
                    + "; a list has length(), size(), contains(x) and indexOf(x)");
        };
    }

    private Object evaluateBinaryOp(BinaryOpNode n) {
        String op = n.operator();
        // and/or stop at the left side when it decides: `x == null or x.contains("a")` never calls a method on null
        if ("and".equals(op)) {
            return isTruthy(evaluate(n.left())) && isTruthy(evaluate(n.right()));
        }
        if ("or".equals(op)) {
            return isTruthy(evaluate(n.left())) || isTruthy(evaluate(n.right()));
        }
        if (memory != null) memory.count(ScriptMemory.NUMBER);
        return binary(op, evaluate(n.left()), evaluate(n.right()));
    }

    /** An operator other than and/or, on its two values. */
    private Object binary(String op, Object left, Object right) {
        return switch (op) {
            case "==" -> same(left, right);
            case "!=" -> !same(left, right);
            case "<" -> compare(left, right) < 0;
            case "<=" -> compare(left, right) <= 0;
            case ">" -> compare(left, right) > 0;
            case ">=" -> compare(left, right) >= 0;
            case "+" -> {
                if (left instanceof String || right instanceof String) {
                    // the other side as print and ${...} write it: an object or a list as JSON
                    String l = formatOutput(left);
                    String r = formatOutput(right);
                    reserve(ScriptMemory.text((long) l.length() + r.length()));
                    yield l + r;
                }
                if (left instanceof Number l && right instanceof Number r) {
                    if (isFloatingPoint(l) || isFloatingPoint(r)) {
                        yield l.doubleValue() + r.doubleValue();
                    }
                    yield l.longValue() + r.longValue();
                }
                if (left instanceof java.util.List<?> l && right instanceof java.util.List<?> r) {
                    reserve(ScriptMemory.list((long) l.size() + r.size()));
                    java.util.List<Object> joined = new java.util.ArrayList<>(l);
                    joined.addAll(r);
                    yield joined;
                }
                if (left instanceof Map<?, ?> l && right instanceof Map<?, ?> r) {
                    // A new object: the left's fields, then the right's over them
                    reserve(ScriptMemory.object((long) l.size() + r.size()));
                    Map<Object, Object> merged = new LinkedHashMap<>(l);
                    merged.putAll(r);
                    yield merged;
                }
                throw new RuntimeException("+ adds numbers, joins strings, lists or objects, not " + kind(left) + " and " + kind(right));
            }
            case "-" -> {
                if (left instanceof Number l && right instanceof Number r) {
                    if (isFloatingPoint(l) || isFloatingPoint(r)) {
                        yield l.doubleValue() - r.doubleValue();
                    }
                    yield l.longValue() - r.longValue();
                }
                throw numbersOnly("- subtracts", left, right);
            }
            case "*" -> {
                if (left instanceof Number l && right instanceof Number r) {
                    if (isFloatingPoint(l) || isFloatingPoint(r)) {
                        yield l.doubleValue() * r.doubleValue();
                    }
                    yield l.longValue() * r.longValue();
                }
                throw numbersOnly("* multiplies", left, right);
            }
            case "/" -> {
                if (left instanceof Number l && right instanceof Number r) {
                    yield l.doubleValue() / r.doubleValue();
                }
                throw numbersOnly("/ divides", left, right);
            }
            default -> null;
        };
    }

    /** An operator given something else than two numbers: said here, not found later as a null far from its cause. */
    private static RuntimeException numbersOnly(String does, Object left, Object right) {
        return new RuntimeException(does + " numbers, not " + kind(left) + " and " + kind(right));
    }

    private Object evaluateUnaryOp(UnaryOpNode n) {
        Object operand = evaluate(n.operand());
        if ("not".equals(n.operator())) {
            return !isTruthy(operand);
        }
        return null;
    }

    private Object evaluateContains(ContainsNode n) {
        Object collection = evaluate(n.collection());
        Object item = evaluate(n.item());
        boolean res = false;
        if (collection instanceof String s && item != null) {
            res = new TextSearch(this, text(item)).next(s, 0) >= 0;
        } else if (collection instanceof Collection<?> col) {
            for (Object el : col) {
                checkCancelled();
                if (same(el, item)) {
                    res = true;
                    break;
                }
            }
        } else if (collection instanceof Map<?, ?> map) {
            res = item != null && map.containsKey(text(item));
        }
        return n.negated() ? !res : res;
    }

    /**
     * Equality as {@code ==} has it: numbers by value whatever their Java type (a JSON 1 equals a
     * script's 1), lists element by element, objects key by key.
     */
    boolean same(Object a, Object b) {
        if (a instanceof Number l && b instanceof Number r) {
            return Double.compare(l.doubleValue(), r.doubleValue()) == 0;
        }
        if (a instanceof List<?> l && b instanceof List<?> r) {
            if (l == r) return true;
            if (l.size() != r.size()) return false;
            for (int i = 0; i < l.size(); i++) {
                checkCancelled();
                if (!same(l.get(i), r.get(i))) return false;
            }
            return true;
        }
        if (a instanceof Map<?, ?> l && b instanceof Map<?, ?> r) {
            if (l == r) return true;
            if (l.size() != r.size()) return false;
            for (Map.Entry<?, ?> e : l.entrySet()) {
                checkCancelled();
                if (!r.containsKey(e.getKey()) || !same(e.getValue(), r.get(e.getKey()))) return false;
            }
            return true;
        }
        if (a instanceof ResponseObject l && b instanceof ResponseObject r) {
            return l == r || l.status() == r.status() && l.time() == r.time() && l.raw() == r.raw()
                    && l.headers().equals(r.headers()) && l.headerValues().equals(r.headerValues()) && same(l.body(), r.body());
        }
        return Objects.equals(a, b);
    }

    static String describe(Object o) {
        if (o == null) return "null";
        if (o instanceof String) return "a string";
        if (o instanceof Number) return "a number";
        if (o instanceof Boolean) return "a boolean";
        if (o instanceof List<?>) return "a list";
        if (o instanceof Map<?, ?>) return "an object";
        if (o instanceof org.bbrun.runtime.BinaryBody) return "bytes";
        if (o instanceof org.bbrun.runtime.WebSocketConnection) return "a websocket";
        if (o instanceof ResponseObject) return "a response";
        if (o instanceof ResourceRef ref) return "the resource " + ref.name();
        return o.getClass().getSimpleName();
    }

    private int compare(Object left, Object right) {
        if (left instanceof Number l && right instanceof Number r) {
            return Double.compare(l.doubleValue(), r.doubleValue());
        }
        if (left instanceof Comparable c && right != null && left.getClass().isAssignableFrom(right.getClass())) {
            return c.compareTo(right);
        }
        return 0;
    }

    private boolean isTruthy(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.doubleValue() != 0;
        if (o instanceof String s) return !s.isEmpty();
        if (o instanceof Collection<?> c) return !c.isEmpty();
        if (o instanceof Map<?, ?> m) return !m.isEmpty();
        return true;
    }

    /**
     * Resolves the value to validate/match against a model. When the expression
     * is exactly the current raw response of a resource bound to a mapping that
     * targets the model, the response is mapped into our domain first — mapping
     * becomes fully implicit.
     */
    private Object resolveForModel(ExpressionNode expression, String modelName) {
        if (isRawResponseBody(expression) && modelName != null) {
            String resName = context.getLastResponseResource();
            if (resName != null) {
                org.bbrun.validation.Mapping mapping =
                        context.getMappingRegistry().findMappingFor(resName, modelName);
                if (mapping != null) {
                    ResponseObject resp = context.getVariable("response") instanceof ResponseObject r ? r : null;
                    if (resp != null) {
                        return context.getMappingRegistry().apply(mapping, resp.body());
                    }
                }
            }
        }
        return evaluate(expression);
    }

    private boolean isRawResponseBody(ExpressionNode expression) {
        if (!(expression instanceof MemberAccessNode n)) return false;
        if (!"body".equals(n.member())) return false;
        return n.object() instanceof org.bbrun.ast.Expressions.IdentifierNode id && "response".equals(id.name());
    }

    public String interpolatePath(String rawPath) {
        if (rawPath == null) return "";
        return interpolate(rawPath);
    }

    /** Short {@code ${...}} expressions, parsed, by their text, for every script: the latest used of them. */
    private static final Map<String, ExpressionNode> INTERPOLATIONS = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ExpressionNode> eldest) {
            return size() > 1000;
        }
    });
    private static final int SHORT_EXPRESSION = 200;
    /** The longer ones of this script. */
    private final Map<String, ExpressionNode> longInterpolations = new HashMap<>();

    /** A {@code ${...}} expression, parsed: a loop does not parse its strings again. */
    private ExpressionNode parsed(String expression) {
        Map<String, ExpressionNode> known = expression.length() <= SHORT_EXPRESSION ? INTERPOLATIONS : longInterpolations;
        ExpressionNode parsed = known.get(expression);
        if (parsed == null) {
            parsed = org.bbrun.parser.ScriptParser.parseExpression(expression);
            known.put(expression, parsed);
        }
        return parsed;
    }

    /**
     * Fills every {@code ${expression}} of a string with the expression's value: text as it is,
     * numbers and booleans as written, objects and lists as JSON, null as nothing. {@code \${}
     * keeps a {@code ${} as it is.
     */
    public String interpolate(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            int open = text.indexOf("${", i);
            if (open < 0) {
                out.append(text, i, text.length());
                break;
            }
            if (open > 0 && text.charAt(open - 1) == '\\') {
                out.append(text, i, open - 1).append("${");
                i = open + 2;
                continue;
            }
            int close = org.bbrun.parser.ScriptParser.closingBrace(text, open + 2);
            if (close < 0) {
                out.append(text, i, text.length());
                break;
            }
            out.append(text, i, open);
            String inner = text.substring(open + 2, close).trim();
            if (inner.isEmpty()) throw new RuntimeException("${}: write an expression inside, like ${order.id}");
            ExpressionNode expression = parsed(inner);
            Object value = evaluate(expression);
            if (value != null) {
                String filled = formatOutput(value);
                reserve(2L * filled.length());
                out.append(filled);
            }
            i = close + 1;
        }
        reserve(ScriptMemory.text(out.length()));
        return out.toString();
    }


    // ========== Functions, assignment, responses and WebSockets ==========

    /** Registers the functions a script or an included file declares at its top, so it may call them before they appear. */
    private void defineFunctions(List<StatementNode> statements) {
        for (StatementNode s : statements) {
            if (s instanceof FunctionDeclNode f) context.defineFunction(f);
        }
    }

    private Object callFunction(FunctionDeclNode f, List<Object> args, int line) {
        if (args.size() != f.params().size()) {
            throw new RuntimeException(f.name() + "(" + String.join(", ", f.params()) + ") takes " + plural(f.params().size(), "argument")
                    + ", not " + args.size() + " (line " + line + ")");
        }
        if (context.functionDepth() >= MAX_FUNCTION_DEPTH) {
            throw new RuntimeException(f.name() + "() at line " + line + ": functions called each other " + MAX_FUNCTION_DEPTH
                    + " deep; does one call itself without end?");
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        for (int i = 0; i < args.size(); i++) parameters.put(f.params().get(i), args.get(i));
        context.pushFrame(parameters);
        try {
            for (StatementNode s : f.body()) executeStatement(s);
            return null;
        } catch (FunctionReturnSignal r) {
            return r.value;
        } catch (BreakSignal b) {
            return null; // a break outside a loop ends the function
        } finally {
            context.popFrame();
        }
    }

    /** {@code x = v}, {@code order.status = "paid"}, {@code order.items[0].qty = 2}. */
    private void executeAssign(AssignNode n) {
        Object value = evaluate(n.value());
        if (n.steps().isEmpty()) {
            context.setVariable(n.root(), value);
            return;
        }
        if (!context.hasVariable(n.root())) {
            throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: there is no variable " + n.root()
                    + " (let " + n.root() + " = {...} first)");
        }
        Object container = context.getVariable(n.root());
        StringBuilder where = new StringBuilder(n.root());
        List<AssignStep> steps = n.steps();
        for (int i = 0; i < steps.size() - 1; i++) {
            container = read(container, steps.get(i), where, n.line());
            if (container == null) {
                throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: " + where + " is null (set it to an object or a list first)");
            }
        }
        write(container, steps.get(steps.size() - 1), value, where, n);
    }

    private Object read(Object container, AssignStep step, StringBuilder where, int line) {
        if (step.member() != null) {
            where.append('.').append(step.member());
            if (container instanceof ResponseObject r) return responseMember(r, step.member());
            if (container instanceof Map<?, ?> m) return m.get(step.member());
            throw new RuntimeException("Line " + line + ": " + where + ": " + describe(container) + " has no fields");
        }
        Object index = evaluate(step.index());
        where.append('[').append(holdsOthers(index) ? describe(index) : cut(formatOutput(index), 100)).append(']');
        if (container instanceof List<?> l && index instanceof Number num) {
            int i = num.intValue();
            return i >= 0 && i < l.size() ? l.get(i) : null;
        }
        if (container instanceof Map<?, ?> m) return m.get(text(index));
        throw new RuntimeException("Line " + line + ": " + where + ": " + describe(container) + " has no items");
    }

    @SuppressWarnings("unchecked")
    private void write(Object container, AssignStep step, Object value, StringBuilder where, AssignNode n) {
        if (container instanceof ResponseObject) {
            throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: a response cannot change; "
                    + "change its body, or a copy (let b = response.body)");
        }
        try {
            if (step.member() != null) {
                if (!(container instanceof Map<?, ?> m)) {
                    throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: " + where + " is " + describe(container) + ", not an object");
                }
                if (memory != null) memory.count(80);
                ((Map<Object, Object>) m).put(step.member(), value);
                return;
            }
            Object index = evaluate(step.index());
            if (container instanceof List<?> l) {
                if (!(index instanceof Number num) || num.doubleValue() != Math.rint(num.doubleValue())) {
                    throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: a list's index is a whole number, not " + formatOutput(index));
                }
                int i = num.intValue();
                List<Object> list = (List<Object>) l;
                if (i >= 0 && i < list.size()) list.set(i, value);
                else if (i == list.size()) {
                    if (memory != null) memory.count(12);
                    list.add(value);
                }
                else throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: " + where + " has "
                            + plural(list.size(), "item") + "; set an index up to " + list.size() + " (the next one adds it)");
                return;
            }
            if (container instanceof Map<?, ?> m) {
                String key = text(index);
                if (memory != null) memory.count(80 + ScriptMemory.text(key.length()));
                ((Map<Object, Object>) m).put(key, value);
                return;
            }
            throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: " + where + " is " + describe(container) + ", not an object or a list");
        } catch (UnsupportedOperationException e) {
            throw new RuntimeException("Line " + n.line() + ": " + n.target() + " = ...: " + where + " cannot change (make a copy: + {} for an object, + [] for a list)");
        }
    }

    /** A response's members: status, headers, body, time, and its bytes. */
    private Object responseMember(ResponseObject resp, String name) {
        // The bytes of an answer that did not come as bytes are its body written out
        if (memory != null && ("bytes".equals(name) || "size".equals(name) || "sha256".equals(name))) {
            if (resp.raw() == null) memory.write(resp.body());
            if ("bytes".equals(name)) memory.reserve(ScriptMemory.text(resp.bytes().length * 4L / 3 + 4));
        }
        return switch (name) {
            case "status" -> resp.status();
            case "headers" -> resp.headers();
            case "headerValues" -> resp.headerValues();
            case "body" -> resp.body();
            case "time" -> resp.time();
            case "bytes" -> java.util.Base64.getEncoder().encodeToString(resp.bytes());
            case "size" -> resp.bytes().length;
            case "sha256" -> org.bbrun.runtime.BinaryBody.sha256(resp.bytes());
            default -> null;
        };
    }

    /** {@code ws.receive(ms)}, {@code ws.send(value)}, {@code ws.close()}. */
    private Object socketMethod(org.bbrun.runtime.WebSocketConnection socket, String method, MethodCallNode n) {
        List<Object> a = new ArrayList<>();
        for (ExpressionNode arg : n.arguments()) a.add(evaluate(arg));
        String who = socket.resource() + " websocket";
        return switch (method) {
            case "receive" -> {
                long wait = a.isEmpty() ? 5000 : Builtins.duration(a.get(0)).toMillis();
                long start = System.currentTimeMillis();
                Object message = socket.receive(wait);
                context.getOutput().line("CALL", who + " receive → " + (message == null
                        ? (socket.isOpen() ? "nothing within " + wait + " ms" : "closed " + socket.closeCode()
                            + (socket.closeReason() == null || socket.closeReason().isEmpty() ? "" : " " + socket.closeReason()))
                        : shortText(message)) + " (" + (System.currentTimeMillis() - start) + " ms)");
                yield message;
            }
            case "send" -> {
                if (a.size() != 1) throw new RuntimeException("send(message) takes one argument, at line " + n.line());
                socket.send(a.get(0));
                context.getOutput().line("CALL", who + " send " + shortText(a.get(0)));
                yield null;
            }
            case "close" -> {
                socket.close();
                context.getOutput().line("CALL", who + " close");
                yield null;
            }
            default -> throw new RuntimeException("No method " + method + "() on a websocket at line " + n.line()
                    + ": it has receive(ms), send(message) and close()");
        };
    }

    private String generateRandomString(int length) {
        if (length < 0) throw new RuntimeException("randomString(" + length + "): a length is 0 or more");
        String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        reserve(2 * ScriptMemory.text(length));
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            if ((i & 0xFFFF) == 0xFFFF) checkCancelled();
            sb.append(chars.charAt(random.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private String formatOutput(Object o) {
        if (o instanceof String s) return s;
        if (o instanceof Number || o instanceof Boolean) return String.valueOf(o);
        if (o instanceof org.bbrun.runtime.BinaryBody || o instanceof org.bbrun.runtime.WebSocketConnection
                || o instanceof ResourceRef) return o.toString();
        if (o instanceof ResponseObject r) {
            Map<String, Object> shown = new LinkedHashMap<>();
            shown.put("status", r.status());
            shown.put("headers", r.headers());
            shown.put("body", r.body() instanceof org.bbrun.runtime.WebSocketConnection w ? w.toString() : r.body());
            shown.put("time", r.time());
            write(shown);
            return Json.write(shown);
        }
        write(o);
        return Json.write(o);
    }
}
