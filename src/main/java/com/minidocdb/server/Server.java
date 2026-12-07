package com.minidocdb.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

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
    private static Path dataDir;

    private static String role;
    private static List<String> peers;
    private static String leader;
    private static int shard;
    private static List<String> shards;
    private static final Object WRITE_LOCK = new Object();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        dataDir = Path.of(System.getenv().getOrDefault("DATA_DIR", "data/server"));

        role = System.getenv().getOrDefault("ROLE", "leader");
        peers = parsePeers(System.getenv().getOrDefault("PEERS", ""));
        leader = System.getenv("LEADER");
        shards = parsePeers(System.getenv().getOrDefault("SHARDS", ""));
        shard = Integer.parseInt(System.getenv().getOrDefault("SHARD", "0"));
        if (!role.equals("leader") && !role.equals("follower")) {
            throw new IllegalArgumentException("ROLE must be leader or follower, got: " + role);
        }
        if (role.equals("follower") && leader == null) {
            throw new IllegalArgumentException("a follower needs LEADER (e.g. http://db-0:8080)");
        }
        if (!shards.isEmpty() && (shard < 0 || shard >= shards.size())) {
            throw new IllegalArgumentException("SHARD must be between 0 and " + (shards.size() - 1));
        }
        if (role.equals("follower")) syncFromLeader();
        store = new PartitionedStore(dataDir, true);

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Server::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("Listening on port " + port + ", data in " + dataDir);
        System.out.println("Role: " + role + (role.equals("leader") ? ", peers: " + peers : ", leader: " + leader)
                + (shards.isEmpty() ? "" : ", shard " + shard + " of " + shards));
    }

    private static boolean replicate(HttpExchange ex, String method, String path, Object body) {
        if (!role.equals("leader") || ex.getRequestHeaders().containsKey("X-Replica") || peers.isEmpty()) {
            return true;
        }
        int acks = 0;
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
                if (response.statusCode() < 300) {
                    acks++;
                } else {
                    System.err.println("replication " + method + " " + path + " -> " + peer
                            + " : HTTP " + response.statusCode() + " " + response.body());
                }
            } catch (IOException | InterruptedException e) {
                System.err.println("replication " + method + " " + path + " -> " + peer + " failed: " + e);
            }
        }
        return acks >= 1;
    }

    private static void syncFromLeader() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(leader + "/replication/snapshot"))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                System.err.println("sync from leader: HTTP " + response.statusCode() + ", starting with local data");
                return;
            }
            Map<String, String> files = MAPPER.readValue(response.body(), new TypeReference<Map<String, String>>() {});
            Files.createDirectories(dataDir);
            try (var old = Files.list(dataDir)) {
                for (Path f : old.toList()) {
                    String name = f.getFileName().toString();
                    if (name.endsWith(".idx") || name.endsWith(".sidx")) Files.delete(f);
                }
            }
            for (Map.Entry<String, String> e : files.entrySet()) {
                if (!e.getKey().matches("part-\\d+\\.jsonl")) continue;
                Files.writeString(dataDir.resolve(e.getKey()), e.getValue(), StandardCharsets.UTF_8);
            }
            System.out.println("synced " + files.size() + " partitions from " + leader);
        } catch (IOException | InterruptedException e) {
            System.err.println("sync from leader failed: " + e + ", starting with local data");
        }
    }

    private static Map<String, String> snapshot() throws IOException {
        synchronized (WRITE_LOCK) {
            return readPartitions();
        }
    }

    private static Map<String, String> readPartitions() throws IOException {
        Map<String, String> files = new HashMap<>();
        for (int p = 0; p < PartitionedStore.COUNT; p++) {
            Path f = dataDir.resolve("part-" + p + ".jsonl");
            files.put(f.getFileName().toString(), Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : "");
        }
        return files;
    }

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

    private static int shardOf(String id) {
        return Math.floorMod(Math.floorDiv(id.hashCode(), PartitionedStore.COUNT), shards.size());
    }

    private static void route(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String[] p = ex.getRequestURI().getPath().substring(1).split("/");
        byte[] raw = ex.getRequestBody().readAllBytes();
        boolean internal = ex.getRequestHeaders().containsKey("X-Replica")
                || ex.getRequestHeaders().containsKey("X-Routed");

        if (!shards.isEmpty() && !internal && p[0].equals("documents") && p.length <= 2) {
            String id;
            if (p.length == 2) {
                id = p[1];
            } else if (method.equals("POST")) {
                Map<String, Object> doc = body(raw);
                if (doc.get("_id") == null) doc.put("_id", UUID.randomUUID().toString());
                id = String.valueOf(doc.get("_id"));
                raw = MAPPER.writeValueAsBytes(doc);
            } else {
                notFound(ex);
                return;
            }
            int target = shardOf(id);
            if (target != shard) {
                forward(ex, shards.get(target), raw, "X-Routed");
                return;
            }
        }

        if (role.equals("follower") && !method.equals("GET")
                && (p[0].equals("documents") || p[0].equals("indexes"))
                && !ex.getRequestHeaders().containsKey("X-Replica")) {
            forward(ex, leader, raw, null);
        } else if (method.equals("GET") && p[0].equals("health")) {
            send(ex, 200, Map.of("status", "ok", "role", role, "shard", shard));
        } else if (method.equals("GET") && p.length == 2 && p[0].equals("replication") && p[1].equals("snapshot")) {
            send(ex, 200, snapshot());
        } else if (method.equals("POST") && p.length == 1 && p[0].equals("documents")) {
            Map<String, Object> doc = body(raw);
            Map<String, Object> created;
            boolean replicated;
            synchronized (WRITE_LOCK) {
                created = store.create(doc);
                replicated = replicate(ex, "POST", "/documents", created);
            }
            if (replicated) send(ex, 201, created);
            else notReplicated(ex);
        } else if (p.length == 2 && p[0].equals("documents")) {
            String id = p[1];
            switch (method) {
                case "GET" -> {
                    Map<String, Object> doc = store.read(id);
                    if (doc == null) notFound(ex);
                    else send(ex, 200, doc);
                }
                case "PUT" -> {
                    Map<String, Object> doc = body(raw);
                    boolean found;
                    boolean replicated = false;
                    synchronized (WRITE_LOCK) {
                        found = store.update(id, doc);
                        if (found) replicated = replicate(ex, "PUT", "/documents/" + id, doc);
                    }
                    if (!found) notFound(ex);
                    else if (replicated) send(ex, 200, Map.of("updated", id));
                    else notReplicated(ex);
                }
                case "DELETE" -> {
                    boolean found;
                    boolean replicated = false;
                    synchronized (WRITE_LOCK) {
                        found = store.delete(id);
                        if (found) replicated = replicate(ex, "DELETE", "/documents/" + id, null);
                    }
                    if (!found) notFound(ex);
                    else if (replicated) send(ex, 200, Map.of("deleted", id));
                    else notReplicated(ex);
                }
                default -> notFound(ex);
            }
        } else if (method.equals("POST") && p.length == 2 && p[0].equals("indexes")) {
            synchronized (WRITE_LOCK) {
                store.createIndex(p[1]);
                replicate(ex, "POST", "/indexes/" + p[1], null);
            }
            if (!internal) {
                for (int i = 0; i < shards.size(); i++) {
                    if (i != shard) callShard(i, "POST", "/indexes/" + p[1]);
                }
            }
            send(ex, 201, Map.of("index", p[1]));
        } else if (method.equals("GET") && p[0].equals("find")) {
            Map<String, String> q = query(ex);
            if (!q.containsKey("field") || !q.containsKey("value")) {
                throw new IllegalArgumentException("field and value required");
            }
            List<Map<String, Object>> result = new ArrayList<>(store.find(q.get("field"), q.get("value")));
            if (!internal) {
                for (int i = 0; i < shards.size(); i++) {
                    if (i == shard) continue;
                    HttpResponse<byte[]> response = callShard(i, "GET", ex.getRequestURI().toString());
                    if (response == null || response.statusCode() != 200) {
                        send(ex, 503, Map.of("error", "shard " + i + " unreachable"));
                        return;
                    }
                    result.addAll(MAPPER.readValue(response.body(), new TypeReference<List<Map<String, Object>>>() {}));
                }
            }
            send(ex, 200, result);
        } else {
            notFound(ex);
        }
    }

    private static HttpResponse<byte[]> callShard(int i, String method, String pathAndQuery) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(shards.get(i) + pathAndQuery))
                    .timeout(Duration.ofSeconds(5))
                    .header("X-Routed", "true")
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .build();
            return HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException | InterruptedException e) {
            System.err.println(method + " " + pathAndQuery + " -> shard " + i + " failed: " + e);
            return null;
        }
    }

    private static void forward(HttpExchange ex, String target, byte[] body, String header) throws IOException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target + ex.getRequestURI()))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .method(ex.getRequestMethod(), body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        if (header != null) builder.header(header, "true");
        try {
            HttpResponse<byte[]> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(response.statusCode(), response.body().length);
            ex.getResponseBody().write(response.body());
            ex.close();
        } catch (IOException | InterruptedException e) {
            System.err.println("forward to " + target + " failed: " + e);
            send(ex, 503, Map.of("error", "leader unreachable"));
        }
    }

    private static Map<String, Object> body(byte[] raw) throws IOException {
        Map<String, Object> doc = MAPPER.readValue(raw, DOC_TYPE);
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

    private static void notReplicated(HttpExchange ex) throws IOException {
        send(ex, 503, Map.of("error", "write not replicated"));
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
