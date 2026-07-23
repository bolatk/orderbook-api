#!/usr/bin/env bash
#
# Запуск нагрузочного бенчмарка Aeron-стакана.
#
# Использование:
#   scripts/run-benchmark.sh [ipc|udp] [доп. -D свойства...]
#
# Свойства (переопределяются через -D...):
#   orderbook.warmup              (по умолчанию 50000)
#   orderbook.latency.messages    (300000)
#   orderbook.latency.rate        (50000 msg/s)
#   orderbook.throughput.messages (1000000)
#
# Результаты пишутся в target/benchmark/results-<transport>.json
set -euo pipefail
cd "$(dirname "$0")/.."

TRANSPORT="${1:-ipc}"; shift || true

# Java 17+ требует открыть внутренние пакеты для off-heap буферов Aeron/Agrona.
JVM_OPTS=(
  --add-opens java.base/sun.nio.ch=ALL-UNNAMED
  --add-opens java.base/java.nio=ALL-UNNAMED
  --add-opens java.base/java.lang.reflect=ALL-UNNAMED
  --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  -Dagrona.disable.bounds.checks=true
  -XX:+UseParallelGC
  -Xms2g -Xmx2g -XX:+AlwaysPreTouch
)

if [ ! -f target/classes/com/akaibo/orderbook/bench/LatencyBenchmark.class ]; then
  mvn -q compile
fi
if [ ! -f target/cp.txt ]; then
  mvn -q dependency:build-classpath -Dmdep.outputFile=target/cp.txt
fi

CP="target/classes:$(cat target/cp.txt)"
JAVA_BIN="${JAVA:-java}"

exec "$JAVA_BIN" "${JVM_OPTS[@]}" "$@" -cp "$CP" \
  com.akaibo.orderbook.bench.LatencyBenchmark "$TRANSPORT"
