#!/usr/bin/env bash
# Runs the Exercise 12 join-order benchmark: one three-way join in four configurations.
#
#   benchmark/run-benchmark.sh              # the full benchmark
#   SMOKE=1 benchmark/run-benchmark.sh      # tiny and fast: checks the whole pipeline first
#
# Configurations (the same query, identical predicates, identical results):
#   min      -j syntax     FROM customers, shipments, orders   filtered dimension joins first
#   max      -j syntax     FROM orders, shipments, customers   the two fact tables join first
#   opt-min  -j optimized  the min FROM list                   does the optimizer keep the good order?
#   opt-max  -j optimized  the max FROM list                   does it fix the bad order?
#
# Every configuration gets its own working directory (own data/ and logs/) and loads the data
# once. Then the query runs 1 + REPS times, each in a fresh JVM. Run 0 is the cold run and is
# excluded from the summary. Output rows go to /dev/null; the numbers come from the engine's log.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
BENCH="$ROOT/benchmark"

if [ "${SMOKE:-0}" = "1" ]; then
    CUSTOMERS=20; PER=5; CITIES=5; CITY=city003; REPS=2; RUNS="$BENCH/runs-smoke"
else
    CUSTOMERS=${CUSTOMERS:-1000}; PER=${PER:-100}; CITIES=${CITIES:-100}; CITY=${CITY:-city042}
    REPS=${REPS:-5}; RUNS="$BENCH/runs"
fi
SEED=42

[ -f "$ROOT/target/engine.jar" ] || (cd "$ROOT" && mvn -q -DskipTests package)

rm -rf "$RUNS"
mkdir -p "$RUNS/data"
java "$BENCH/GenerateJoinBench.java" "$CUSTOMERS" "$PER" "$CITIES" "$SEED" "$RUNS/data"

# Conditions, stated once for the report
{
    echo "commit: $(git -C "$ROOT" rev-parse HEAD)"
    echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "machine: $(uname -srm)"
    echo "cpu: $( (grep -m1 'model name' /proc/cpuinfo 2>/dev/null || echo 'n/a') | cut -d: -f2- )"
    echo "customers=$CUSTOMERS rowsPerCustomer=$PER cities=$CITIES seed=$SEED city=$CITY reps=$REPS"
    java -version 2>&1 | head -1
    java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E ' MaxHeapSize ' || true
    echo "ENGINE_JAVA_OPTS=${ENGINE_JAVA_OPTS:-}"
} > "$RUNS/conditions.txt"

WHERE="o_custname = s_custname AND s_custname = c_name AND c_city = '$CITY'"
FROM_MIN="customers, shipments, orders"
FROM_MAX="orders, shipments, customers"

run_config() {   # name mode from-list
    local name=$1 mode=$2 from=$3 dir="$RUNS/$1"
    mkdir -p "$dir"
    cd "$dir"
    echo "$name: load" >&2
    "$ROOT/engine" -c "CREATE TABLE customers (c_name STRING, c_city STRING);
                       CREATE TABLE orders (o_orderkey LONG, o_custname STRING, o_quantity LONG);
                       CREATE TABLE shipments (s_shipkey LONG, s_custname STRING, s_weight DOUBLE);
                       COPY customers FROM '../data/customers.csv';
                       COPY orders FROM '../data/orders.csv';
                       COPY shipments FROM '../data/shipments.csv';" >/dev/null 2>&1 \
        || { echo "$name: load failed" >&2; exit 1; }
    for run in $(seq 0 "$REPS"); do
        echo "$name ($mode): run $run" >&2
        "$ROOT/engine" -j "$mode" -c "SELECT * FROM $from WHERE $WHERE;" >/dev/null 2>&1 \
            || { echo "$name: run $run failed" >&2; exit 1; }
    done
    cd "$ROOT"
}

run_config min     syntax    "$FROM_MIN"
run_config max     syntax    "$FROM_MAX"
run_config opt-min optimized "$FROM_MIN"
run_config opt-max optimized "$FROM_MAX"

echo "done: $RUNS" >&2
