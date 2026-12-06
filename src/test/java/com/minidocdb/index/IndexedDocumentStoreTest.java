package com.minidocdb.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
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

    @Test
    void numbersStoredAsTextCompareAsNumbers() {
        assertTrue(SecondaryIndex.compareValues("9", "10") < 0);
        assertTrue(SecondaryIndex.compareValues("-3", "2.5") < 0);
        assertTrue(SecondaryIndex.compareValues("100", "abc") < 0); // nombres avant texte
        assertTrue(SecondaryIndex.compareValues("alice", "bob") < 0);
        assertEquals(0, SecondaryIndex.compareValues("10", "10.0")); // même valeur, même clé
    }

    @Test
    void findRangeUsesNumericOrder() throws Exception {
        IndexedDocumentStore store = new IndexedDocumentStore(dir.resolve("posts.jsonl"));
        for (int i = 1; i <= 20; i++) {
            store.create(Map.of("_id", String.valueOf(i), "score", i));
        }
        store.createIndex("score");
        store.update("5", Map.of("score", 50));

        // En ordre texte, "9" > "10" : l'intervalle [9, 12] serait vide.
        assertEquals(List.of(9, 10, 11, 12),
                store.findRange("score", "9", "12").stream().map(d -> d.get("score")).toList());
        assertEquals(4, store.findRange("score", "1", "4").size());
        assertEquals(50, store.findRange("score", "21", "100").get(0).get("score"));
        assertTrue(store.findRange("score", "12", "9").isEmpty());
    }

}