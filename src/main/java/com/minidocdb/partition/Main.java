package com.minidocdb.partition;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public class Main {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> DOC_TYPE = new TypeReference<>() {};

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: <dir> import|create|read|update|delete|compact|create-index|find|find-range ...");
            System.exit(2);
        }
        long start = System.nanoTime();
        PartitionedStore store = new PartitionedStore(Path.of(args[0]), !Boolean.getBoolean("noindex"));

        switch (args[1]) {
            case "import" -> {
                int n = 0;
                for (String line : Files.readAllLines(Path.of(args[2]))) {
                    store.create(MAPPER.readValue(line, DOC_TYPE));
                    n++;
                }
                System.out.println(n + " documents imported");
            }
            case "create" -> System.out.println(store.create(MAPPER.readValue(args[2], DOC_TYPE)));
            case "read" -> {
                System.out.println("partition " + store.partitionOf(args[2]));
                System.out.println(store.read(args[2]));
            }
            case "update" -> System.out.println(store.update(args[2], MAPPER.readValue(args[3], DOC_TYPE)));
            case "delete" -> System.out.println(store.delete(args[2]));
            case "compact" -> System.out.println(store.compact() + " line(s) removed");
            case "create-index" -> store.createIndex(args[2]);
            case "find" -> store.find(args[2], args[3]).forEach(System.out::println);
            case "find-range" -> store.findRange(args[2], args[3], args[4]).forEach(System.out::println);
            default -> System.err.println("Unknown command: " + args[1]);
        }

        double ms = (System.nanoTime() - start) / 1_000_000.0;
        System.err.println("[metrics] " + store.metrics() + ", time=" + ms + " ms");
    }
}
