#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
EXPORTER="${REDIS_EXPORTER:-$HOME/.local/share/redis_exporter/redis_exporter-v1.100.0.darwin-arm64/redis_exporter}"
DATA_DIR="${TMPDIR:-/tmp}/myredis-monitoring"
mkdir -p "$DATA_DIR/prometheus" "$DATA_DIR/grafana"

trap 'kill 0' EXIT

"$EXPORTER" -redis.addr redis://localhost:7379 > "$DATA_DIR/exporter.log" 2>&1 &
prometheus --config.file=monitoring/prometheus.yml --storage.tsdb.path="$DATA_DIR/prometheus" > "$DATA_DIR/prometheus.log" 2>&1 &
MYREDIS_DASHBOARDS="$PWD/monitoring/grafana/dashboards" grafana server \
  --homepath "$(brew --prefix grafana)/share/grafana" \
  cfg:default.paths.data="$DATA_DIR/grafana" \
  cfg:default.paths.logs="$DATA_DIR/grafana" \
  cfg:default.paths.provisioning="$PWD/monitoring/grafana/provisioning" \
  cfg:auth.anonymous.enabled=true \
  cfg:auth.anonymous.org_role=Admin \
  cfg:dashboards.default_home_dashboard_path="$PWD/monitoring/grafana/dashboards/myredis.json" \
  > "$DATA_DIR/grafana.log" 2>&1 &

echo "Exporter http://localhost:9121/metrics"
echo "Prometheus http://localhost:9090"
echo "Grafana http://localhost:3000/d/myredis"
wait
