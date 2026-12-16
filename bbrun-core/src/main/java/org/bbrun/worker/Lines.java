package org.bbrun.worker;

/**
 * bbrun's log levels as srun's ({@code DEBUG}, {@code INFO}, {@code WARN}, {@code ERROR}),
 * the way the platform's own worker writes them: a call is {@code DEBUG}; a goal, a step
 * and the end are {@code INFO}, their message saying which.
 */
final class Lines {

    private Lines() {
    }

    static LogBuffer.Line of(String bbrunLevel, String message, long at) {
        return switch (bbrunLevel == null ? "INFO" : bbrunLevel) {
            case "CALL", "DEBUG" -> new LogBuffer.Line("DEBUG", message, at);
            case "GOAL" -> new LogBuffer.Line("INFO", "Goal: " + message, at);
            case "STEP" -> new LogBuffer.Line("INFO", "Step: " + message, at);
            case "CLEAN" -> new LogBuffer.Line("INFO", "Cleanup: " + message.replaceFirst("^cleanup of ", ""), at);
            case "DONE" -> new LogBuffer.Line("INFO", "Done: " + message, at);
            case "WARN" -> new LogBuffer.Line("WARN", message, at);
            case "ERROR" -> new LogBuffer.Line("ERROR", message, at);
            default -> new LogBuffer.Line("INFO", message, at);
        };
    }
}
