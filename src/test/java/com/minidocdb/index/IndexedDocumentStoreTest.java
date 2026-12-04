package com.minidocdb.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class IndexedDocumentStoreTest {

    @TempDir
    Path dir;

    @Test
    void crudCompactAndReload() throws Exception {
        Path file = dir.resolve("posts.jsonl");
        IndexedDocumentStore store = new IndexedDocumentStore(file);
        store.create(Map.of("_id", "1", "owner", "alice"));
        store.create(Map.of("_id", "2", "owner", "eve"));
        store.update("1", Map.of("owner", "bob"));
        store.delete("2");
        store.metrics().reset();
        assertEquals("bob", store.read("1").get("owner"));
        assertEquals(1, store.metrics().linesRead());

        store.compact();
        IndexedDocumentStore reloaded = new IndexedDocumentStore(file);
        assertEquals("bob", reloaded.read("1").get("owner"));
        assertNull(reloaded.read("2"));
    }


    @Test
    void fieldIndexFollowsWrites() throws Exception {
        Path file = dir.resolve("posts.jsonl");
        IndexedDocumentStore store = new IndexedDocumentStore(file);
        store.create(Map.of("_id", "1", "owner", "alice"));
        store.createIndex("owner");
        store.create(Map.of("_id", "2", "owner", "alice"));
        store.update("1", Map.of("owner", "bob"));
        assertEquals(1, store.find("owner", "alice").size());
        store.delete("2");
        store.compact();
        IndexedDocumentStore reloaded = new IndexedDocumentStore(file);
        assertEquals(0, reloaded.find("owner", "alice").size());
        assertEquals(1, reloaded.find("owner", "bob").size());
    }

}