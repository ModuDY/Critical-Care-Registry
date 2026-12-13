package com.ccr.web.stats;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Table1EvidenceTest {
    @Test
    void detectsChangesAtConstantSampleSizeAndIgnoresMapInsertionOrder() {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("total", 230);
        table.put("snapshotBatch", "batch-A");
        table.put("rows", List.of(Map.of("key", "age", "mean", 41.2)));
        String original = Table1Service.resultFingerprint(table);
        assertTrue(original.matches("[0-9a-f]{64}"));
        table.put("rows", List.of(Map.of("mean", 41.2, "key", "age")));
        assertEquals(original, Table1Service.resultFingerprint(table));
        for (var change : Map.of("snapshotBatch", "batch-B", "groupKey", "sex",
                "filter", List.of("年龄 ≥ 18"), "rows", List.of(Map.of("key", "age", "mean", 41.3))).entrySet()) {
            Map<String, Object> changed = new LinkedHashMap<>(table);
            changed.put(change.getKey(), change.getValue());
            assertNotEquals(original, Table1Service.resultFingerprint(changed), change.getKey());
        }
    }
}
