package com.minidocdb.index;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * CLI : une commande par lancement.
 *
 *   minidocdb [--file data/posts.jsonl] create '{"_id":"1","owner":"alice"}'
 *   minidocdb read 1
 *   minidocdb update 1 '{"owner":"alice","score":15}'
 *   minidocdb delete 1
 *   minidocdb compact
 *
 * Le résultat va sur stdout, les métriques (lectures et temps) sur stderr.
 */
public class Main {

    private static final String USAGE = """
            Usage: minidocdb [--file <path.jsonl>] <command>
              create '<json>'        add a document (_id generated if missing)
              read <id>              print the latest version of the document
              update <id> '<json>'   replace the document
              delete <id>            delete the document
              compact                rewrite the file without dead versions
              create-index <field>   build an index on <field>
              find <field> <value>   documents where <field> == <value>
              find-range <field> <min> <max>   documents where min <= <field> <= max
            Default file: data/posts.jsonl""";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> DOC_TYPE = new TypeReference<>() {};

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        }
    }

    static int run(String[] args) throws Exception {
        Path file = Path.of("data/posts.jsonl");
        if (args.length >= 2 && args[0].equals("--file")) {
            file = Path.of(args[1]);
            args = Arrays.copyOfRange(args, 2, args.length);
        }
        if (args.length == 0) {
            System.err.println(USAGE);
            return 2;
        }

        long start = System.nanoTime();
        IndexedDocumentStore store = new IndexedDocumentStore(file);


        int code = switch (args[0] + "/" + args.length) {
            case "create/2" -> {
                System.out.println(MAPPER.writeValueAsString(store.create(parse(args[1]))));
                yield 0;
            }
            case "read/2" -> {
                Map<String, Object> doc = store.read(args[1]);
                if (doc == null) {
                    System.err.println("Not found: " + args[1]);
                    yield 1;
                }
                System.out.println(MAPPER.writeValueAsString(doc));
                yield 0;
            }
            case "update/3" -> report(store.update(args[1], parse(args[2])), "updated", args[1]);
            case "delete/2" -> report(store.delete(args[1]), "deleted", args[1]);
            case "compact/1" -> {
                System.out.println(store.compact() + " line(s) removed");
                yield 0;
            }
            case "create-index/2" -> {
                store.createIndex(args[1]);
                System.out.println("index created on " + args[1]);
                yield 0;
            }
            case "find/3" -> {
                for (Map<String, Object> doc : store.find(args[1], args[2])) {
                    System.out.println(MAPPER.writeValueAsString(doc));
                }
                yield 0;
            }
            case "find-range/4" -> {
                for (Map<String, Object> doc : store.findRange(args[1], args[2], args[3])) {
                    System.out.println(MAPPER.writeValueAsString(doc));
                }
                yield 0;
            }
            default -> {
                System.err.println(USAGE);
                yield 2;
            }
        };

        double ms = (System.nanoTime() - start) / 1_000_000.0; // nanosecondes -> millisecondes
        System.err.println("[metrics] " + store.metrics() + ", time=" + ms + " ms");
        return code;
    }

    private static Map<String, Object> parse(String json) throws Exception {
        return MAPPER.readValue(json, DOC_TYPE);
    }

    private static int report(boolean ok, String action, String id) {
        if (ok) {
            System.out.println(id + " " + action);
            return 0;
        }
        System.err.println("Not found: " + id);
        return 1;
    }
}