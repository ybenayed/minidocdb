#!/usr/bin/env bash
# Usage: k8s/run.sh up | test | down
set -euo pipefail
cd "$(dirname "$0")/.."
NS=minidocdb
K="kubectl -n $NS"

call() { $K exec "$1" -- curl -s -X "$2" "localhost:8080$3" ${4:+-d "$4"}; echo; }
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
    echo "== pods";               $K get pods -o wide
    echo "== roles";              for i in 0 1 2; do $K logs minidocdb-$i | grep Role; done
    echo "== write on leader";    call minidocdb-0 POST /documents '{"_id":"1","owner":"alice"}'
    echo "== read on followers";  call minidocdb-1 GET /documents/1; call minidocdb-2 GET /documents/1
    echo "== write on follower";  call minidocdb-1 POST /documents '{"_id":"2","owner":"bob"}'
    echo "== read on leader";     call minidocdb-0 GET /documents/2
    echo "== kill minidocdb-2, write while it is down"
    $K delete pod minidocdb-2 --wait=false >/dev/null
    call minidocdb-0 POST /documents '{"_id":"3","owner":"carol"}'
    wait_ready
    echo "== minidocdb-2 caught up"; call minidocdb-2 GET /documents/3
    echo "== kill leader, data kept in its volume"
    $K delete pod minidocdb-0 >/dev/null; wait_ready
    call minidocdb-0 GET /documents/1
    ;;
  down)
    kubectl delete ns $NS
    rm -rf target/k8s-tmp
    ;;
  *)
    echo "usage: $0 up | test | down"; exit 2
    ;;
esac
