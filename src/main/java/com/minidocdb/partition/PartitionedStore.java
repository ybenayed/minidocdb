package com.minidocdb.partition;

import com.minidocdb.index.IndexedDocumentStore;
import com.minidocdb.sansindex.DocumentStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** La table est répartie dans 4 fichiers : partition = hash(_id) modulo 4. */
public class PartitionedStore {

    public static final int COUNT = 4;

    private final Path dir;
    private final boolean useIndex;
    private final IndexedDocumentStore[] stores = new IndexedDocumentStore[COUNT];
    private long scanLines = 0;
    private long scanBytes = 0;

    public PartitionedStore(Path dir, boolean useIndex) {
        this.dir = dir;
        this.useIndex = useIndex;
    }

    /** Choisit la partition d'un document. */
    public int partitionOf(String id) {
        return Math.floorMod(id.hashCode(), COUNT);
    }

    private Path file(int p) {
        return dir.resolve("part-" + p + ".jsonl");
    }

    /** Une partition n'est ouverte que si on en a besoin. */
    private IndexedDocumentStore store(int p) throws IOException {
        if (stores[p] == null) {
            stores[p] = new IndexedDocumentStore(file(p));
        }
        return stores[p];
    }

    public Map<String, Object> create(Map<String, Object> doc) throws IOException {
        Map<String, Object> copy = new LinkedHashMap<>(doc);
        Object raw = copy.get("_id");
        String id = raw == null ? UUID.randomUUID().toString() : String.valueOf(raw);
        copy.put("_id", id);
        return store(partitionOf(id)).create(copy);
    }

    public Map<String, Object> read(String id) throws IOException {
        int p = partitionOf(id);
        if (useIndex) {
            return store(p).read(id);
        }
        DocumentStore scan = new DocumentStore(file(p)); // parcours d'une seule partition
        Map<String, Object> doc = scan.read(id);
        scanLines += scan.metrics().linesRead();
        scanBytes += scan.metrics().bytesRead();
        return doc;
    }

    public boolean update(String id, Map<String, Object> doc) throws IOException {
        return store(partitionOf(id)).update(id, doc);
    }

    public boolean delete(String id) throws IOException {
        return store(partitionOf(id)).delete(id);
    }

    public long compact() throws IOException {
        long removed = 0;
        for (int p = 0; p < COUNT; p++) removed += store(p).compact();
        return removed;
    }

    public void createIndex(String field) throws IOException {
        for (int p = 0; p < COUNT; p++) store(p).createIndex(field);
    }

    /** La clé de partition n'est pas connue : on interroge toutes les partitions. */
    public List<Map<String, Object>> find(String field, String value) throws IOException {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int p = 0; p < COUNT; p++) result.addAll(store(p).find(field, value));
        return result;
    }

    /** Idem : intervalle cherché dans chaque partition (résultat non trié globalement). */
    public List<Map<String, Object>> findRange(String field, String min, String max) throws IOException {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int p = 0; p < COUNT; p++) result.addAll(store(p).findRange(field, min, max));
        return result;
    }

    public String metrics() {
        long lines = scanLines;
        long bytes = scanBytes;
        for (IndexedDocumentStore s : stores) {
            if (s == null) continue;
            lines += s.metrics().linesRead();
            bytes += s.metrics().bytesRead();
        }
        return "lines=" + lines + ", bytes=" + bytes;
    }
}
