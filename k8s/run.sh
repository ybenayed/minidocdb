#!/usr/bin/env bash
# Usage: k8s/run.sh up | test | down
set -euo pipefail
cd "$(dirname "$0")/.."
NS=minidocdb
K="kubectl -n $NS"

call() { $K exec "$1" -- curl -s -X "$2" "localhost:8080$3" ${4:+-d "$4"}; echo; }
counts() { for i in 0 1 2 3; do echo "minidocdb-$i: $($K exec minidocdb-$i -- sh -c 'cat /data/part-*.jsonl 2>/dev/null | wc -l')"; done; }
wait_ready() { $K rollout status statefulset/minidocdb --timeout=180s >/dev/null; }

case "${1:-}" in
  up)
    docker build -q -t minidocdb .
    mkdir -p target/k8s-tmp
    TMPDIR=$PWD/target/k8s-tmp kind load docker-image minidocdb
    kubectl create ns $NS --dry-run=client -o yaml | kubectl apply -f -
    $K apply -f k8s/minidocdb.yaml
    wait_ready
    $K get pods -o wide
    ;;
  test)
    echo "== pods";  $K get pods -o wide
    echo "== roles"; for i in 0 1 2 3; do $K logs minidocdb-$i | grep Role; done
    echo "== 10 writes, all sent to minidocdb-1"
    for i in $(seq 1 10); do call minidocdb-1 POST /documents "{\"_id\":\"$i\",\"owner\":\"user\"}" >/dev/null; done
    echo "== documents stored per pod (shard 0 = pods 0,1 / shard 1 = pods 2,3)"; counts
    echo "== read the 10 documents from minidocdb-3"
    ok=0; for i in $(seq 1 10); do call minidocdb-3 GET /documents/$i | grep -q '"_id"' && ok=$((ok + 1)); done; echo "$ok/10"
    echo "== index + find across shards"
    call minidocdb-0 POST /indexes/owner
    call minidocdb-2 GET "/find?field=owner&value=user" | grep -o '"_id"' | wc -l
    echo "== stop minidocdb-3, write while it is down, start it again"
    $K scale statefulset minidocdb --replicas=3 >/dev/null
    $K wait --for=delete pod/minidocdb-3 --timeout=120s >/dev/null
    for i in $(seq 11 18); do call minidocdb-0 POST /documents "{\"_id\":\"$i\"}" >/dev/null; done
    $K scale statefulset minidocdb --replicas=4 >/dev/null
    wait_ready
    echo "== minidocdb-3 caught up (same count as minidocdb-2)"; counts
    echo "== kill leader of shard 0, data kept in its volume"
    $K delete pod minidocdb-0 >/dev/null; wait_ready
    call minidocdb-3 GET /documents/1
    ;;
  down)
    kubectl delete ns $NS
    rm -rf target/k8s-tmp
    ;;
  *)
    echo "usage: $0 up | test | down"; exit 2
    ;;
esac
