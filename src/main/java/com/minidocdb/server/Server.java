package com.minidocdb.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidocdb.partition.PartitionedStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

public class Server {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> DOC_TYPE = new TypeReference<>() {};
    private static PartitionedStore store;

    private static String role;         // "leader" ou "follower"
    private static List<String> peers;  // leader : adresses des suiveurs
    private static String leader;       // suiveur : adresse du leader
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Path dir = Path.of(System.getenv().getOrDefault("DATA_DIR", "data/server"));
        store = new PartitionedStore(dir, true);

        role = System.getenv().getOrDefault("ROLE", "leader");
        peers = parsePeers(System.getenv().getOrDefault("PEERS", ""));
        leader = System.getenv("LEADER");
        if (!role.equals("leader") && !role.equals("follower")) {
            throw new IllegalArgumentException("ROLE must be leader or follower, got: " + role);
        }
        if (role.equals("follower") && leader == null) {
            throw new IllegalArgumentException("a follower needs LEADER (e.g. http://db-0:8080)");
        }

        // Sans executor : les requêtes sont traitées une par une.
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Server::handle);
        server.start();
        System.out.println("Listening on port " + port + ", data in " + dir);
        System.out.println("Role: " + role + (role.equals("leader") ? ", peers: " + peers : ", leader: " + leader));
    }

    /**
     * Réplication, étape 2 : le leader renvoie une écriture réussie à chaque suiveur.
     * L'en-tête X-Replica marque une requête qui vient du leader : le suiveur l'applique
     * sans la retransmettre. Pour l'instant un suiveur injoignable est juste signalé
     * (que faire dans ce cas = étape 3).
     */
    private static void replicate(HttpExchange ex, String method, String path, Object body) {
        if (!role.equals("leader") || ex.getRequestHeaders().containsKey("X-Replica")) {
            return;
        }
        for (String peer : peers) {
            try {
                HttpRequest.BodyPublisher payload = body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(body));
                HttpRequest request = HttpRequest.newBuilder(URI.create(peer + path))
                        .timeout(Duration.ofSeconds(2))
                        .header("X-Replica", "true")
                        .header("Content-Type", "application/json")
                        .method(method, payload)
                        .build();
                HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 300) {
                    System.err.println("replication " + method + " " + path + " -> " + peer
                            + " : HTTP " + response.statusCode() + " " + response.body());
                }
            } catch (IOException | InterruptedException e) {
                System.err.println("replication " + method + " " + path + " -> " + peer + " failed: " + e);
            }
        }
    }

    /** "http://a:8080, http://b:8080" -> [http://a:8080, http://b:8080] (vide si rien). */
    private static List<String> parsePeers(String raw) {
        List<String> result = new ArrayList<>();
        for (String p : raw.split(",")) {
            if (!p.isBlank()) result.add(p.trim());
        }
        return result;
    }

    private static void handle(HttpExchange ex) throws IOException {
        try {
            route(ex);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            send(ex, 400, Map.of("error", "bad request"));
        } catch (IllegalStateException e) {
            send(ex, 409, Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            e.printStackTrace();
            send(ex, 500, Map.of("error", "internal error"));
        }
    }

    private static void route(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String[] p = ex.getRequestURI().getPath().substring(1).split("/");

        if (method.equals("GET") && p[0].equals("health")) {
            send(ex, 200, Map.of("status", "ok", "role", role));
        } else if (method.equals("POST") && p.length == 1 && p[0].equals("documents")) {
            Map<String, Object> created = store.create(body(ex));
            // On transmet le document AVEC son _id : sinon chaque suiveur générerait le sien.
            replicate(ex, "POST", "/documents", created);
            send(ex, 201, created);
        } else if (p.length == 2 && p[0].equals("documents")) {
            String id = p[1];
            switch (method) {
                case "GET" -> {
                    Map<String, Object> doc = store.read(id);
                    if (doc == null) notFound(ex);
                    else send(ex, 200, doc);
                }
                case "PUT" -> {
                    Map<String, Object> doc = body(ex);
                    if (store.update(id, doc)) {
                        replicate(ex, "PUT", "/documents/" + id, doc);
                        send(ex, 200, Map.of("updated", id));
                    } else notFound(ex);
                }
                case "DELETE" -> {
                    if (store.delete(id)) {
                        replicate(ex, "DELETE", "/documents/" + id, null);
                        send(ex, 200, Map.of("deleted", id));
                    } else notFound(ex);
                }
                default -> notFound(ex);
            }
        } else if (method.equals("POST") && p.length == 2 && p[0].equals("indexes")) {
            store.createIndex(p[1]);
            send(ex, 201, Map.of("index", p[1]));
        } else if (method.equals("GET") && p[0].equals("find")) {
            Map<String, String> q = query(ex);
            if (!q.containsKey("field") || !q.containsKey("value")) {
                throw new IllegalArgumentException("field and value required");
            }
            send(ex, 200, store.find(q.get("field"), q.get("value")));
        } else {
            notFound(ex);
        }
    }

    private static Map<String, Object> body(HttpExchange ex) throws IOException {
        Map<String, Object> doc = MAPPER.readValue(ex.getRequestBody().readAllBytes(), DOC_TYPE);
        if (doc == null || doc.containsKey("_deleted")) {
            throw new IllegalArgumentException("invalid document");
        }
        return doc;
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> result = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return result;
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) {
                result.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    private static void notFound(HttpExchange ex) throws IOException {
        send(ex, 404, Map.of("error", "not found"));
    }

    private static void send(HttpExchange ex, int code, Object value) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(value);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
