package org.bbrun.worker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LinesTest {

    private static String line(String bbrunLevel, String message) {
        LogBuffer.Line line = Lines.of(bbrunLevel, message, 42);
        assertEquals(42, line.at());
        return line.level() + " " + line.message();
    }

    @Test
    void bbrunLevelsBecomeSruns() {
        assertEquals("DEBUG shopApi.get /products/P100 → 200 (12 ms)", line("CALL", "shopApi.get /products/P100 → 200 (12 ms)"));
        assertEquals("INFO 412 transfers written", line("INFO", "412 transfers written"));
        assertEquals("WARN stock is low", line("WARN", "stock is low"));
        assertEquals("ERROR Assertion failed at line 3", line("ERROR", "Assertion failed at line 3"));
    }

    @Test
    void aGoalAStepAndTheEndAreInfoAndSayWhich() {
        assertEquals("INFO Goal: A customer buys two mugs", line("GOAL", "A customer buys two mugs"));
        assertEquals("INFO Step: Place the order", line("STEP", "Place the order"));
        assertEquals("INFO Done: passed in 40 ms · 2 assertions · 3 requests", line("DONE", "passed in 40 ms · 2 assertions · 3 requests"));
    }

    @Test
    void anythingElseIsInfo() {
        assertEquals("INFO hello", line("TRACE", "hello"));
        assertEquals("INFO hello", line(null, "hello"));
    }
}
