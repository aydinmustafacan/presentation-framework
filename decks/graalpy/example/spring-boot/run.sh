#!/bin/bash
# Starts the app, waits until it answers, runs ../orders-bench/bench.mjs against it, prints memory, stops it.
# usage: ./run.sh <label> [extra java options, e.g. -Dpython.pool.size=1 -Dpython.warmup.rounds=0]
cd "$(dirname "$0")"; label=${1:-spring}; shift
port=8091
t0=$(python3 -c 'import time;print(time.time())')
java "$@" -jar target/spring-graalpy-1.0.jar --server.port=$port > app-$label.log 2>&1 &
pid=$!
for i in $(seq 900); do curl -s localhost:$port/ping >/dev/null && break; kill -0 $pid 2>/dev/null || { tail -5 app-$label.log; exit 1; }; sleep 0.1; done
t1=$(python3 -c 'import time;print(time.time())')
echo "[$label] ready after $(python3 -c "print(round(($t1-$t0)*1000))") ms"
grep -E "Python pool|Started App" app-$label.log
node ../orders-bench/bench.mjs $port $label
ps -o rss= -p $pid | awk -v l=$label '{printf "[%s] RSS %.0f MB\n", l, $1/1024}'
kill $pid; wait $pid 2>/dev/null; true
