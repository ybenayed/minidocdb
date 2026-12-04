package com.minidocdb.partition;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PartitionedStoreTest {

    @TempDir
    Path dir;

    @Test
    void readOnlyScansOnePartition() throws Exception {
        PartitionedStore store = new PartitionedStore(dir, true);
        for (int i = 1; i <= 100; i++) {
            store.create(Map.of("_id", "" + i, "owner", "user" + (i % 10)));
        }
        store.createIndex("owner");
        assertEquals(10, store.find("owner", "user3").size());

        PartitionedStore scan = new PartitionedStore(dir, false);
        assertNotNull(scan.read("50"));
        long expected = Files.readAllLines(dir.resolve("part-" + scan.partitionOf("50") + ".jsonl")).size();
        assertTrue(expected < 100);
        assertTrue(scan.metrics().startsWith("lines=" + expected + ","));
    }
}
