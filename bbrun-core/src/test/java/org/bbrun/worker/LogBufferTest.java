package org.bbrun.worker;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogBufferTest {

    private static LogBuffer with(int lines) {
        LogBuffer log = new LogBuffer();
        for (int i = 1; i <= lines; i++) log.add("INFO", "line " + i);
        return log;
    }

    private static List<String> messages(LogBuffer.Batch batch) {
        return batch.lines().stream().map(LogBuffer.Line::message).toList();
    }

    @Test
    void aBatchHoldsAtMost500LinesOldestFirst() {
        LogBuffer log = with(1_201);
        LogBuffer.Batch first = log.next();
        assertEquals(500, first.lines().size());
        assertEquals("line 1", first.lines().getFirst().message());
        assertEquals("line 500", first.lines().getLast().message());
        log.sent(first);

        LogBuffer.Batch second = log.next();
        assertEquals(500, second.lines().size());
        assertEquals("line 501", second.lines().getFirst().message());
        log.sent(second);

        LogBuffer.Batch third = log.next();
        assertEquals(201, third.lines().size());
        assertEquals("line 1201", third.lines().getLast().message());
        log.sent(third);

        assertTrue(log.isEmpty());
        assertTrue(log.next().isEmpty());
    }

    @Test
    void aBatchThatWasNotSentComesAgainWithWhatWasWrittenSince() {
        LogBuffer log = with(3);
        assertEquals(List.of("line 1", "line 2", "line 3"), messages(log.next()));
        log.add("WARN", "line 4");        // the call failed; the script went on
        LogBuffer.Batch again = log.next();
        assertEquals(List.of("line 1", "line 2", "line 3", "line 4"), messages(again));
        log.sent(again);
        assertTrue(log.isEmpty());
    }

    @Test
    void linesWrittenWhileABatchTravelsStay() {
        LogBuffer log = with(2);
        LogBuffer.Batch batch = log.next();
        log.add("INFO", "line 3");
        log.sent(batch);
        assertEquals(List.of("line 3"), messages(log.next()));
    }

    @Test
    void aLineIsCutTo4000CharactersAndAnEmptyOneIsNotKept() {
        LogBuffer log = new LogBuffer();
        log.add("INFO", "x".repeat(10_000));
        log.add("INFO", "");
        log.add("INFO", null);
        LogBuffer.Batch batch = log.next();
        assertEquals(1, batch.lines().size());
        assertEquals(4_000, batch.lines().getFirst().message().length());
    }

    @Test
    void aBatchStaysWellUnderSrunsRequestLimit() {
        LogBuffer log = new LogBuffer();
        for (int i = 0; i < 400; i++) log.add("INFO", "é".repeat(4_000));       // 8,000 bytes each
        int sent = 0;
        while (!log.isEmpty()) {
            LogBuffer.Batch batch = log.next();
            int bytes = batch.lines().stream().mapToInt(line -> line.message().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
            assertTrue(bytes <= LogBuffer.MAX_BATCH_BYTES, bytes + " bytes in one call");
            assertFalse(batch.isEmpty());
            sent += batch.lines().size();
            log.sent(batch);
        }
        assertEquals(400, sent);
    }

    @Test
    void bbrunLevelsAreMappedOnTheWayIn() {
        LogBuffer log = new LogBuffer();
        log.add("CALL", "shopApi.get / → 200 (3 ms)");
        log.add("STEP", "Look");
        LogBuffer.Batch batch = log.next();
        assertEquals("DEBUG", batch.lines().get(0).level());
        assertEquals("Step: Look", batch.lines().get(1).message());
        assertTrue(batch.lines().get(0).at() > 0);
    }

    @Test
    void whenSrunIsAwayTooLongTheLatestLinesAreKeptAndTheLossIsSaidOnce() {
        LogBuffer log = with(2);
        LogBuffer.Batch travelling = log.next();                  // lines 1 and 2, not acknowledged yet
        for (int i = 3; i <= LogBuffer.MAX_WAITING + 10; i++) log.add("INFO", "line " + i);

        log.sent(travelling);                                     // srun had them after all: 3 to 10 are lost
        LogBuffer.Batch next = log.next();
        assertEquals(500, next.lines().size());
        assertEquals("WARN", next.lines().getFirst().level());
        assertEquals("8 earlier lines were dropped: srun was not reached for too long", next.lines().getFirst().message());
        assertEquals("line 11", next.lines().get(1).message());
        log.sent(next);

        LogBuffer.Batch after = log.next();
        assertEquals("line 510", after.lines().getFirst().message(), "the loss is said once");
    }
}
