#!/usr/bin/env bash
# Deploy the built backend jar to the trade-mock-clone container without mounting the
# workspace artifact directly.
#
# The old container bind-mounted backend/target/mock-platform-backend.jar. Repackaging the
# workspace replaced that inode, so the running JVM kept reading a deleted jar and threw
# NoClassDefFoundError on any new code path. This script copies the jar to a stable path
# (/tmp/mock-clone-data/mock.jar) first and mounts the copy, so future builds never touch
# the file the container has open.
#
# The container keeps its original network (trade-e2e), static IP (192.168.148.3), command
# and environment (MOCK_AUTH_ENABLED=false). /app/data (H2 database) stays where it is.
#
# Usage:
#   scripts/deploy-clone-container.sh            # copy jar, recreate container, wait for health
#   scripts/deploy-clone-container.sh --restart  # reuse the already copied jar
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
DEPLOY_DIR="${DEPLOY_DIR:-/tmp/mock-clone-data}"
DEPLOY_JAR="${DEPLOY_JAR:-$DEPLOY_DIR/mock.jar}"
CONTAINER="${CONTAINER:-trade-mock-clone}"
NETWORK="${NETWORK:-trade-e2e}"
CONTAINER_IP="${CONTAINER_IP:-192.168.148.3}"
JDK_DIR="${JDK_DIR:-/tmp/trade-jre/jdk-21.0.2}"
IMAGE="${IMAGE:-python:3.12-slim}"
HEALTH_URL="${HEALTH_URL:-http://127.0.0.1:8081/api/health}"

if [ "${1:-}" != "--restart" ]; then
  if [ ! -f "$JAR" ]; then
    echo "[deploy] missing jar: $JAR (run mvn package first)" >&2
    exit 1
  fi
  mkdir -p "$DEPLOY_DIR"
  # Copy to a temporary name and rename: the running container must never see a half-written
  # jar, and the rename replaces the directory entry while the old file stays readable.
  cp "$JAR" "$DEPLOY_JAR.tmp"
  mv "$DEPLOY_JAR.tmp" "$DEPLOY_JAR"
  echo "[deploy] copied $(basename "$JAR") ($(wc -c < "$DEPLOY_JAR" | tr -d ' ') bytes) to $DEPLOY_JAR"
fi

if [ ! -f "$DEPLOY_JAR" ]; then
  echo "[deploy] missing deployed jar: $DEPLOY_JAR" >&2
  exit 1
fi

if docker inspect "$CONTAINER" >/dev/null 2>&1; then
  echo "[deploy] removing existing container $CONTAINER"
  docker rm -f "$CONTAINER" >/dev/null
fi

echo "[deploy] starting $CONTAINER on $NETWORK with IP $CONTAINER_IP"
# The H2 URL is ./data/mockdb, so the working directory must stay /app for /app/data to be used.
docker run -d \
  --name "$CONTAINER" \
  --network "$NETWORK" \
  --ip "$CONTAINER_IP" \
  --restart no \
  -w /app \
  -v "$DEPLOY_DIR:/app/data" \
  -v "$DEPLOY_JAR:/app/mock.jar:ro" \
  -v "$JDK_DIR:/opt/jdk:ro" \
  -e MOCK_AUTH_ENABLED=false \
  -e LANG=C.UTF-8 \
  "$IMAGE" \
  /opt/jdk/bin/java -Xms128m -Xmx512m -jar /app/mock.jar \
  --server.port=8081 --server.address=0.0.0.0 >/dev/null

echo "[deploy] waiting for $HEALTH_URL"
for _ in $(seq 1 60); do
  if curl -fsS -m 2 "$HEALTH_URL" >/dev/null 2>&1; then
    echo "[deploy] healthy"
    exit 0
  fi
  sleep 1
done

echo "[deploy] health check failed; last container logs:" >&2
docker logs --tail 80 "$CONTAINER" >&2 || true
exit 1
