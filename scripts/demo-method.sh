#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

SERVER="${MOCK_SERVER:-http://localhost:8081}"
PROJECT="${MOCK_PROJECT:-DEMO}"
AGENT_JAR="$ROOT/mock-agent/target/mock-agent.jar"
CLASSES="$ROOT/demo-app/target/classes"

MVN="${MVN:-$HOME/tools/apache-maven-3.9.11/bin/mvn}"
MVN_SETTINGS="${MVN_SETTINGS:-$HOME/tools/maven-settings-aliyun.xml}"

if [ ! -f "$AGENT_JAR" ] || [ ! -d "$CLASSES" ]; then
  echo "[demo] building mock-agent and demo-app..."
  if [ -x "$MVN" ] && [ -f "$MVN_SETTINGS" ]; then
    "$MVN" -B -s "$MVN_SETTINGS" -q -pl mock-agent,demo-app -am package -DskipTests
  else
    mvn -B -q -pl mock-agent,demo-app -am package -DskipTests
  fi
fi

ENVIRONMENT="${MOCK_ENVIRONMENT:-}"
AGENT_ARGS="server=${SERVER},projectCode=${PROJECT},refreshSeconds=0"
if [ -n "$ENVIRONMENT" ]; then
  AGENT_ARGS="$AGENT_ARGS,environment=${ENVIRONMENT}"
fi

echo "[demo] server=${SERVER} project=${PROJECT} environment=${ENVIRONMENT:-<default>}"
java -javaagent:"$AGENT_JAR"="$AGENT_ARGS" \
  -cp "$CLASSES" com.example.demo.DemoMain
