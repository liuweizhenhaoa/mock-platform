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

TOKEN="${MOCK_AGENT_TOKEN:-}"
if [ -z "$TOKEN" ]; then
  COOKIE="$(mktemp)"
  USER_NAME="${MOCK_ADMIN_USER:-admin}"
  PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
  LOGIN_CODE="$(curl -s -o /dev/null -w '%{http_code}' -c "$COOKIE" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$USER_NAME\",\"password\":\"$PASSWORD\"}" \
    "$SERVER/api/auth/login" || true)"
  if [ "$LOGIN_CODE" = "200" ]; then
    MUST_CHANGE="$(curl -s -b "$COOKIE" "$SERVER/api/auth/me" | jq -r '.mustChangePassword // false')"
    if [ "$MUST_CHANGE" = "true" ]; then
      echo "[demo] admin must change the initial password before the token can be fetched." >&2
      echo "       Change it in the Web UI, or run a temporary instance with MOCK_SKIP_PASSWORD_CHANGE=true." >&2
    else
      PROJECT_ID="$(curl -s -b "$COOKIE" "$SERVER/api/projects" \
        | jq -r --arg code "$PROJECT" '.[] | select(.code==$code) | .id // empty' | head -1)"
      if [ -n "$PROJECT_ID" ]; then
        TOKEN="$(curl -s -b "$COOKIE" "$SERVER/api/projects/$PROJECT_ID/tokens" \
          | jq -r '.agentToken // empty')"
      fi
    fi
  fi
  rm -f "$COOKIE"
fi

if [ -z "$TOKEN" ]; then
  echo "[demo] no agent token available. Set MOCK_AGENT_TOKEN=<project agent token>," >&2
  echo "       or MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD so the token can be fetched." >&2
  echo "       The token is shown in the Web UI (项目 / 环境 -> Agent Token)." >&2
  exit 1
fi

echo "[demo] server=${SERVER} project=${PROJECT} token=<set>"
java -javaagent:"$AGENT_JAR"=server="${SERVER}",projectCode="${PROJECT}",token="${TOKEN}",refreshSeconds=0 \
  -cp "$CLASSES" com.example.demo.DemoMain
