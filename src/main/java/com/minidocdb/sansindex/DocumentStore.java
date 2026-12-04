package com.minidocdb.sansindex;

import com.minidocdb.Metrics;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Étape 1 : stockage dans un fichier JSON Lines (un document par ligne).
 *
 * Le fichier est append-only :
 *  - CREATE / UPDATE ajoutent une ligne à la fin ;
 *  - DELETE ajoute un "tombstone" ({"_id":..., "_deleted":true}) ;
 *  - pour un même _id, la DERNIÈRE ligne du fichier fait foi ;
 *  - compact() réécrit le fichier en ne gardant que les versions vivantes.
 *
 * Sans index, READ doit scanner tout le fichier (une version plus récente
 * peut se trouver plus loin). C'est la mesure de référence pour l'étape 2.
 */
public class DocumentStore {

    private static final TypeReference<Map<String, Object>> DOC_TYPE = new TypeReference<>() {};

    private final Path path;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Metrics metrics = new Metrics();

    public DocumentStore(Path path) throws IOException {
        this.path = path;
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    public Metrics metrics() {
        return metrics;
    }

    public Path path() {
        return path;
    }

    // ------------------------------------------------------------------ CREATE

    /** Ajoute un document. Génère un _id s'il n'y en a pas. Erreur si l'_id existe déjà. */
    public Map<String, Object> create(Map<String, Object> doc) throws IOException {
        lock.writeLock().lock();
        try {
            Map<String, Object> copy = new LinkedHashMap<>(doc);
            Object rawId = copy.get("_id");
            String id = rawId == null ? UUID.randomUUID().toString() : String.valueOf(rawId);
            copy.put("_id", id);

            if (scanLatest(id) != null) {
                throw new IllegalStateException("_id already exists: " + id);
            }
            append(copy);
            return copy;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // -------------------------------------------------------------------- READ

    /** Retourne la dernière version du document, ou null s'il n'existe pas / a été supprimé. */
    public Map<String, Object> read(String id) throws IOException {
        lock.readLock().lock();
        try {
            return scanLatest(id);
        } finally {
            lock.readLock().unlock();
        }
    }

    // ------------------------------------------------------------------ UPDATE

    /** Ajoute une nouvelle version du document. Retourne false s'il n'existe pas. */
    public boolean update(String id, Map<String, Object> newDoc) throws IOException {
        lock.writeLock().lock();
        try {
            if (scanLatest(id) == null) {
                return false;
            }
            Map<String, Object> copy = new LinkedHashMap<>(newDoc);
            copy.put("_id", id);
            append(copy);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ------------------------------------------------------------------ DELETE

    /** Ajoute un tombstone. Retourne false si le document n'existe pas. */
    public boolean delete(String id) throws IOException {
        lock.writeLock().lock();
        try {
            if (scanLatest(id) == null) {
                return false;
            }
            Map<String, Object> tombstone = new LinkedHashMap<>();
            tombstone.put("_id", id);
            tombstone.put("_deleted", true);
            append(tombstone);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ----------------------------------------------------------------- COMPACT

    /**
     * Réécrit le fichier en ne gardant que la dernière version de chaque document
     * (les tombstones et les anciennes versions disparaissent).
     * Retourne le nombre de lignes supprimées.
     */
    public long compact() throws IOException {
        lock.writeLock().lock();
        try {
            if (!Files.exists(path)) {
                return 0;
            }
            Map<String, String> latest = new LinkedHashMap<>();
            long total = 0;
            try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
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
            }

            // Écriture dans un fichier temporaire, puis remplacement du fichier d'origine :
            // un plantage en cours de route ne corrompt jamais les données.
            Path tmp = Path.of(path + ".tmp");
            try (BufferedWriter bw = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                for (String line : latest.values()) {
                    bw.write(line);
                    bw.newLine();
                }
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            return total - latest.size();
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ----------------------------------------------------------------- interne

    /** Ajoute une ligne à la fin du fichier (une seule ligne JSON par document). */
    private void append(Map<String, Object> doc) throws IOException {
        String json = mapper.writeValueAsString(doc);
        Files.writeString(path, json + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Scan complet du fichier : on garde la dernière version de l'_id demandé.
     * On ne peut pas s'arrêter à la première correspondance.
     * Chaque ligne lue est comptée dans les métriques.
     */
    private Map<String, Object> scanLatest(String id) throws IOException {
        if (!Files.exists(path)) {
            return null;
        }
        Map<String, Object> latest = null;
        try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                metrics.addLine(line.getBytes(StandardCharsets.UTF_8).length + 1L); // +1 = '\n'
                Map<String, Object> doc = mapper.readValue(line, DOC_TYPE);
                metrics.addParsed();
                if (id.equals(String.valueOf(doc.get("_id")))) {
                    latest = doc;
                }
            }
        }
        if (latest == null || Boolean.TRUE.equals(latest.get("_deleted"))) {
            return null;
        }
        return latest;
    }
}