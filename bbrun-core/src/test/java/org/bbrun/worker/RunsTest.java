package org.bbrun.worker;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a run gives its work (payload, context) and what the work gives back (outputs). */
class RunsTest {

    private static final Runs.Where WHERE = new Runs.Where("shop", "prd", "private", "onprem-1", "dc1-a");

    @Test
    void thePayloadIsTheRunsOwnAndEmptyWithoutOne() {
        assertEquals(Map.of("sku", "P100"), Runs.payload(JSON.parseObject("{\"id\": \"run_1\", \"payload\": {\"sku\": \"P100\"}}")));
        assertTrue(Runs.payload(JSON.parseObject("{\"id\": \"run_1\"}")).isEmpty());
    }

    @Test
    void theContextComesFromTheRunAndTheWorker() {
        Map<String, Object> context = Runs.context(JSON.parseObject("""
                {"id": "run_70921773447b", "job": "stock/sync", "jobName": "Stock sync", "trigger": "schedule", "attempt": 2,
                 "zone": "onprem-1", "scheduledAt": 1793880900000, "payload": {"runId": "forged"}}"""), WHERE);
        assertEquals("run_70921773447b", context.get("runId"));
        assertEquals("stock/sync", context.get("job"));
        assertEquals("Stock sync", context.get("jobName"));
        assertEquals("shop", context.get("projectId"));
        assertEquals("prd", context.get("environment"));
        assertEquals("onprem-1", context.get("zone"));
        assertEquals("private", context.get("pool"));
        assertEquals("dc1-a", context.get("worker"));
        assertEquals(1793880900000L, ((Number) context.get("scheduledAt")).longValue());
        assertEquals(2, context.get("attempt"));
        assertEquals("schedule", context.get("trigger"));
    }

    @Test
    void aRunOfAnyZoneIsToldTheWorkersZone() {
        assertEquals("onprem-1", Runs.context(JSON.parseObject("{\"id\": \"run_1\"}"), WHERE).get("zone"));
    }

    @Test
    void aValueThatFitsIsSentAsItIs() {
        Map<String, Object> value = Map.of("transfers", 412, "file", "sepa.xml");
        Runs.Outputs outputs = Runs.outputs(value);
        assertSame(value, outputs.value());
        assertNull(outputs.dropped());
        assertNull(Runs.outputs(null).value(), "work that returns nothing has no outputs");
        assertEquals(7, Runs.outputs(7).value());
    }

    @Test
    void theLimitIs64KiBOfCompactJson() {
        // {"blob":"…"} is 11 bytes around the text
        Map<String, Object> exactly = Map.of("blob", "x".repeat(Runs.MAX_OUTPUT_BYTES - 11));
        assertEquals(Runs.MAX_OUTPUT_BYTES, JSON.toJSONString(exactly).getBytes(StandardCharsets.UTF_8).length);
        assertNull(Runs.outputs(exactly).dropped());

        Map<String, Object> oneMore = Map.of("blob", "x".repeat(Runs.MAX_OUTPUT_BYTES - 10));
        Runs.Outputs outputs = Runs.outputs(oneMore);
        assertEquals("The run returned 65537 bytes as JSON; a run keeps at most 65536 (64 KiB)", outputs.dropped());
        JSONObject note = (JSONObject) outputs.value();
        assertEquals(true, note.get("dropped"));
        assertEquals(65537, note.get("bytes"));
        assertEquals(outputs.dropped(), note.get("reason"));
    }

    @Test
    void bytesAreCountedNotCharacters() {
        Map<String, Object> value = Map.of("blob", "é".repeat(40_000));       // 40,000 characters, 80,000 bytes
        assertTrue(Runs.outputs(value).dropped().contains("80011 bytes"));
        assertFalse(Runs.outputs(value).value() == value);
    }
}
