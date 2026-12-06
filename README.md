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

- [ ] **1. CRUD on disk.** A program (CLI or Java API) that handles CREATE, READ, UPDATE and DELETE and writes documents to a file on disk, one JSON document per line. That file is our "table". We measure how much data a single lookup has to read, which gives us a baseline for the next steps.
- [ ] **2. Indexes.** A function that builds an index on a given field and stores it in its own file, loosely modeled on what MongoDB does. Reads go through the index, writes keep it up to date. Same measurement as step 1, with and without the index.
- [ ] **3. Partitioning.** The table is split across several files based on a partition key, so a query that filters on that key only reads the matching partition. Open questions we'll answer here: which field to use as the key, whether to split by value, by range or by hash, and what happens to queries that don't filter on the key. We measure data read with and without partitioning.
- [ ] **4. Docker image.** Data has to survive a container restart, and instances need a way to talk to each other (most likely a REST API). Bonus: the image is built and the tests run in GitHub Actions.
- [ ] **5. Replication (and sharding as a bonus).** Several instances run side by side. Every write on one instance is copied to the others, so losing an instance loses no data. Bonus: put the partitions from step 3 on different instances and route each request to the right one.
- [ ] **6. Kubernetes.** Manifests (in `k8s/`) that deploy the database across several nodes.

## Project layout

```
minidocdb/
├── pom.xml                  Maven build (Java 17, Jackson, JUnit 5)
├── Dockerfile               container image (step 4)
├── docker-compose.yml       3-instance replicated cluster (step 5)
├── k8s/                     Kubernetes manifests (step 6)
└── src/
    ├── main/java/com/minidocdb/
    │   ├── Main.java            CLI
    │   ├── DocumentStore.java   CRUD engine (JSON Lines file)
    │   └── Metrics.java         lines / bytes read counters
    └── test/java/com/minidocdb/
        └── DocumentStoreTest.java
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

One command per run. Result on stdout, read metrics on stderr. Default file: `data/posts.jsonl` (override with `--file`).

```bash
./minidocdb create '{"_id":"1","owner":"alice","score":10}'
./minidocdb read 1
./minidocdb update 1 '{"owner":"alice","score":15}'
./minidocdb delete 1
./minidocdb compact
./minidocdb --file data/other.jsonl read 1   # another "table"
```

`./minidocdb` is a wrapper around `java -jar target/minidocdb.jar`. Exit codes: `0` ok, `1` not found / error, `2` bad usage.

### Replicated cluster (Docker Compose)

You'll need Docker. `docker-compose.yml` starts three instances of the REST server, each with its own volume:

| Service | Role     | Port on your machine |
|---------|----------|----------------------|
| `db-0`  | leader: accepts writes and forwards them to the followers | 8080 |
| `db-1`  | follower | 8081 |
| `db-2`  | follower | 8082 |

```bash
# build the image and start the cluster in the background
docker compose up -d --build

# check each instance and its role
curl localhost:8080/health
curl localhost:8081/health

# write on the leader...
curl -X POST localhost:8080/documents -d '{"_id":"1","owner":"alice","score":10}'
curl -X PUT  localhost:8080/documents/1 -d '{"owner":"alice","score":15}'
curl -X DELETE localhost:8080/documents/1

# ...read on any instance
curl localhost:8081/documents/1
curl localhost:8082/documents/1

# simulate a failure, then bring the instance back
docker compose stop db-1
docker compose start db-1

# logs (replication errors show up in the leader's logs)
docker compose logs -f db-0

# stop the cluster (data is kept in the volumes)
docker compose down

# stop the cluster and wipe all data
docker compose down -v
```

A write on the leader returns `201`/`200` once at least one follower has confirmed it, so the document exists on at least two instances. If no follower answers, the leader returns `503 write not replicated`: the write is kept on the leader but is not guaranteed to be anywhere else.

Configuration (already set in `docker-compose.yml`, environment variables of the server):

| Variable | Meaning | Default |
|---|---|---|
| `ROLE` | `leader` or `follower` | `leader` |
| `PEERS` | leader only: comma-separated follower URLs | none |
| `LEADER` | follower only: leader URL (required) | none |
| `PORT` | HTTP port | `8080` |
| `DATA_DIR` | data directory | `/data` in the image |

## Presentation

The project will be demoed on December 8, 2026. The repository is frozen after the presentation: no commits after that date.
