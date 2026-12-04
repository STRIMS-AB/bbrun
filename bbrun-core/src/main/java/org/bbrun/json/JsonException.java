package org.bbrun.json;

/**
 * Text that is not JSON, or a value that cannot be written as JSON. A syntax error knows where the
 * text stops being JSON: {@link #line()} and {@link #column()}, both counted from 1, point at the
 * character that is wrong. Other errors have no place, and both are 0.
 */
public final class JsonException extends RuntimeException {

    private final int line;
    private final int column;

    JsonException(String message) {
        this(message, 0, 0);
    }

    JsonException(String message, Throwable cause) {
        super(message, cause);
        this.line = 0;
        this.column = 0;
    }

    JsonException(String message, int line, int column) {
        super(line > 0 ? message + " (line " + line + ", column " + column + ")" : message);
        this.line = line;
        this.column = column;
    }

    /** The line of the wrong character, from 1; 0 when the error has no place in the text. */
    public int line() {
        return line;
    }

    /** The column of the wrong character in its line, from 1; 0 when the error has no place. */
    public int column() {
        return column;
    }
}
