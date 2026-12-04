package com.minidocdb.sansindex;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentStoreTest {

    @TempDir
    Path dir;

    DocumentStore store;

    @BeforeEach
    void setUp() throws IOException {
        store = new DocumentStore(dir.resolve("posts.jsonl"));
    }

    private static Map<String, Object> post(String id, String owner, int score) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("_id", id);
        doc.put("owner", owner);
        doc.put("score", score);
        return doc;
    }

    @Test
    void createThenRead() throws IOException {
        store.create(post("1", "alice", 10));
        Map<String, Object> doc = store.read("1");
        assertNotNull(doc);
        assertEquals("alice", doc.get("owner"));
        assertEquals(10, doc.get("score"));
    }

    @Test
    void createGeneratesIdWhenMissing() throws IOException {
        Map<String, Object> created = store.create(Map.of("owner", "bob"));
        assertNotNull(created.get("_id"));
        assertNotNull(store.read((String) created.get("_id")));
    }

    @Test
    void readUnknownReturnsNull() throws IOException {
        assertNull(store.read("nope"));
        store.create(post("1", "alice", 10));
        assertNull(store.read("nope"));
    }

    @Test
    void duplicateIdIsRejected() throws IOException {
        store.create(post("1", "alice", 10));
        assertThrows(IllegalStateException.class, () -> store.create(post("1", "bob", 3)));
    }

    @Test
    void updateReturnsLatestVersion() throws IOException {
        store.create(post("1", "alice", 10));
        assertTrue(store.update("1", post("1", "alice", 15)));
        assertEquals(15, store.read("1").get("score"));
    }

    @Test
    void updateUnknownReturnsFalse() throws IOException {
        assertFalse(store.update("nope", post("nope", "x", 1)));
    }

    @Test
    void deleteMakesDocumentDisappear() throws IOException {
        store.create(post("1", "alice", 10));
        assertTrue(store.delete("1"));
        assertNull(store.read("1"));
        assertFalse(store.delete("1"));
    }

    @Test
    void canRecreateAfterDelete() throws IOException {
        store.create(post("1", "alice", 10));
        store.delete("1");
        store.create(post("1", "bob", 99));
        assertEquals("bob", store.read("1").get("owner"));
    }

    @Test
    void compactKeepsLatestVersionsAndShrinksFile() throws IOException {
        store.create(post("1", "alice", 10));
        store.create(post("2", "bob", 3));
        store.update("1", post("1", "alice", 15));
        store.delete("2");
        long sizeBefore = Files.size(store.path());

        long removed = store.compact();

        assertEquals(3, removed); // 4 lignes avant, 1 vivante après
        assertTrue(Files.size(store.path()) < sizeBefore);
        assertEquals(15, store.read("1").get("score"));
        assertNull(store.read("2"));
    }

    @Test
    void readWithoutIndexScansWholeFile() throws IOException {
        for (int i = 1; i <= 100; i++) {
            store.create(post(String.valueOf(i), "user" + (i % 10), i));
        }
        store.metrics().reset();

        store.read("50");

        // Sans index : on lit les 100 lignes, même pour un seul document.
        assertEquals(100, store.metrics().linesRead());
        assertEquals(Files.size(store.path()), store.metrics().bytesRead());
    }
}