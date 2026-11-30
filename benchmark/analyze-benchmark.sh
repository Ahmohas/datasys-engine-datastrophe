#!/usr/bin/env bash
# Extracts the benchmark numbers from the engine's own logs, using the engine's own joins.
#
#   benchmark/analyze-benchmark.sh           # after run-benchmark.sh
#   SMOKE=1 benchmark/analyze-benchmark.sh   # after the smoke run
#
# 1. Snapshots every configuration's log files into one file.
# 2. Writes runs.csv, mapping each benchmark session to its configuration and repetition.
# 3. Loads the log and runs.csv into the engine and JOINS them:
#        SELECT * FROM logs, runs WHERE sessionId = r_session AND className = '...'
# 4. Reduces the joined lines to results/measurements.csv and results/joins.csv.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
BENCH="$ROOT/benchmark"
if [ "${SMOKE:-0}" = "1" ]; then RUNS="$BENCH/runs-smoke"; OUT="$BENCH/results-smoke"
else RUNS="$BENCH/runs"; OUT="$BENCH/results"; fi
CONFIGS="min max opt-min opt-max"
unset ENGINE_JAVA_OPTS

rm -rf "$OUT"
mkdir -p "$OUT/work"
cp "$RUNS/conditions.txt" "$OUT/conditions.txt"
ALL="$OUT/work/all.log"
RUNSCSV="$OUT/work/runs.csv"
: > "$ALL"
: > "$RUNSCSV"

for cfg in $CONFIGS; do
    dir="$RUNS/$cfg"
    snap="$OUT/work/$cfg.log"
    : > "$snap"
    # Rotated files have higher indexes when newer; the live file is the newest
    for i in $(seq 1 1000); do
        [ -f "$dir/logs/engine-$i.log" ] && cat "$dir/logs/engine-$i.log" >> "$snap"
    done
    cat "$dir/logs/engine.log" >> "$snap"
    cat "$snap" >> "$ALL"
    # The SELECT summary lines, in order, are the benchmark sessions: line 1 is run 0 (cold).
    # Log lines are CSV with no commas inside the message (LogText.safe), so splitting on ',' is safe.
    awk -F, -v cfg="$cfg" '
        $6 == "Executor" && $7 ~ /^statement=SELECT/ { print $2 "," cfg "," n++ }' "$snap" >> "$RUNSCSV"
done

echo "sessions mapped: $(wc -l < "$RUNSCSV")" >&2

# --- the analysis through the engine's own joins ---
cd "$OUT/work"
rm -rf data logs
E="$ROOT/engine"
"$E" -c "CREATE TABLE logs (timestamp STRING, sessionId STRING, statementNumber LONG,
                            threadId LONG, logLevel STRING, className STRING, logMessage STRING);
         CREATE TABLE runs (r_session STRING, r_config STRING, r_repetition LONG);
         COPY logs FROM 'all.log';
         COPY runs FROM 'runs.csv';" >/dev/null 2>&1 \
    || { echo "loading the log into the engine failed" >&2; exit 1; }

"$E" -c "SELECT * FROM logs WHERE logLevel = 'ERROR';" 2>/dev/null > errors.csv
if [ -s errors.csv ]; then echo "ERROR lines in the logs:" >&2; cat errors.csv >&2; exit 1; fi

"$E" -c "SELECT * FROM logs, runs WHERE sessionId = r_session AND className = 'Executor';" \
    2>/dev/null > statements.csv
"$E" -c "SELECT * FROM logs, runs WHERE sessionId = r_session AND className = 'HashJoinOperator';" \
    2>/dev/null > hashjoins.csv

# Joined rows: logs columns 1-7 (message = 7), runs columns 8-10 (session, config, repetition)
awk -F, '
    function field(msg, key,   m) { return match(msg, key "=[^ ]*") ? substr(msg, RSTART + length(key) + 1, RLENGTH - length(key) - 1) : "" }
    BEGIN { print "config,repetition,cold,mode,joinOrder,rowsOut,durationMs" }
    $7 ~ /^statement=SELECT/ {
        printf "%s,%s,%s,%s,%s,%s,%s\n", $9, $10, ($10 == 0 ? "true" : "false"),
               field($7, "mode"), field($7, "joinOrder"), field($7, "rowsOut"), field($7, "durationMs")
    }' statements.csv > "$OUT/measurements.csv"

awk -F, '
    function field(msg, key,   m) { return match(msg, key "=[^ ]*") ? substr(msg, RSTART + length(key) + 1, RLENGTH - length(key) - 1) : "" }
    BEGIN { print "config,repetition,join,tables,estRows,rowsBuild,rowsProbe,rowsOut" }
    $7 ~ /^operator=HashJoin/ {
        printf "%s,%s,%s,%s,%s,%s,%s,%s\n", $9, $10, field($7, "join"), field($7, "tables"),
               field($7, "estRows"), field($7, "rowsBuild"), field($7, "rowsProbe"), field($7, "rowsOut")
    }' hashjoins.csv > "$OUT/joins.csv"

echo "wrote $OUT/measurements.csv and $OUT/joins.csv" >&2
echo "next: java benchmark/BenchReport.java $( [ "${SMOKE:-0}" = "1" ] && echo smoke )" >&2
