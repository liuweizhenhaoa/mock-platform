#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

BACKEND_PORT="${BACKEND_PORT:-8081}"
FRONTEND_PORT="${FRONTEND_PORT:-5173}"
export BACKEND_PORT
# Vite proxies /api and forwards the browser Origin, so the dev UI port must be allowed.
export MOCK_CORS_ALLOWED_ORIGINS="${MOCK_CORS_ALLOWED_ORIGINS:-http://localhost:5173,http://127.0.0.1:5173},http://localhost:${FRONTEND_PORT},http://127.0.0.1:${FRONTEND_PORT}"

MVN="${MVN:-$HOME/tools/apache-maven-3.9.11/bin/mvn}"
MVN_SETTINGS="${MVN_SETTINGS:-$HOME/tools/maven-settings-aliyun.xml}"

build_backend() {
  if [ -x "$MVN" ]; then
    if [ -f "$MVN_SETTINGS" ]; then
      "$MVN" -B -s "$MVN_SETTINGS" -q package -DskipTests
    else
      "$MVN" -B -q package -DskipTests
    fi
  else
    mvn -B -q package -DskipTests
  fi
}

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
  build_backend
fi

if [ ! -d frontend/node_modules ]; then
  echo "[start] installing frontend dependencies..."
  (cd frontend && npm install --no-audit --no-fund --registry=https://registry.npmmirror.com)
fi

if curl -sf "http://127.0.0.1:${BACKEND_PORT}/api/health" | grep -q mock-platform; then
  echo "[start] backend already running on port ${BACKEND_PORT}"
  # Spring Boot loads classes lazily from nested jars; replacing the jar under a
  # running JVM makes later loads fail (NoClassDefFoundError) and silently kills
  # request threads. Restart whenever the artifact is newer than this process.
  BACKEND_STARTED_MARKER="logs/backend.started"
  if [ -f "$BACKEND_STARTED_MARKER" ] \
    && [ backend/target/mock-platform-backend.jar -nt "$BACKEND_STARTED_MARKER" ]; then
    echo "[start] backend jar is newer than the running process; restarting"
    if [ -f logs/backend.pid ]; then
      kill "$(cat logs/backend.pid)" 2>/dev/null || true
    fi
    for _ in $(seq 1 20); do
      sleep 0.5
      lsof -nP -iTCP:"${BACKEND_PORT}" -sTCP:LISTEN >/dev/null 2>&1 || break
    done
    BACKEND_RESTART=1
  else
    [ -f "$BACKEND_STARTED_MARKER" ] || touch "$BACKEND_STARTED_MARKER"
    BACKEND_RESTART=0
  fi
else
  BACKEND_RESTART=1
fi

if [ "$BACKEND_RESTART" = "1" ]; then
  echo "[start] starting backend on port ${BACKEND_PORT} (127.0.0.1)..."
  nohup java -jar backend/target/mock-platform-backend.jar \
    --server.port="${BACKEND_PORT}" --server.address=127.0.0.1 > logs/backend.log 2>&1 &
  echo $! > logs/backend.pid
  backend_ok=0
  for _ in $(seq 1 60); do
    sleep 1
    if curl -sf "http://127.0.0.1:${BACKEND_PORT}/api/health" | grep -q mock-platform; then
      backend_ok=1
      break
    fi
  done
  if [ "$backend_ok" != "1" ]; then
    echo "[start] backend failed to start. Last log lines:"
    tail -40 logs/backend.log
    exit 1
  fi
  touch logs/backend.started
fi

if curl -sf "http://127.0.0.1:${FRONTEND_PORT}/" >/dev/null; then
  echo "[start] frontend already running on port ${FRONTEND_PORT}"
else
  echo "[start] starting frontend on port ${FRONTEND_PORT}..."
  (
    cd frontend
    nohup node node_modules/vite/bin/vite.js --host 127.0.0.1 --port "${FRONTEND_PORT}" \
      > ../logs/frontend.log 2>&1 &
    echo $! > ../logs/frontend.pid
  )
  frontend_ok=0
  for _ in $(seq 1 40); do
    sleep 1
    if curl -sf "http://127.0.0.1:${FRONTEND_PORT}/" >/dev/null; then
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

AUTH_LABEL="本机单用户免登录（固定身份 local / 本机用户）"
AUTH_HINT="打开 Web UI 直接进入控制台；数据没有跨用户/跨项目授权边界。"
if [[ -n "${MOCK_ADMIN_PASSWORD:-}" || -n "${MOCK_USER_PASSWORD:-}" || "${MOCK_AUTH_ENABLED:-}" == "true" ]]; then
  AUTH_LABEL="已启用登录认证"
  AUTH_HINT="使用 MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD 登录；未设置密码时临时口令见 logs/backend.log。"
fi

cat <<EOF

Mock Platform is running (listening on 127.0.0.1 only):
  Mode        ${AUTH_LABEL}
  Web UI      http://localhost:${FRONTEND_PORT}
  Backend     http://localhost:${BACKEND_PORT}
  Swagger UI  http://localhost:${BACKEND_PORT}/swagger-ui.html
  Access      ${AUTH_HINT}
  Logs        ${ROOT}/logs

仅本机单用户使用；多人或对外访问必须配置账号并开启认证。
Verify all mock types:  ./scripts/verify-all.sh
Verify security:        ./scripts/verify-security.sh
Verify local mode:      ./scripts/verify-local-noauth.sh
Java agent demo:        ./scripts/demo-method.sh
Stop:                   ./stop.sh
EOF
