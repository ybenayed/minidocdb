# minidocdb

A small document-oriented NoSQL database, written from scratch in Java on top of the plain file system, and meant to run on Kubernetes.

This is our project for the DataOps course (ENSEIRB-MATMECA, 3rd year, Software Engineering). The goal is simple to state and less simple to do: everything that does the actual work of a database (storage, indexes, partitioning, replication) we write ourselves. Everything around it (JSON parsing, the HTTP layer, Docker, Kubernetes, tests) we're allowed to pick off the shelf. We test it with the Stack Exchange dataset we used in the earlier labs.

## Ground rules

What we use:

- Java 17 and its standard library
- Jackson, only to read and write JSON
- a library to expose the database over the network (REST API), once we get there
- JUnit 5 for tests, Docker, standard Kubernetes objects, GitHub Actions

What we don't use: any existing database, even an embedded one (SQLite, RocksDB, Redis, MongoDB...), any library that manages indexes or queries data for us, pre-indexed file formats or dataframe libraries, and no shared volumes or off-the-shelf file sync for replication and sharding.

## Roadmap

The project is built in six steps. We'll tick them off as we go.

- [x] **1. CRUD on disk.** A program (CLI or Java API) that handles CREATE, READ, UPDATE and DELETE and writes documents to a file on disk, one JSON document per line. That file is our "table". We measure how much data a single lookup has to read, which gives us a baseline for the next steps.
- [x] **2. Indexes.** A function that builds an index on a given field and stores it in its own file, loosely modeled on what MongoDB does. Reads go through the index, writes keep it up to date. Same measurement as step 1, with and without the index.
- [x] **3. Partitioning.** The table is split across several files based on a partition key, so a query that filters on that key only reads the matching partition. Open questions we'll answer here: which field to use as the key, whether to split by value, by range or by hash, and what happens to queries that don't filter on the key. We measure data read with and without partitioning.
- [x] **4. Docker image.** Data has to survive a container restart, and instances need a way to talk to each other (most likely a REST API). Bonus: the image is built and the tests run in GitHub Actions.
- [x] **5. Replication (and sharding as a bonus).** Several instances run side by side. Every write on one instance is copied to the others, so losing an instance loses no data. Bonus: put the partitions from step 3 on different instances and route each request to the right one. *Done, bonus included: 2 shards of 2 instances (leader + follower); any instance accepts any request and routes it to the right shard (see below).*
- [x] **6. Kubernetes.** Manifests (in `k8s/`) that deploy the database across several nodes.

## Project layout

```
minidocdb/
├── pom.xml                  Maven build (Java 17, Jackson, JUnit 5)
├── Dockerfile               container image (step 4)
├── docker-compose.yml       4 instances: 2 shards x (leader + follower) (step 5)
├── k8s/
│   ├── minidocdb.yaml       StatefulSet + Services (step 6)
│   ├── run.sh               up / test / down
│   └── kind-cluster.yaml    local 4-node cluster for testing
└── src/
    ├── main/java/com/minidocdb/
    │   ├── Metrics.java                 lines / bytes read counters
    │   ├── sansindex/                   step 1: CRUD by full scan
    │   │   ├── DocumentStore.java
    │   │   └── Main.java                CLI (default jar entry point)
    │   ├── index/                       step 2: indexes
    │   │   ├── PrimaryIndex.java        _id -> offset/length in the table (HashMap)
    │   │   ├── SecondaryIndex.java      field value -> _ids, sorted (TreeMap), range queries
    │   │   ├── IndexedDocumentStore.java
    │   │   └── Main.java                CLI
    │   ├── partition/                   step 3: 4 files, partition = hash(_id) mod 4
    │   │   ├── PartitionedStore.java
    │   │   └── Main.java                CLI
    │   └── server/
    │       └── Server.java              steps 4-5: REST API, replication, sharding
    └── test/java/com/minidocdb/         one test class per step
```

Data files (`data/`, `*.jsonl`, `*.idx`) are git-ignored, so nothing generated at runtime ends up in the repo.

## Getting started

You'll need JDK 17+ and Maven.

```bash
# build and run the tests
mvn test

# package the self-contained jar (Jackson included) -> target/minidocdb.jar
mvn package
```

### CLI

There is one CLI per step, all in the same jar. One command per run: the result goes to stdout, the read metrics (lines, bytes, time) to stderr, so the steps can be compared.

**Step 1, full scan** (default entry point of the jar). Default file: `data/posts.jsonl`, override with `--file`.

```bash
java -jar target/minidocdb.jar create '{"_id":"1","owner":"alice","score":10}'
java -jar target/minidocdb.jar read 1
java -jar target/minidocdb.jar update 1 '{"owner":"alice","score":15}'
java -jar target/minidocdb.jar delete 1
java -jar target/minidocdb.jar compact
java -jar target/minidocdb.jar --file data/other.jsonl read 1   # another "table"
```

Exit codes: `0` ok, `1` not found / error, `2` bad usage.

**Step 2, with indexes.** Same commands, plus secondary indexes:

```bash
IDX="java -cp target/minidocdb.jar com.minidocdb.index.Main"
$IDX create '{"_id":"1","owner":"alice","score":10}'
$IDX read 1                          # reads a single line through the _id index
$IDX create-index score              # builds data/posts.jsonl.score.sidx
$IDX find score 10                   # exact match
$IDX find-range score 5 20           # 5 <= score <= 20, numbers compared as numbers
```

**Step 3, partitioned** (first argument: the data directory). Add `-Dnoindex=true` after `java` to read a partition by full scan instead of through its index.

```bash
PART="java -cp target/minidocdb.jar com.minidocdb.partition.Main"
$PART data/parts import posts.jsonl  # one JSON document per line
$PART data/parts read 1              # prints the partition, then the document
$PART data/parts create-index score
$PART data/parts find score 10       # asks all 4 partitions
$PART data/parts find-range score 5 20
```

### REST API

`Server` exposes the partitioned, indexed store over HTTP (default port `8080`, data in `data/server`):

```bash
java -cp target/minidocdb.jar com.minidocdb.server.Server
```

| Request | Effect |
|---|---|
| `GET /health` | status and role of the instance |
| `POST /documents` | create (body: JSON document) → `201` |
| `GET /documents/{id}` | read → `200` or `404` |
| `PUT /documents/{id}` | replace (body: JSON document) → `200` or `404` |
| `DELETE /documents/{id}` | delete → `200` or `404` |
| `POST /indexes/{field}` | build a secondary index on `field` |
| `GET /find?field=..&value=..` | documents where `field == value` |
| `GET /replication/snapshot` | content of every partition file (used by followers at startup) |

Invalid JSON → `400`, `_id` already taken → `409`.

The Docker image runs this server, with its data in the `/data` volume:

```bash
docker build -t minidocdb .
docker run -p 8080:8080 -v minidocdb-data:/data minidocdb
```

### Sharded and replicated cluster (Docker Compose)

You'll need Docker. `docker-compose.yml` starts four instances of the REST server, each with its own volume. Documents are split between **2 shards**, and each shard is **replicated** on 2 instances:

| Service | Shard | Role | Port on your machine |
|---------|-------|------|----------------------|
| `db-0`  | 0 | leader: applies writes and copies them to `db-1` | 8080 |
| `db-1`  | 0 | follower of `db-0` | 8081 |
| `db-2`  | 1 | leader: applies writes and copies them to `db-3` | 8082 |
| `db-3`  | 1 | follower of `db-2` | 8083 |

**You can send any request to any instance.** It finds where the document lives and forwards the request if needed:

1. **Which shard?** `shard = floorDiv(hash(_id), 4) mod 2`. If the document belongs to the other shard, the request is forwarded to that shard's leader. A `POST` without `_id` gets one generated first, since the `_id` decides the shard.
2. **Leader or follower?** Inside the right shard, a write that lands on a follower is forwarded to its leader. Reads are served directly.
3. **Replication.** The leader applies the write, copies it to its follower, and answers.

`GET /find` asks every shard and merges the results. `POST /indexes/{field}` builds the index on every instance of every shard.

```bash
# build the image and start the cluster in the background
docker compose up -d --build

# check each instance: role and shard
curl localhost:8080/health
curl localhost:8083/health

# write anywhere: each document ends up in its shard (2 copies)
curl -X POST localhost:8081/documents -d '{"_id":"1","owner":"alice","score":10}'
curl -X POST localhost:8081/documents -d '{"_id":"5","owner":"bob","score":20}'
curl -X PUT  localhost:8083/documents/1 -d '{"owner":"alice","score":15}'

# read anywhere
curl localhost:8082/documents/1

# see where documents are stored: each shard holds only part of them
docker compose exec db-0 sh -c 'cat /data/part-*.jsonl'
docker compose exec db-2 sh -c 'cat /data/part-*.jsonl'

# search across all shards
curl -X POST localhost:8080/indexes/owner
curl 'localhost:8083/find?field=owner&value=bob'

# simulate a failure, write while db-1 is down, bring it back: it catches up
docker compose stop db-1
curl -X POST localhost:8080/documents -d '{"_id":"2","owner":"bob"}'
docker compose start db-1

# logs (replication and routing errors show up here)
docker compose logs -f db-0

# stop the cluster (data is kept in the volumes)
docker compose down

# stop the cluster and wipe all data
docker compose down -v
```

A write returns `201`/`200` once the leader of its shard has applied it and its follower has confirmed it, so the document exists on two instances. If the follower doesn't answer, the leader returns `503 write not replicated`: the write is kept on the leader but is not guaranteed to be anywhere else. If the leader of the target shard is down, writes to that shard return `503 leader unreachable`; the other shard keeps working.

When a follower starts, it first downloads a full copy of its leader's data (`GET /replication/snapshot`), replaces its own, and only then accepts requests. This is how an instance that was down catches up. If the leader can't be reached, the follower starts with its local data.

All instances handle requests on 8 threads (an instance may wait for another shard while that shard waits for it). On a leader, "apply the write + copy it to the follower" runs under a lock, so writes reach the follower in the same order.

Configuration (already set in `docker-compose.yml`, environment variables of the server):

| Variable | Meaning | Default |
|---|---|---|
| `ROLE` | `leader` or `follower` | `leader` |
| `PEERS` | leader only: comma-separated follower URLs | none |
| `LEADER` | follower only: leader URL (required) | none |
| `SHARDS` | comma-separated URLs of the leader of each shard; empty = no sharding | none |
| `SHARD` | shard of this instance (0, 1, ...) | `0` |
| `PORT` | HTTP port | `8080` |
| `DATA_DIR` | data directory | `/data` in the image |

### Kubernetes

`k8s/minidocdb.yaml` deploys the same cluster (2 shards x 2 instances) on Kubernetes:

- a **StatefulSet** `minidocdb` with 4 pods, `minidocdb-0` to `-3`. Each pod gets its own volume (`volumeClaimTemplates`), so data survives a pod restart. Pods are spread across nodes when possible (`podAntiAffinity`).
- the role comes from the pod number `n`: shard = `n / 2`, leader if `n` is even. So `minidocdb-0` leads shard 0 (follower `-1`), `minidocdb-2` leads shard 1 (follower `-3`). Each pod finds the others by DNS (`minidocdb-0.minidocdb`, ...), thanks to the headless Service `minidocdb`.
- a Service `minidocdb-client` that load-balances clients over the 4 pods (each pod routes requests to the right shard and leader).

Local run with [kind](https://kind.sigs.k8s.io/), on the current `kubectl` cluster (`kind create cluster --config k8s/kind-cluster.yaml` gives a 1 control plane + 3 workers cluster):

```bash
k8s/run.sh up     # build the image, load it into kind, deploy in namespace minidocdb
k8s/run.sh test   # sharding, replication, routing, find across shards, pod stopped and caught up
k8s/run.sh down   # delete everything (pods, services, volumes)
```

`test` prints each step. Expected: the 10 documents are split between the shards, the two pods of a shard always hold the same number of documents, all 10 documents are readable from any pod, and `find` returns all 10.

## Presentation

The project will be demoed on December 8, 2026. The repository is frozen after the presentation: no commits after that date.
