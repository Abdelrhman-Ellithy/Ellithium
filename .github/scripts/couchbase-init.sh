#!/usr/bin/env bash
# Prepares a fresh Couchbase test server: one node with one bucket. Usage: couchbase-init.sh <user> <password> <bucket>
set -euo pipefail
user=$1 password=$2 bucket=$3 api=http://localhost:8091

retry() { for _ in $(seq 60); do "$@" > /dev/null 2>&1 && return 0; sleep 1; done; echo "Couchbase: no success after 60 tries: $1 ${*: -1}" >&2; return 1; }

retry curl -sf "$api/pools"
curl -sf -o /dev/null "$api/clusterInit" -d services=kv -d memoryQuota=256 -d port=SAME -d clusterName=test \
  --data-urlencode "username=$user" --data-urlencode "password=$password"
retry curl -sf -u "$user:$password" "$api/pools/default/buckets" -d "name=$bucket" -d ramQuota=128 -d bucketType=couchbase -d replicaNumber=0
ready() { curl -sf -u "$user:$password" "$api/pools/default/buckets/$bucket" | grep -q '"status":"healthy"'; }
retry ready
echo "Couchbase is ready"
