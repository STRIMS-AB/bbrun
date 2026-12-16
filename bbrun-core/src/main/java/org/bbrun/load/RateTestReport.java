package org.bbrun.load;

import java.util.List;

/**
 * A load test by rate: its steps in order, the highest rate held ({@code 0} when not even the first
 * was), why the last step was the limit (null when every step held), and whether it was stopped
 * (Ctrl-C) before its steps were done: then its last step is partial and not judged.
 */
public record RateTestReport(List<StepReport> steps, int held, String limit, boolean stopped) {

    public RateTestReport {
        steps = steps != null ? List.copyOf(steps) : List.of();
    }

    /** The step of the highest rate held, or null. */
    public StepReport heldStep() {
        for (int i = steps.size() - 1; i >= 0; i--) {
            if (steps.get(i).rate() == held) return steps.get(i);
        }
        return null;
    }
}
