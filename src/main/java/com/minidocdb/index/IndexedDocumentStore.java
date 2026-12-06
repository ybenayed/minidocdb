package com.minidocdb.index;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidocdb.Metrics;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Même base que DocumentStore, mais les recherches passent par l'index. */
public class IndexedDocumentStore {

    private static final TypeReference<Map<String, Object>> DOC_TYPE = new TypeReference<>() {};

    private final Path path;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Metrics metrics = new Metrics();
    private final PrimaryIndex index;
    private final Map<String, SecondaryIndex> secondary = new HashMap<>();

    public IndexedDocumentStore(Path path) throws IOException {
        this.path = path;
        Files.createDirectories(path.toAbsolutePath().getParent());
        this.index = new PrimaryIndex(path);
        index.load();
        String prefix = path.getFileName() + ".";
        try (var files = Files.newDirectoryStream(path.toAbsolutePath().getParent())) {
            for (Path f : files) {
                String name = f.getFileName().toString();
                if (name.startsWith(prefix) && name.endsWith(".sidx")) {
                    createIndex(name.substring(prefix.length(), name.length() - 5));
                }
            }
}
    }

    public Metrics metrics() {
        return metrics;
    }

    public synchronized Map<String, Object> create(Map<String, Object> doc) throws IOException {
        Map<String, Object> copy = new LinkedHashMap<>(doc);
        Object rawId = copy.get("_id");
        String id = rawId == null ? UUID.randomUUID().toString() : String.valueOf(rawId);
        copy.put("_id", id);
        if (index.get(id) != null) {
            throw new IllegalStateException("_id already exists: " + id);
        }
        append(copy);
        return copy;
    }

    public synchronized Map<String, Object> read(String id) throws IOException {
        PrimaryIndex.Entry e = index.get(id);
        if (e == null) {
            return null;
        }
        byte[] bytes = new byte[e.length()];
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r")) {
            raf.seek(e.offset()); // saut direct
            raf.readFully(bytes);
        }
        metrics.addLine(e.length() + 1L);
        Map<String, Object> doc = mapper.readValue(bytes, DOC_TYPE);
        metrics.addParsed();
        return doc;
    }

    public synchronized boolean update(String id, Map<String, Object> newDoc) throws IOException {
        if (index.get(id) == null) {
            return false;
        }
        Map<String, Object> copy = new LinkedHashMap<>(newDoc);
        copy.put("_id", id);
        append(copy);
        return true;
    }

    public synchronized boolean delete(String id) throws IOException {
        if (index.get(id) == null) {
            return false;
        }
        append(Map.of("_id", id, "_deleted", true));
        return true;
    }

    public synchronized long compact() throws IOException {
        if (!Files.exists(path)) {
            return 0;
        }
        Map<String, String> latest = new LinkedHashMap<>();
        long total = 0;
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            total++;
            Map<String, Object> doc = mapper.readValue(line, DOC_TYPE);
            String id = String.valueOf(doc.get("_id"));
            if (Boolean.TRUE.equals(doc.get("_deleted"))) {
                latest.remove(id);
            } else {
                latest.put(id, line);
            }
        }
        Path tmp = Path.of(path + ".tmp");
        try (BufferedWriter bw = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            for (String line : latest.values()) {
                bw.write(line);
                bw.write('\n');
            }
        }
        Files.deleteIfExists(Path.of(path + ".idx"));
        for (SecondaryIndex s : secondary.values()) s.deleteFile();
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        index.rebuild();
        for (SecondaryIndex s : secondary.values()) s.rebuild();
        return total - latest.size();
    }

    private void append(Map<String, Object> doc) throws IOException {
        String json = mapper.writeValueAsString(doc);
        long offset = Files.exists(path) ? Files.size(path) : 0;
        Files.writeString(path, json + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        index.add(String.valueOf(doc.get("_id")), offset,
                json.getBytes(StandardCharsets.UTF_8).length,
                Boolean.TRUE.equals(doc.get("_deleted")));

        for (SecondaryIndex s : secondary.values()) {
            s.add(doc, Files.size(path));
        }        
    }



    // secondary index management
    public synchronized void createIndex(String field) throws IOException {
        if (!field.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("Invalid field: " + field);
        }
        SecondaryIndex s = new SecondaryIndex(path, field);
        s.load();
        secondary.put(field, s);
    }

    public synchronized List<Map<String, Object>> find(String field, String value) throws IOException {
        return readAll(indexOn(field).ids(value));
    }

    /** Documents dont min <= field <= max (comparaison numérique si les valeurs sont des nombres). */
    public synchronized List<Map<String, Object>> findRange(String field, String min, String max) throws IOException {
        return readAll(indexOn(field).idsBetween(min, max));
    }

    private SecondaryIndex indexOn(String field) {
        SecondaryIndex s = secondary.get(field);
        if (s == null) {
            throw new IllegalStateException("No index on field: " + field);
        }
        return s;
    }

    private List<Map<String, Object>> readAll(List<String> ids) throws IOException {
        List<Map<String, Object>> result = new ArrayList<>();
        for (String id : ids) {
            result.add(read(id));
        }
        return result;
    }
}