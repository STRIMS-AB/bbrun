package org.bbrun.worker;

import org.bbrun.config.EnvironmentConfig;
import org.bbrun.config.ResourceDefinition;
import org.bbrun.json.Json;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A query: one read of one resource, answered with numbers only. A {@code select} reads a
 * database with one SELECT statement that returns one row: every column of that row is a
 * field of the answer, under the column's name. A {@code get} reads an HTTP service with one
 * GET: its fields say which values of the JSON answer are kept, each by its name and where
 * it is. No query says what type a field is: the value read says it, a number or a date.
 *
 * <p>A query lives where its resource's configuration lives. One written outside, in the
 * task's payload ({@link #typed}), names a key of kfig as its resource. One the worker keeps
 * ({@link #kept}) is written in the worker's own configuration, names a resource of that
 * configuration, and is asked for by its name alone.
 *
 * @param name     the name of a query the worker keeps; null for one written outside
 * @param resource a key of kfig ({@code orders/db}) for a query written outside; a resource
 *                 of the worker's configuration for one it keeps
 * @param select   the statement, for a database; else null
 * @param get      the path, for an HTTP service; else null
 * @param fields   the values kept of an HTTP answer; none for a select, whose columns are its fields
 */
record Query(String name, String resource, String select, String get, List<Field> fields) {

    /**
     * A value of an HTTP answer that is kept.
     *
     * @param path where the value is in the JSON body ({@code queue.depth},
     *             {@code items.0.count}); null when it is under the field's name
     */
    record Field(String name, String path) {}

    /** A query that is not written as one: the message says what to change. */
    static final class NotRight extends IllegalArgumentException {
        NotRight(String message) {
            super(message);
        }
    }

    static final int MAX_SELECT = 4096;
    static final int MAX_GET = 1024;
    static final int MAX_FIELDS = 16;
    private static final int MAX_PATH = 200;

    /** The name of a query a worker keeps. */
    static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_-]{0,63}");
    /** The name of a field: the one a get declares, and the one a column of a select must have. */
    static final Pattern FIELD = Pattern.compile("[a-z][a-z0-9_]{0,39}");
    /** What every answer may have of its own: a field of that name would hide it. */
    static final Set<String> ANSWERS_OWN = Set.of("status", "ms");
    private static final Pattern STARTS_WITH_SELECT = Pattern.compile("(?is)select\\b.*");
    private static final Pattern FIRST_WORD = Pattern.compile("[A-Za-z]{1,20}");
    private static final String ONE_OR_THE_OTHER = "a query reads a database with select or an HTTP service with get";
    private static final String WRITTEN_SO = "a query has its resource and a select, or a get and its fields";
    private static final String NONE_OF_A_SELECT = " has fields beside its select: a select declares none, its columns are its fields";

    /** {@code database} or {@code http}: what the query reads. */
    String kind() {
        return select != null ? "database" : "http";
    }

    // ---------------------------------------------------------------
    // Written outside
    // ---------------------------------------------------------------

    /**
     * The query a task brings, written outside: {@code {"resource": "orders/db", "select": "…"}},
     * or {@code {"resource": "orders/erp", "get": "/health", "fields": [{"name": "depth",
     * "path": "queue.depth"}]}}, where a field without a {@code path} is read under its name.
     * Its resource is a key of kfig, whatever its name.
     *
     * @throws NotRight when it is not written so
     */
    static Query typed(Map<String, Object> query) {
        String subject = "The query";
        if (query.get("resource") == null) {
            throw new NotRight(subject + " names no resource: its resource is a key of kfig, <scope>/<key>, like orders/db");
        }
        if (!(query.get("resource") instanceof String key) || !Runs.KEY.matcher(key).matches()) {
            throw new NotRight(subject + " names the resource " + shown(query.get("resource"))
                    + ": a key of kfig is written <scope>/<key>, like orders/db");
        }
        oneOrTheOther(subject, query.get("select"), query.get("get"));
        List<Field> fields = new ArrayList<>();
        Object given = query.get("fields");
        if (given != null) {
            if (query.get("select") != null) throw new NotRight(subject + NONE_OF_A_SELECT);
            if (!(given instanceof List<?> list)) {
                throw new NotRight(subject + " has fields that are not a list, like [{\"name\": \"depth\", \"path\": \"queue.depth\"}]");
            }
            refuseTooMany(subject, list.size());
            for (Object each : list) {
                if (!(each instanceof Map<?, ?> field)) {
                    throw new NotRight(subject + " has a field " + shown(each) + ": a field has its name and its path, like "
                            + "{\"name\": \"depth\", \"path\": \"queue.depth\"}");
                }
                add(subject, fields, field.get("name"), field.get("path"));
                for (Object holds : field.keySet()) {
                    if (!Set.of("name", "path").contains(String.valueOf(holds)) && field.get(holds) != null) {
                        throw new NotRight(subject + " has the field " + field.get("name") + " with " + shown(holds)
                                + ": a field has its name and its path, and takes its type from its value");
                    }
                }
            }
        }
        return checked(subject, null, key, query.get("select"), query.get("get"), fields);
    }

    // ---------------------------------------------------------------
    // Kept by the worker
    // ---------------------------------------------------------------

    /**
     * A query of the worker's configuration, {@code name} with what {@code queries:} holds for
     * it: its {@code resource} (one of {@code environment}) and a {@code select}, or a
     * {@code get} and its {@code fields}, each name with its path ({@code depth: queue.depth});
     * a field written without a path is read under its name.
     *
     * @throws NotRight when it is not written so, or its resource is not one it can read
     */
    static Query kept(String name, Object written, EnvironmentConfig environment) {
        if (!NAME.matcher(name).matches()) {
            throw new NotRight("A query's name is 1 to 64 lowercase letters, digits, _ and -, starting with a letter: not " + shown(name));
        }
        String subject = "The query " + name;
        if (!(written instanceof Map<?, ?> query)) {
            throw new NotRight(subject + " is not written as a query: " + WRITTEN_SO);
        }
        for (Object holds : query.keySet()) {
            if (!Set.of("resource", "select", "get", "fields").contains(String.valueOf(holds))) {
                throw new NotRight(subject + " has " + shown(holds) + ": " + WRITTEN_SO);
            }
        }
        Object resource = query.get("resource");
        if (!(resource instanceof String) || ((String) resource).isBlank()) {
            throw new NotRight(subject + " names no resource: its resource is one of the worker's configuration");
        }
        boolean select = query.get("select") != null;
        oneOrTheOther(subject, query.get("select"), query.get("get"));
        List<Field> fields = new ArrayList<>();
        Object given = query.get("fields");
        if (given != null) {
            if (select) throw new NotRight(subject + NONE_OF_A_SELECT);
            if (!(given instanceof Map<?, ?> named)) {
                throw new NotRight(subject + " has fields that are not names and paths, like { depth: queue.depth }");
            }
            refuseTooMany(subject, named.size());
            // A field written with nothing after its name is read under its name
            named.forEach((field, path) -> add(subject, fields, field, path instanceof String text && text.isEmpty() ? null : path));
        }
        Query checked = checked(subject, name, ((String) resource).strip(), query.get("select"), query.get("get"), fields);

        ResourceDefinition definition = environment.resources().get(checked.resource());
        if (definition == null) {
            List<String> has = environment.resources().keySet().stream().sorted().toList();
            throw new NotRight(subject + " reads the resource " + shown(checked.resource()) + ", and the environment "
                    + environment.name() + " has none of that name; it has: " + (has.isEmpty() ? "none" : String.join(", ", has)));
        }
        String kind = kind(definition);
        if (kind == null) {
            String type = definition.resolvedType();
            throw new NotRight(subject + " reads the resource " + checked.resource() + ", "
                    + ("aeiou".indexOf(type.charAt(0)) >= 0 ? "an " : "a ") + type + ": a query reads a database or an HTTP service");
        }
        if (!kind.equals(checked.kind())) {
            throw new NotRight(subject + (select
                    ? " has a select, and its resource " + checked.resource() + " is an HTTP service: a select reads a database"
                    : " has a get, and its resource " + checked.resource() + " is a database: a get reads an HTTP service"));
        }
        if (kind.equals("http") && (definition.baseUrl() == null || definition.baseUrl().isBlank())) {
            throw new NotRight(subject + " reads the resource " + checked.resource() + ", which has no baseUrl: a get is a path on it");
        }
        return checked;
    }

    /** {@code database} or {@code http} for a resource a query can read; null for another kind. */
    static String kind(ResourceDefinition resource) {
        return switch (resource.resolvedType()) {
            case "sql", "database" -> "database";
            case "http" -> "http";
            default -> null;
        };
    }

    // ---------------------------------------------------------------
    // What both are checked for
    // ---------------------------------------------------------------

    private static void oneOrTheOther(String subject, Object select, Object get) {
        if (select != null && get != null) throw new NotRight(subject + " has both a select and a get: " + ONE_OR_THE_OTHER);
        if (select == null && get == null) throw new NotRight(subject + " has neither a select nor a get: " + ONE_OR_THE_OTHER);
    }

    private static void refuseTooMany(String subject, int fields) {
        if (fields > MAX_FIELDS) {
            throw new NotRight(subject + " has " + fields + " fields: a get has at most " + MAX_FIELDS);
        }
    }

    private static void add(String subject, List<Field> fields, Object name, Object path) {
        if (!(name instanceof String field) || !FIELD.matcher(field).matches()) {
            throw new NotRight(subject + " has a field " + shown(name)
                    + ": a field's name is 1 to 40 lowercase letters, digits and _, starting with a letter");
        }
        if (ANSWERS_OWN.contains(field)) {
            throw new NotRight(subject + " has a field " + field + ": an answer has its own " + field + ", so no field is named status or ms");
        }
        if (fields.stream().anyMatch(other -> other.name().equals(field))) {
            throw new NotRight(subject + " has the field " + field + " twice");
        }
        String where = null;
        if (path != null) {
            // text, or the position in a list written as a number
            where = path instanceof String || path instanceof Number ? String.valueOf(path) : "";
            if (where.isEmpty() || where.length() > MAX_PATH || where.startsWith(".") || where.endsWith(".") || where.contains("..")
                    || where.chars().anyMatch(c -> c < ' ' || c == 127)) {
                throw new NotRight(subject + " has the field " + field + " with the path " + shown(path)
                        + ": a path is keys and positions joined by dots, like queue.depth or items.0.count");
            }
        }
        fields.add(new Field(field, where));
    }

    private static Query checked(String subject, String name, String resource, Object select, Object get, List<Field> fields) {
        if (select != null) return new Query(name, resource, statement(subject, select), null, List.of());
        return new Query(name, resource, null, path(subject, get), List.copyOf(fields));
    }

    /** The one statement of a select, without the {@code ;} that ends it. */
    private static String statement(String subject, Object select) {
        String not = subject + " has a select that is not one SELECT statement: ";
        if (!(select instanceof String text)) throw new NotRight(not + "it is not text");
        if (text.length() > MAX_SELECT) {
            throw new NotRight(subject + " has a select of " + text.length() + " characters: a select has at most " + MAX_SELECT);
        }
        String statement = text.strip();
        while (statement.endsWith(";")) statement = statement.substring(0, statement.length() - 1).stripTrailing();
        if (statement.isEmpty()) throw new NotRight(not + "it is empty");
        if (!STARTS_WITH_SELECT.matcher(statement).matches()) {
            Matcher word = FIRST_WORD.matcher(statement);
            throw new NotRight(not + (word.lookingAt() && !word.group().equalsIgnoreCase("select")
                    ? "it starts with " + word.group().toUpperCase(Locale.ROOT) : "it does not start with SELECT"));
        }
        // Not read as SQL: a ';' inside a text of the statement is refused too, and no statement hides behind one
        if (statement.indexOf(';') >= 0) throw new NotRight(not + "it has a ';' in it");
        return statement;
    }

    /** The path of a get, on its service: nothing that names another host or climbs out of a folder. */
    private static String path(String subject, Object get) {
        String not = subject + " has a get that is not a path of its service: a get starts with / and has no host and no .. in it";
        if (!(get instanceof String path)) throw new NotRight(not);
        if (path.length() > MAX_GET) {
            throw new NotRight(subject + " has a get of " + path.length() + " characters: a get has at most " + MAX_GET);
        }
        if (!path.startsWith("/") || path.startsWith("//")) throw new NotRight(not);
        if (path.chars().anyMatch(c -> c <= ' ' || c > '~' || c == '\\' || c == '#')) throw new NotRight(not);
        int query = path.indexOf('?');
        for (String segment : (query < 0 ? path : path.substring(0, query)).split("/")) {
            if (segment.replaceAll("(?i)%2e", ".").equals("..")) throw new NotRight(not);
        }
        try {
            URI uri = new URI("http://service" + path);
            if (!"service".equals(uri.getHost()) || uri.getPort() != -1 || uri.getUserInfo() != null) throw new NotRight(not);
        } catch (URISyntaxException e) {
            throw new NotRight(not);
        }
        return path;
    }

    /** What the worker says it keeps of this query: its name and what it reads; never the statement, the path, the resource or a field. */
    Map<String, Object> held() {
        return Runs.object("name", name, "kind", kind());
    }

    /** A value as it was written, for a message: its JSON, cut short. */
    static String shown(Object value) {
        if (value == null) return "(none)";
        String text;
        try {
            text = Json.write(value);
        } catch (RuntimeException notJson) {
            text = String.valueOf(value);
        }
        return text.length() > 60 ? text.substring(0, 60) + "…" : text;
    }
}
