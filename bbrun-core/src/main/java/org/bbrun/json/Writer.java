package org.bbrun.json;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The writer. Its text is the one bbrun has always written, which scripts, srun and the files a run
 * leaves rely on:
 * <ul>
 * <li>a null value in a map, a record or an object is left out; a null in a list is written;</li>
 * <li>pretty puts every member and element on its own line, indented with tabs, with no space after
 * {@code :}; an empty map or list is {@code {}} or {@code []}, while a map whose every value was
 * left out, an empty set, an empty array, an empty list that is a member declared as a
 * {@code List}, and an object with no member written hold an empty line;</li>
 * <li>a double as {@link Double#toString(double)} ({@code 180.0}, {@code 1.0E20}), NaN and the
 * infinities as {@code null}; a BigDecimal of fewer than 19 digits and no exponent as its digits
 * ({@code 0.0000001}), another as {@link BigDecimal#toString()} ({@code 1E+3});</li>
 * <li>map keys as strings ({@code {"200":5}}); an enum by its name; a UUID and a URI as text;</li>
 * <li>a {@code LocalDateTime} as {@code 2026-12-04 10:05:06.120}, a {@code java.util.Date} (in the
 * JVM's time zone) as {@code 2026-12-04 10:05:06.12}; a time always with its seconds, in
 * {@code OffsetDateTime} and {@code ZonedDateTime} too ({@code 2026-12-04T10:05:00Z}, a zone by
 * its name with no offset: {@code 2026-12-04T10:05:06[Europe/Stockholm]}); an {@code Instant}, a
 * {@code LocalDate}, a {@code Duration} and a {@code Period} as their {@code toString()};</li>
 * <li>a record as its components and its public {@code isX()} and {@code getX()} methods, each by its
 * own name; another object as its public fields and getters ({@code getName()} and
 * {@code isOpen()} as {@code name} and {@code open}); members in the order of their names. An object
 * whose members cannot be read (a class closed to reflection, or one a native executable has no
 * reflection data for) is written as the string of its {@code toString()};</li>
 * <li>a primitive array on one line, even pretty, except as a member of a record or an object;</li>
 * <li>only {@code "}, {@code \}, and the characters below U+0020 are escaped ({@code \b \f \n \r \t},
 * the others {@code \}{@code u00xx}); {@code /} and every other character are written as they are.</li>
 * </ul>
 */
final class Writer {

    /** Deeper values are refused: a value that holds itself fails instead of exhausting the stack. */
    static final int MAX_DEPTH = 2048;

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss");
    /** A class whose members cannot be read. */
    private static final Member[] UNREADABLE = new Member[0];

    private final StringBuilder out = new StringBuilder(256);
    private final boolean pretty;
    private int level;

    private Writer(boolean pretty) {
        this.pretty = pretty;
    }

    static String write(Object value, boolean pretty) {
        Writer writer = new Writer(pretty);
        writer.value(value, false);
        return writer.out.toString();
    }

    /** One value; {@code spread} for the value of a member declared as a primitive array or a {@code List} (see {@link Member}). */
    private void value(Object value, boolean spread) {
        switch (value) {
            case null -> out.append("null");
            case String s -> string(s);
            case Boolean b -> out.append(b.booleanValue());
            case Integer i -> out.append(i.intValue());
            case Long l -> out.append(l.longValue());
            case Double d -> number(d);
            case Float f -> number(f);
            case BigDecimal d -> out.append(d.scale() >= 0 && d.precision() < 19 ? d.toPlainString() : d.toString());
            case Number n -> out.append(n.toString());
            case Map<?, ?> map -> object(map);
            case List<?> list -> array(list, !spread);
            case Iterable<?> items -> array(items, false);
            case Optional<?> optional -> value(optional.orElse(null), spread);
            case Enum<?> e -> string(e.name());
            case CharSequence s -> string(s.toString());
            case Character c -> string(c.toString());
            case java.sql.Date d -> string(d.toLocalDate().toString());
            case java.sql.Time t -> string(t.toLocalTime().format(SECONDS));
            case java.sql.Timestamp t -> string(dayAndTime(t.toLocalDateTime()));
            case Date d -> string(dayAndTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(d.getTime()), ZoneId.systemDefault())));
            case LocalDateTime t -> string(t.toLocalDate() + " " + time(t.toLocalTime()));
            case LocalTime t -> string(time(t));
            case OffsetDateTime t -> string(t.toLocalDate() + "T" + time(t.toLocalTime()) + t.getOffset().getId());
            case OffsetTime t -> string(time(t.toLocalTime()) + t.getOffset().getId());
            case ZonedDateTime t -> string(t.toLocalDate() + "T" + time(t.toLocalTime())
                    + (t.getZone() instanceof ZoneOffset offset ? offset.getId() : "[" + t.getZone().getId() + "]"));
            case Instant t -> string(t.toString());
            case LocalDate t -> string(t.toString());
            case ZoneId z -> string(z.getId());
            case Duration d -> string(d.toString());
            case Period p -> string(p.toString());
            case UUID u -> string(u.toString());
            case URI u -> string(u.toString());
            default -> {
                if (value.getClass().isArray()) {
                    array(value, spread);
                } else {
                    members(value);
                }
            }
        }
    }

    private void number(double d) {
        if (Double.isFinite(d)) {
            out.append(Double.toString(d));
        } else {
            out.append("null");
        }
    }

    private void number(float f) {
        if (Float.isFinite(f)) {
            out.append(Float.toString(f));
        } else {
            out.append("null");
        }
    }

    private void object(Map<?, ?> map) {
        open('{');
        boolean any = false;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            member(any, key(entry.getKey()));
            any = true;
            value(value, false);
        }
        if (!any && !map.isEmpty()) {
            newLine();
        }
        close(any || !map.isEmpty(), '}');
    }

    private static String key(Object key) {
        return key instanceof Enum<?> e ? e.name() : String.valueOf(key);
    }

    /** An empty list is {@code []}; another empty collection holds an empty line when pretty. */
    private void array(Iterable<?> items, boolean list) {
        open('[');
        boolean any = false;
        for (Object item : items) {
            element(any);
            any = true;
            value(item, false);
        }
        if (!any && !list) {
            newLine();
        }
        close(any || !list, ']');
    }

    private void array(Object array, boolean spread) {
        int length = Array.getLength(array);
        if (!spread && array.getClass().getComponentType().isPrimitive()) {
            out.append('[');
            for (int i = 0; i < length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                value(Array.get(array, i), false);
            }
            out.append(']');
            return;
        }
        open('[');
        for (int i = 0; i < length; i++) {
            element(i > 0);
            value(Array.get(array, i), false);
        }
        if (length == 0) {
            newLine();
        }
        close(true, ']');
    }

    /** A record or another object, by its members. */
    private void members(Object value) {
        Member[] members = MEMBERS.get(value.getClass());
        if (members == UNREADABLE) {
            string(String.valueOf(value));
            return;
        }
        open('{');
        boolean any = false;
        for (Member member : members) {
            Object v = member.get(value);
            if (v == null) {
                continue;
            }
            member(any, member.name());
            any = true;
            value(v, member.spread());
        }
        if (!any) {
            newLine();
        }
        close(true, '}');
    }

    private void open(char bracket) {
        out.append(bracket);
        if (++level > MAX_DEPTH) {
            throw new JsonException("A value nested deeper than " + MAX_DEPTH + " levels: does it hold itself?");
        }
    }

    private void member(boolean comma, String name) {
        element(comma);
        string(name);
        out.append(':');
    }

    private void element(boolean comma) {
        if (comma) {
            out.append(',');
        }
        newLine();
    }

    private void close(boolean any, char bracket) {
        level--;
        if (any) {
            newLine();
        }
        out.append(bracket);
    }

    private void newLine() {
        if (pretty) {
            out.append('\n');
            for (int i = 0; i < level; i++) {
                out.append('\t');
            }
        }
    }

    private void string(String s) {
        out.append('"');
        int start = 0;
        int length = s.length();
        for (int i = 0; i < length; i++) {
            char c = s.charAt(i);
            if (c != '"' && c != '\\' && c >= 0x20) {
                continue;
            }
            out.append(s, start, i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xF]);
            }
            start = i + 1;
        }
        out.append(s, start, length);
        out.append('"');
    }

    /** {@code 10:05:06}, seconds always, and the fraction of the second in 3, 6 or 9 digits. */
    private static String time(LocalTime time) {
        return time.format(SECONDS) + fraction(time.getNano());
    }

    /**
     * A {@code java.util.Date} or a {@code Timestamp}: {@code 2026-12-04 10:05:06}, its milliseconds
     * without their trailing zeros ({@code .12}), finer digits in 6 or 9.
     */
    private static String dayAndTime(LocalDateTime time) {
        String text = time.toLocalDate() + " " + time.format(SECONDS);
        int nano = time.getNano();
        if (nano % 1_000_000 != 0) {
            return text + fraction(nano);
        }
        String millis = fraction(nano);     // "" or ".120": never ".000"
        int end = millis.length();
        while (end > 0 && millis.charAt(end - 1) == '0') {
            end--;
        }
        return text + millis.substring(0, end);
    }

    /** {@code .120}, {@code .000004}, {@code .000000010}: as {@code LocalTime} writes it; nothing when 0. */
    private static String fraction(int nano) {
        if (nano == 0) {
            return "";
        }
        String digits = String.valueOf(nano + 1_000_000_000).substring(1);
        return "." + (nano % 1_000_000 == 0 ? digits.substring(0, 3) : nano % 1000 == 0 ? digits.substring(0, 6) : digits);
    }

    /**
     * A member of a record or an object: its name and how to read it. {@code spread} is true for a
     * member declared as a primitive array or a {@code List}: such an array is laid out like a list,
     * and such an empty list holds an empty line when pretty.
     */
    private record Member(String name, Method method, Field field, boolean spread) {

        static Member of(String name, Method method) {
            method.setAccessible(true);
            return new Member(name, method, null, spread(method.getReturnType()));
        }

        static Member of(Field field) {
            field.setAccessible(true);
            return new Member(field.getName(), null, field, spread(field.getType()));
        }

        Object get(Object owner) {
            try {
                return method != null ? method.invoke(owner) : field.get(owner);
            } catch (InvocationTargetException e) {
                throw new JsonException("Cannot write a " + owner.getClass().getName() + " as JSON: reading its "
                        + name + " failed: " + e.getCause(), e.getCause());
            } catch (IllegalAccessException e) {
                throw new JsonException("Cannot write a " + owner.getClass().getName() + " as JSON: " + e.getMessage(), e);
            }
        }

        private static boolean spread(Class<?> type) {
            return type == List.class || type.isArray() && type.getComponentType().isPrimitive();
        }
    }

    private static final ClassValue<Member[]> MEMBERS = new ClassValue<>() {
        @Override
        protected Member[] computeValue(Class<?> type) {
            try {
                return type.isRecord() ? recordMembers(type) : objectMembers(type);
            } catch (RuntimeException | LinkageError unreadable) {
                // closed to reflection, or a native executable with no reflection data for the class
                return UNREADABLE;
            }
        }
    };

    /** Its components, then its public isX() and getX() methods, each by its own name. */
    private static Member[] recordMembers(Class<?> type) {
        Map<String, Member> members = new TreeMap<>();
        for (RecordComponent component : type.getRecordComponents()) {
            members.put(component.getName(), Member.of(component.getName(), component.getAccessor()));
        }
        for (Method method : type.getMethods()) {
            String name = method.getName();
            if (isReader(method) && !members.containsKey(name) && property(method) != null) {
                members.put(name, Member.of(name, method));
            }
        }
        return members.values().toArray(Member[]::new);
    }

    /** Its public fields and getters: {@code getName()} as {@code name}, {@code isOpen()} as {@code open}. */
    private static Member[] objectMembers(Class<?> type) {
        Map<String, Member> members = new TreeMap<>();
        for (Field field : type.getFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                members.put(field.getName(), Member.of(field));
            }
        }
        for (Method method : type.getMethods()) {
            String property = isReader(method) ? property(method) : null;
            if (property != null) {
                String name = decapitalize(property);
                members.put(name, Member.of(name, method));     // a getter wins over a field of its name
            }
        }
        return members.values().toArray(Member[]::new);
    }

    /** A public method that takes nothing and returns something, Object's own left out. */
    private static boolean isReader(Method method) {
        return !Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0
                && method.getReturnType() != void.class && method.getDeclaringClass() != Object.class
                && !method.isBridge();
    }

    /** What follows {@code get}, or {@code is} on a method that returns a boolean; null for another method. */
    private static String property(Method method) {
        String name = method.getName();
        if (name.startsWith("get") && name.length() > 3) {
            return name.substring(3);
        }
        Class<?> type = method.getReturnType();
        if (name.startsWith("is") && name.length() > 2 && (type == boolean.class || type == Boolean.class)) {
            return name.substring(2);
        }
        return null;
    }

    /** As JavaBeans name a property: {@code Name} is {@code name}, {@code URL} stays {@code URL}. */
    private static String decapitalize(String name) {
        if (name.length() > 1 && Character.isUpperCase(name.charAt(0)) && Character.isUpperCase(name.charAt(1))) {
            return name;
        }
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }
}
