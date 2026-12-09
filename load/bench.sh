#!/usr/bin/env bash
# load/bench.sh: the whole benchmark on this machine, in one command, from the repo's root folder:
#
#   ./load/bench.sh
#
# For each strategy: a fresh database, the app restarted on that strategy (with Kafka, so events are published
# while the load runs), and a new tenant. Then for each traffic shape: one warm-up run, thrown away, and RUNS
# measured runs. Every run gets its own new accounts (load/k6/lib.js says what a run does).
#
# Everything lands in docs/benchmarks/<date>_<time>/: environment.txt (this machine and these settings), raw/ (each
# run's k6 output), results.csv (one line per run), and results.md (the table, from load/BenchmarkTable.java).
# With the defaults it takes about an hour. Plugged in, best-performance power mode, browser and IDE closed.
# It stops any LedgerCore containers first (Prometheus and Grafana too: they'd use CPU), and it deletes the Compose
# database volume, pgdata, before each strategy: the local stack's data doesn't survive a benchmark.
#
# Settings, all optional: VUS (32), RUN_SECONDS (60), RUNS (3), ACCOUNTS (1000),
# STRATEGIES ("PESSIMISTIC OPTIMISTIC SERIALIZABLE"), SHAPES ("uniform hot duplicates"). For example, a quick check
# that everything works: RUN_SECONDS=10 RUNS=1 ./load/bench.sh
set -euo pipefail
cd "$(dirname "$0")/.."

VUS=${VUS:-32}
RUN_SECONDS=${RUN_SECONDS:-60}         # not SECONDS: bash already uses that name
RUNS=${RUNS:-3}
ACCOUNTS=${ACCOUNTS:-1000}
STRATEGIES=${STRATEGIES:-"PESSIMISTIC OPTIMISTIC SERIALIZABLE"}
SHAPES=${SHAPES:-"uniform hot duplicates"}
COMPOSE=${COMPOSE:-docker compose}       # how to call Compose (only the build sandbox changes it)
BUILD=${BUILD:-1}                        # 0 skips building the app's image
OUT=docs/benchmarks/$(date +%Y-%m-%d_%H%M)
mkdir -p "$OUT/raw"

script_for() {
  case "$1" in
    uniform) echo transfers-uniform.js ;;
    hot) echo transfers-hot.js ;;
    duplicates) echo duplicates.js ;;
    *) echo "unknown shape $1" >&2; exit 1 ;;
  esac
}

wait_for_app() {
  for _ in $(seq 1 120); do
    if curl -sf --noproxy '*' http://localhost:8080/actuator/health > /dev/null; then return 0; fi
    sleep 1
  done
  echo "the app didn't come up in 2 minutes; see: $COMPOSE logs app" >&2
  exit 1
}

if [ "$BUILD" = 1 ]; then
  $COMPOSE build app
fi

{
  echo "date: $(date -Is)"
  echo "commit: $(git rev-parse HEAD 2>/dev/null || echo unknown)$(git diff --quiet 2>/dev/null || echo ' (plus uncommitted changes)')"
  echo "settings: VUS=$VUS RUN_SECONDS=$RUN_SECONDS RUNS=$RUNS ACCOUNTS=$ACCOUNTS"
  echo "strategies: $STRATEGIES; shapes: $SHAPES"
  echo "cpu:$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2)"
  echo "cpus visible here: $(nproc)"
  free -h | head -2
  echo "kernel: $(uname -sr)"
  if command -v wsl.exe > /dev/null; then wsl.exe --version 2>/dev/null | tr -d '\r\0' | head -3 || true; fi
  docker version --format 'docker server: {{.Server.Version}}'
  docker info --format 'docker: {{.NCPU}} CPUs, {{.MemTotal}} bytes of memory'
  echo "containers (limits, images, JVM options):"
  $COMPOSE --profile events config | grep -E '^  [a-z0-9]+:$|image:|mem_limit|cpus|JAVA_TOOL_OPTIONS|-c ' || true
  echo "load generator: k6 in a container on the same machine as the app and the database"
} > "$OUT/environment.txt"

echo "results go to $OUT"
$COMPOSE --profile events --profile full --profile bench down --remove-orphans > /dev/null 2>&1
for strategy in $STRATEGIES; do
  echo "== $strategy: fresh database, app restarted"
  $COMPOSE --profile events down -v --remove-orphans > /dev/null 2>&1
  LEDGER_STRATEGY=$strategy $COMPOSE --profile events up -d > /dev/null 2>&1
  wait_for_app
  if [ "$strategy" = "$(echo "$STRATEGIES" | awk '{print $1}')" ]; then
    $COMPOSE exec -T postgres psql -U ledger_owner -d ledger -At -c "SELECT 'postgres: ' || string_agg(name || '=' \
      || setting, ', ') FROM pg_settings WHERE name IN ('shared_buffers', 'max_connections', 'synchronous_commit', \
      'fsync', 'deadlock_timeout')" >> "$OUT/environment.txt"
  fi
  read -r _tenant funding key < <($COMPOSE exec -T postgres psql -U ledger_owner -d ledger -At -F ' ' \
    -v name="bench-$strategy" -v currency=INR < ops/new-tenant.sql)
  for shape in $SHAPES; do
    for n in $(seq 0 "$RUNS"); do
      label=$([ "$n" = 0 ] && echo warmup || echo "run$n")
      raw="$OUT/raw/$strategy-$shape-$label.txt"
      echo "   $shape $label"
      $COMPOSE run --rm -e API_KEY="$key" -e FUNDING_ACCOUNT="$funding" -e ACCOUNTS="$ACCOUNTS" -e VUS="$VUS" \
        -e SECONDS="$RUN_SECONDS" -e RUN_LABEL="$label" k6 run -q "/scripts/$(script_for "$shape")" > "$raw" 2>&1 \
        || echo "   k6 exited with an error; see $raw"
      if [ ! -f "$OUT/results.csv" ]; then
        grep '^COLUMNS,' "$raw" | cut -d, -f2- > "$OUT/results.csv" || true
      fi
      grep '^RESULT,' "$raw" | cut -d, -f2- >> "$OUT/results.csv" || echo "   no RESULT line; see $raw"
    done
  done
done
$COMPOSE --profile events down -v --remove-orphans > /dev/null 2>&1

java load/BenchmarkTable.java "$OUT/results.csv" > "$OUT/results.md"
cat "$OUT/results.md"
echo "done: $OUT"
