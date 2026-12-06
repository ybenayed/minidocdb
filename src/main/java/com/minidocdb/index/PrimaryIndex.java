package com.minidocdb.index;

import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Index sur _id : _id -> position et longueur de sa dernière version. */
public class PrimaryIndex {

    public record Entry(long offset, int length) {}

    private final Path data;
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Entry> entries = new HashMap<>(); // recherche exacte par _id, pas besoin de tri
    private long covered = 0; // octets de la table déjà indexés

    public PrimaryIndex(Path data) {
        this.data = data;
        this.file = Path.of(data + ".idx");
    }

    public Entry get(String id) {
        return entries.get(id);
    }

    /** Charge l'index ; le reconstruit s'il ne couvre pas toute la table. */
    public void load() throws IOException {
        entries.clear();
        covered = 0;
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                JsonNode n = mapper.readTree(line);
                apply(n.get(0).asText(), n.get(1).asLong(), n.get(2).asInt(), n.get(3).asBoolean());
            }
        }
        long size = Files.exists(data) ? Files.size(data) : 0;
        if (!Files.exists(file) || covered != size) {
            rebuild();
        }
    }

    /** Enregistre une écriture, en mémoire et sur disque. */
    public void add(String id, long offset, int length, boolean deleted) throws IOException {
        apply(id, offset, length, deleted);
        Files.writeString(file, toLine(id, offset, length, deleted), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Relit toute la table et recrée le fichier d'index. */
    public void rebuild() throws IOException {
        entries.clear();
        covered = 0;
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            if (!Files.exists(data)) return;
            try (InputStream in = new BufferedInputStream(Files.newInputStream(data))) {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                long offset = 0;
                int b;
                while ((b = in.read()) != -1) {
                    if (b != '\n') {
                        line.write(b);
                        continue;
                    }
                    if (line.size() > 0) {
                        JsonNode doc = mapper.readTree(line.toByteArray());
                        String id = doc.get("_id").asText();
                        boolean deleted = doc.path("_deleted").asBoolean();
                        apply(id, offset, line.size(), deleted);
                        out.write(toLine(id, offset, line.size(), deleted));
                    }
                    offset += line.size() + 1;
                    line.reset();
                }
            }
        }
    }

    private void apply(String id, long offset, int length, boolean deleted) {
        if (deleted) {
            entries.remove(id);
        } else {
            entries.put(id, new Entry(offset, length));
        }
        covered = offset + length + 1;
    }

    private String toLine(String id, long offset, int length, boolean deleted) throws IOException {
        return mapper.writeValueAsString(new Object[]{id, offset, length, deleted}) + "\n";
    }
}