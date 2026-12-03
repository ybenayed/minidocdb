package com.minidocdb;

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
 * Le résultat va sur stdout, les métriques de lecture sur stderr.
 */
public class Main {

    private static final String USAGE = """
            Usage : minidocdb [--file <chemin.jsonl>] <commande>
              create '<json>'        ajoute un document (_id généré si absent)
              read <id>              affiche la dernière version du document
              update <id> '<json>'   remplace le document
              delete <id>            supprime le document
              compact                réécrit le fichier sans versions mortes
            Fichier par défaut : data/posts.jsonl""";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> DOC_TYPE = new TypeReference<>() {};

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (Exception e) {
            System.err.println("Erreur : " + e.getMessage());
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

        DocumentStore store = new DocumentStore(file);
        int code = switch (args[0] + "/" + args.length) {
            case "create/2" -> {
                System.out.println(MAPPER.writeValueAsString(store.create(parse(args[1]))));
                yield 0;
            }
            case "read/2" -> {
                Map<String, Object> doc = store.read(args[1]);
                if (doc == null) {
                    System.err.println("Introuvable : " + args[1]);
                    yield 1;
                }
                System.out.println(MAPPER.writeValueAsString(doc));
                yield 0;
            }
            case "update/3" -> report(store.update(args[1], parse(args[2])), "mis à jour", args[1]);
            case "delete/2" -> report(store.delete(args[1]), "supprimé", args[1]);
            case "compact/1" -> {
                System.out.println(store.compact() + " ligne(s) supprimée(s)");
                yield 0;
            }
            default -> {
                System.err.println(USAGE);
                yield 2;
            }
        };
        System.err.println("[metrics] " + store.metrics());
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
        System.err.println("Introuvable : " + id);
        return 1;
    }
}
