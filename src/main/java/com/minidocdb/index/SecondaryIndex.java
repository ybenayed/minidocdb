package com.minidocdb.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Index sur un champ : valeur -> liste des _id. Ligne du fichier : [id, valeur, taille de la table]. */
public class SecondaryIndex {

    private final Path data;
    private final Path file;
    private final String field;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> valueById = new HashMap<>();
    private final Map<String, Set<String>> idsByValue = new HashMap<>();
    private long covered = 0;

    public SecondaryIndex(Path data, String field) {
        this.data = data;
        this.field = field;
        this.file = Path.of(data + "." + field + ".sidx");
    }

    public List<String> ids(String value) {
        return new ArrayList<>(idsByValue.getOrDefault(value, Set.of()));
    }

    public void load() throws IOException {
        clear();
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                JsonNode n = mapper.readTree(line);
                if (!n.get(0).isNull()) {
                    apply(n.get(0).asText(), n.get(1).isNull() ? null : n.get(1).asText());
                }
                covered = n.get(2).asLong();
            }
        }
        long size = Files.exists(data) ? Files.size(data) : 0;
        if (!Files.exists(file) || covered != size) {
            rebuild();
        }
    }

    public void add(Map<String, Object> doc, long tableSize) throws IOException {
        String id = String.valueOf(doc.get("_id"));
        String value = valueOf(doc);
        apply(id, value);
        covered = tableSize;
        Files.writeString(file, toLine(id, value, tableSize), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public void rebuild() throws IOException {
        clear();
        if (Files.exists(data)) {
            try (BufferedReader br = Files.newBufferedReader(data, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    Map<?, ?> doc = mapper.readValue(line, Map.class);
                    apply(String.valueOf(doc.get("_id")), valueOf(doc));
                }
            }
        }
        covered = Files.exists(data) ? Files.size(data) : 0;
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> e : valueById.entrySet()) {
                out.write(toLine(e.getKey(), e.getValue(), covered));
            }
            out.write(toLine(null, null, covered));
        }
    }

    public void deleteFile() throws IOException {
        Files.deleteIfExists(file);
    }

    private String valueOf(Map<?, ?> doc) {
        if (Boolean.TRUE.equals(doc.get("_deleted")) || doc.get(field) == null) return null;
        return String.valueOf(doc.get(field));
    }

    private void apply(String id, String value) {
        String old = valueById.remove(id);
        if (old != null) idsByValue.get(old).remove(id);
        if (value != null) {
            valueById.put(id, value);
            idsByValue.computeIfAbsent(value, k -> new LinkedHashSet<>()).add(id);
        }
    }

    private void clear() {
        valueById.clear();
        idsByValue.clear();
        covered = 0;
    }

    private String toLine(String id, String value, long size) throws IOException {
        return mapper.writeValueAsString(new Object[]{id, value, size}) + "\n";
    }
}