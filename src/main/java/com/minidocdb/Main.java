package com.minidocdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Petit scénario manuel : on exécute le CRUD et on regarde le fichier après chaque étape. */
public class Main {

    public static void main(String[] args) throws IOException {
        Path file = Path.of("data/posts.jsonl");
        Files.deleteIfExists(file); // on repart d'un fichier vide à chaque lancement

        DocumentStore store = new DocumentStore(file);

        store.create(Map.of("_id", "1", "owner", "alice", "score", 10));
        show("Après create", store, file);

        store.update("1", Map.of("owner", "alice", "score", 15));
        show("Après update", store, file);

        store.delete("1");
        show("Après delete", store, file);

        long removed = store.compact();
        System.out.println("compact() a supprimé " + removed + " ligne(s)");
        show("Après compact", store, file);
    }

    private static void show(String titre, DocumentStore store, Path file) throws IOException {
        System.out.println("=== " + titre + " ===");
        System.out.println("read(\"1\")  -> " + store.read("1"));
        System.out.println("fichier    :");
        for (String line : Files.readAllLines(file)) {
            System.out.println("   " + line);
        }
        if (Files.readAllLines(file).isEmpty()) {
            System.out.println("   (vide)");
        }
        System.out.println();
    }
}