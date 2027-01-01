#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
SEEDS="${SEEDS:-10}"
COMMANDS="${COMMANDS:-20000}"
REDIS_PORT=6392
MYREDIS_PORT=7392
WORK="$(mktemp -d)"

mvn -q package -DskipTests

redis-server --port "$REDIS_PORT" --save "" --appendonly no --dir "$WORK" > "$WORK/redis.log" 2>&1 &
REDIS_PID=$!
java -jar target/myredis.jar --port "$MYREDIS_PORT" --aof "$WORK/myredis.aof" > "$WORK/myredis.log" 2>&1 &
MYREDIS_PID=$!
trap 'kill "$MYREDIS_PID" "$REDIS_PID" 2>/dev/null || true; rm -rf "$WORK"' EXIT
sleep 2

echo "Redis: $(redis-server --version | awk '{print $3}')  |  $SEEDS seeds x $COMMANDS commands"
failed=0
for seed in $(seq 1 "$SEEDS"); do
  if java -cp target/classes com.myredis.fuzz.DifferentialFuzzer --seed "$seed" --commands "$COMMANDS" \
      --redis-port "$REDIS_PORT" --myredis-port "$MYREDIS_PORT" > "$WORK/seed$seed.txt" 2>&1; then
    echo "seed $seed: $(sed -n 1p "$WORK/seed$seed.txt" | cut -d: -f2 | cut -d'(' -f1) - all identical"
  else
    failed=$((failed + 1))
    cat "$WORK/seed$seed.txt"
  fi
done
echo
if [ "$failed" -eq 0 ]; then
  echo "Every seed matched Redis byte for byte"
else
  echo "$failed of $SEEDS seeds found differences"
  exit 1
fi
