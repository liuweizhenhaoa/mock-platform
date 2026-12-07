#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

SERVER="${MOCK_SERVER:-http://localhost:8080}"
PROJECT="${MOCK_PROJECT:-DEMO}"
AGENT_JAR="$ROOT/mock-agent/target/mock-agent.jar"
CLASSES="$ROOT/demo-app/target/classes"

if [ ! -f "$AGENT_JAR" ] || [ ! -d "$CLASSES" ]; then
  echo "[demo] building mock-agent and demo-app..."
  mvn -B -q -pl mock-agent,demo-app -am package -DskipTests
fi

echo "[demo] server=${SERVER} project=${PROJECT}"
java -javaagent:"$AGENT_JAR"=server="${SERVER}",projectCode="${PROJECT}",refreshSeconds=0 \
  -cp "$CLASSES" com.example.demo.DemoMain
