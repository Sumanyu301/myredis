#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
OUT="${1:-${TMPDIR:-/tmp}/myredis-benchmark}"
REQUESTS="${REQUESTS:-300000}"
CLIENTS="${CLIENTS:-50}"
TESTS="ping_mbulk,set,get,incr,lpush,rpush,lpop,rpop,sadd,hset,zadd,lrange_100"
REDIS_PORT=6391
MYREDIS_PORT=7391

mkdir -p "$OUT"
rm -f "$OUT"/*.csv "$OUT"/*.aof "$OUT"/appendonlydir -r 2>/dev/null || true
mvn -q package -DskipTests

redis-server --port "$REDIS_PORT" --save "" --appendonly yes --appendfsync everysec --dir "$OUT" > "$OUT/redis.log" 2>&1 &
REDIS_PID=$!
java -jar target/myredis.jar --port "$MYREDIS_PORT" --aof "$OUT/myredis.aof" > "$OUT/myredis.log" 2>&1 &
MYREDIS_PID=$!
trap 'kill "$MYREDIS_PID" "$REDIS_PID" 2>/dev/null || true' EXIT
sleep 2

echo "Warming up the JVM..."
redis-benchmark -p "$MYREDIS_PORT" -t "$TESTS" -n 100000 -c "$CLIENTS" -q > /dev/null 2>&1

for PIPELINE in 1 16; do
  echo "Pipeline $PIPELINE: Redis..."
  redis-benchmark -p "$REDIS_PORT" -t "$TESTS" -n "$REQUESTS" -c "$CLIENTS" -P "$PIPELINE" --csv > "$OUT/redis_P$PIPELINE.csv" 2>/dev/null
  echo "Pipeline $PIPELINE: myredis..."
  redis-benchmark -p "$MYREDIS_PORT" -t "$TESTS" -n "$REQUESTS" -c "$CLIENTS" -P "$PIPELINE" --csv > "$OUT/myredis_P$PIPELINE.csv" 2>/dev/null
done

python3 - "$OUT" <<'PY'
import csv, sys
out = sys.argv[1]
def load(name):
    return {row["test"].split(" (")[0]: row for row in csv.DictReader(open(f"{out}/{name}"))}
for pipeline in (1, 16):
    redis, mine = load(f"redis_P{pipeline}.csv"), load(f"myredis_P{pipeline}.csv")
    print(f"\nPipeline {pipeline}")
    print(f"{'command':<12}{'redis ops/s':>14}{'myredis ops/s':>16}{'ratio':>8}")
    for test, row in redis.items():
        if test in mine:
            ratio = float(mine[test]["rps"]) / float(row["rps"])
            print(f"{test:<12}{float(row['rps']):>14,.0f}{float(mine[test]['rps']):>16,.0f}{ratio:>8.0%}")
PY
