#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

BACKEND_PORT="${BACKEND_PORT:-8080}"
FRONTEND_PORT="${FRONTEND_PORT:-5173}"
export BACKEND_PORT

mkdir -p logs data

need_build=0
for artifact in backend/target/mock-platform-backend.jar \
                 mock-agent/target/mock-agent.jar \
                 demo-app/target/demo-app.jar; do
  if [ ! -f "$artifact" ]; then
    need_build=1
  fi
done
if [ "$need_build" = "1" ]; then
  echo "[start] building Maven modules..."
  mvn -B -q package -DskipTests
fi

if [ ! -d frontend/node_modules ]; then
  echo "[start] installing frontend dependencies..."
  (cd frontend && npm install --no-audit --no-fund)
fi

if curl -sf "http://localhost:${BACKEND_PORT}/api/health" | grep -q mock-platform; then
  echo "[start] backend already running on port ${BACKEND_PORT}"
else
  echo "[start] starting backend on port ${BACKEND_PORT}..."
  nohup java -jar backend/target/mock-platform-backend.jar \
    --server.port="${BACKEND_PORT}" > logs/backend.log 2>&1 &
  echo $! > logs/backend.pid
  backend_ok=0
  for _ in $(seq 1 60); do
    sleep 1
    if curl -sf "http://localhost:${BACKEND_PORT}/api/health" | grep -q mock-platform; then
      backend_ok=1
      break
    fi
  done
  if [ "$backend_ok" != "1" ]; then
    echo "[start] backend failed to start. Last log lines:"
    tail -40 logs/backend.log
    exit 1
  fi
fi

if curl -sf "http://localhost:${FRONTEND_PORT}/" >/dev/null; then
  echo "[start] frontend already running on port ${FRONTEND_PORT}"
else
  echo "[start] starting frontend on port ${FRONTEND_PORT}..."
  (
    cd frontend
    nohup node node_modules/vite/bin/vite.js --host 0.0.0.0 --port "${FRONTEND_PORT}" \
      > ../logs/frontend.log 2>&1 &
    echo $! > ../logs/frontend.pid
  )
  frontend_ok=0
  for _ in $(seq 1 40); do
    sleep 1
    if curl -sf "http://localhost:${FRONTEND_PORT}/" >/dev/null; then
      frontend_ok=1
      break
    fi
  done
  if [ "$frontend_ok" != "1" ]; then
    echo "[start] frontend failed to start. Last log lines:"
    tail -30 logs/frontend.log
    exit 1
  fi
fi

cat <<EOF

Mock Platform is running:
  Web UI      http://localhost:${FRONTEND_PORT}
  Backend     http://localhost:${BACKEND_PORT}
  Swagger UI  http://localhost:${BACKEND_PORT}/swagger-ui.html
  H2 console  http://localhost:${BACKEND_PORT}/h2-console
  Logs        ${ROOT}/logs

Verify all four mock types:  ./scripts/verify-all.sh
Run the Java agent demo:      ./scripts/demo-method.sh
Stop:                         ./stop.sh
EOF
