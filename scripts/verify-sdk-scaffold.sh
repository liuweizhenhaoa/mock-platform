#!/usr/bin/env bash
# Isolated verification for npx 一键接入脚手架 + 框架代理模板 + SDK 升级提示 (backlog R29).
#
# No backend / browser needed: runs mock-frontend-sdk/bin/cli.mjs against a tiny local platform
# fixture (scripts/sdk-platform-fixture.mjs) and asserts generated files, offline fallback, auth
# failures, framework templates, config validation and the SDK version/upgrade hint.
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CLI="$ROOT/mock-frontend-sdk/bin/cli.mjs"
FIXTURE="$ROOT/scripts/sdk-platform-fixture.mjs"
SDK_PKG="$ROOT/mock-frontend-sdk/package.json"
SDK_VERSION_FILE="$ROOT/mock-frontend-sdk/src/version.js"
CONTROLLER="$ROOT/backend/src/main/java/com/example/mockplatform/controller/MockClientConfigController.java"
PASS=0
FAIL=0

log() { printf '[sdk-scaffold] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle' in ${text:0:220})"; fi
}
check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpected '$needle' in ${text:0:220})"; fi
}
check_file() {
  local desc="$1" file="$2"
  if [[ -f "$file" ]]; then ok "$desc"; else bad "$desc (missing $file)"; fi
}

for tool in node jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[sdk-scaffold] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$CLI" ]] || { echo "[sdk-scaffold] FAIL: missing $CLI" >&2; exit 1; }
[[ -f "$FIXTURE" ]] || { echo "[sdk-scaffold] FAIL: missing $FIXTURE" >&2; exit 1; }

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-sdk-scaffold.XXXXXX")"
PLATFORM_PID=""
cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$PLATFORM_PID" ]]; then
    kill "$PLATFORM_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    log "kept temp dir: $TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

OUT=""
ERR=""
CODE=0
run_cli() {
  OUT="$(node "$CLI" "$@" 2>"$TMP_DIR/stderr")"
  CODE=$?
  ERR="$(cat "$TMP_DIR/stderr")"
}

echo "== 版本一致性 =="
PKG_VERSION="$(node -p "require('$SDK_PKG').version")"
SRC_VERSION="$(sed -n "s/.*SDK_VERSION = '\([^']*\)'.*/\1/p" "$SDK_VERSION_FILE" | head -1)"
JAVA_VERSION="$(sed -n 's/.*SDK_LATEST_VERSION = "\([^"]*\)".*/\1/p' "$CONTROLLER" | head -1)"
check_eq "package.json 版本为 1.2.0" "$PKG_VERSION" "1.2.0"
check_eq "src/version.js 与 package.json 同版本" "$SRC_VERSION" "$PKG_VERSION"
check_eq "后端 /api/mock-client/sdk 声明同版本" "$JAVA_VERSION" "$PKG_VERSION"
check_eq "bin 指向 CLI" "$(node -p "require('$SDK_PKG').bin['mock-frontend-sdk']")" "./bin/cli.mjs"
run_cli --version
check_eq "--version 输出 SDK 版本" "$OUT" "mock-frontend-sdk $PKG_VERSION"
run_cli --help
check_eq "--help 退出码 0" "$CODE" "0"
check_contains "--help 列出 init/check 与三种框架" "$OUT" "npx mock-frontend-sdk init"
check_contains "--help 列出 framework" "$OUT" "vite|next|webpack"

echo "== 离线 init（Vite / SDK 路线）=="
APP="$TMP_DIR/vite-app"
mkdir -p "$APP"
run_cli init "$APP" --project PAY --env dev --offline --paths "/api/pay/**,/api/refund"
check_eq "离线 init 退出码 0" "$CODE" "0"
check_file "生成 mock.config.json" "$APP/mock.config.json"
check_file "生成 mock.vite.config.mjs" "$APP/mock.vite.config.mjs"
check_eq "配置 projectCode" "$(jq -r '.projectCode' "$APP/mock.config.json")" "PAY"
check_eq "配置 envCode" "$(jq -r '.envCode' "$APP/mock.config.json")" "dev"
check_eq "配置 paths 写入 --paths" "$(jq -r '.paths | join(",")' "$APP/mock.config.json")" "/api/pay/**,/api/refund"
check_eq "配置平台地址留空（同源经模板代理）" "$(jq -r '.platformBase' "$APP/mock.config.json")" ""
check_eq "配置安全默认值" "$(jq -r '[.enabled,.fallbackOn404,.devGuards,.waitForPlatform] | join(",")' "$APP/mock.config.json")" "true,true,true,true"
check_eq "生成配置通过 SDK validateConfig" \
  "$(node --input-type=module -e "import { readFileSync } from 'node:fs'; import { validateConfig } from '$ROOT/mock-frontend-sdk/src/config.js'; console.log(validateConfig(JSON.parse(readFileSync('$APP/mock.config.json','utf8'))).projectCode)")" "PAY"
check_contains "Vite SDK 路线模板保留 proxyRulePaths:false" "$(cat "$APP/mock.vite.config.mjs")" "proxyRulePaths: false"
check_contains "Vite 模板导入 mockPlatformPlugin" "$(cat "$APP/mock.vite.config.mjs")" "mockPlatformPlugin"
check_contains "init 输出下一步步骤" "$OUT" "下一步"

run_cli init "$APP" --project PAY --env dev --offline --paths "/api/pay/**,/api/refund"
check_eq "重复 init 退出码 0" "$CODE" "0"
check_contains "重复 init 报告已是最新" "$OUT" "已是最新"

printf '// custom\n' > "$APP/mock.vite.config.mjs"
run_cli init "$APP" --project PAY --env dev --offline --paths "/api/pay/**,/api/refund" --json
check_eq "修改过的模板未加 --force 不覆盖" "$(jq -r '.files[] | select(.name=="mock.vite.config.mjs") | .action' <<<"$OUT")" "skipped"
check_eq "原模板内容保持不变" "$(cat "$APP/mock.vite.config.mjs")" "// custom"
run_cli init "$APP" --project PAY --env dev --offline --paths "/api/pay/**,/api/refund" --force --json
check_eq "加 --force 覆盖已有模板" "$(jq -r '.files[] | select(.name=="mock.vite.config.mjs") | .action' <<<"$OUT")" "overwritten"
check_contains "覆盖后模板恢复为脚手架内容" "$(cat "$APP/mock.vite.config.mjs")" "mockPlatformPlugin"

echo "== 参数与回退 =="
run_cli init "$APP" --env dev --offline
check_eq "缺 --project 退出码 2" "$CODE" "2"
check_contains "缺 --project 给出用法提示" "$ERR" "--project"
run_cli init "$APP" --project PAY --env dev --framework angular --offline
check_eq "未知 framework 退出码 2" "$CODE" "2"
check_contains "未知 framework 列出可选值" "$ERR" "vite / next / webpack"
run_cli init "$APP" --project PAY --env dev --route weird --offline
check_eq "未知 route 退出码 2" "$CODE" "2"
run_cli init "$TMP_DIR/no-such-dir" --project PAY --env dev --offline
check_eq "目标目录不存在退出码 2" "$CODE" "2"
check_contains "目标目录不存在有明确提示" "$ERR" "目录不存在"

UNAPP="$TMP_DIR/unreachable-app"
mkdir -p "$UNAPP"
run_cli init "$UNAPP" --project PAY --env dev --platform "http://127.0.0.1:1" --json
check_eq "平台不可达仍可生成（退出码 0）" "$CODE" "0"
check_eq "平台不可达回退默认路径 /api/**" "$(jq -r '.paths | join(",")' <<<"$OUT")" "/api/**"
check_eq "路径来源标记为 default" "$(jq -r '.pathsSource' <<<"$OUT")" "default"
check_contains "平台不可达给出回退提示" "$(jq -r '.warnings | join(" ")' <<<"$OUT")" "回退到本地路径"

CATCHAPP="$TMP_DIR/catchall-app"
mkdir -p "$CATCHAPP"
run_cli init "$CATCHAPP" --project PAY --env dev --offline --paths "/**" --json
check_eq "根级通配 --paths 被剔除为空" "$(jq -r '.paths | length' <<<"$OUT")" "0"
check_contains "根级通配给出剔除提示" "$(jq -r '.warnings | join(" ")' <<<"$OUT")" "根级通配"

echo "== 框架模板 =="
NEXTAPP="$TMP_DIR/next-app"
mkdir -p "$NEXTAPP"
run_cli init "$NEXTAPP" --project PAY --env dev --offline --framework next
check_eq "next init 退出码 0" "$CODE" "0"
check_file "next 生成 mock.proxy.mjs" "$NEXTAPP/mock.proxy.mjs"
check_file "next 生成 mock.next.config.mjs" "$NEXTAPP/mock.next.config.mjs"
check_contains "next rewrites 代理 /mock" "$(cat "$NEXTAPP/mock.proxy.mjs")" "/mock/:path*"
check_contains "next rewrites 代理配置接口" "$(cat "$NEXTAPP/mock.proxy.mjs")" "/api/mock-client/:path*"
check_contains "next 配置模板引用 mockNextRewrites" "$(cat "$NEXTAPP/mock.next.config.mjs")" "mockNextRewrites()"

WEBAPP="$TMP_DIR/webpack-app"
mkdir -p "$WEBAPP"
run_cli init "$WEBAPP" --project PAY --env dev --offline --framework webpack --route plugin
check_eq "webpack init 退出码 0" "$CODE" "0"
check_file "webpack 生成 mock.webpack.proxy.cjs" "$WEBAPP/mock.webpack.proxy.cjs"
check_contains "webpack 模板导出代理函数" "$(cat "$WEBAPP/mock.webpack.proxy.cjs")" "module.exports = function mockProxy"
check_contains "webpack 模板代理 /api/mock-client" "$(cat "$WEBAPP/mock.webpack.proxy.cjs")" "'/api/mock-client'"
check_contains "非 vite 传 --route plugin 给出提示" "$OUT" "--route plugin 只对 vite 生效"

echo "== 平台在线模式 + 鉴权 + SDK 升级提示 =="
PORT_FILE="$TMP_DIR/platform.port"
node "$FIXTURE" --port-file "$PORT_FILE" --latest 9.9.9 --minimum 1.0.0 --token rt-token >"$TMP_DIR/platform.log" 2>&1 &
PLATFORM_PID=$!
for _ in $(seq 1 50); do
  [[ -s "$PORT_FILE" ]] && break
  sleep 0.1
done
if [[ ! -s "$PORT_FILE" ]]; then
  bad "平台替身未启动：$(cat "$TMP_DIR/platform.log" 2>/dev/null)"
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
PLATFORM="http://127.0.0.1:$(cat "$PORT_FILE")"

ONAPP="$TMP_DIR/online-app"
mkdir -p "$ONAPP"
run_cli init "$ONAPP" --project PAY --env dev --platform "$PLATFORM" --token rt-token --json
check_eq "在线 init 退出码 0" "$CODE" "0"
check_eq "使用平台下发路径（合并通配）" "$(jq -r '.paths | join(",")' <<<"$OUT")" "/api/pay,/api/refund,/api/order/*"
check_eq "路径来源标记为 platform" "$(jq -r '.pathsSource' <<<"$OUT")" "platform"
check_contains "平台答案里的根级通配被剔除并提示" "$(jq -r '.warnings | join(" ")' <<<"$OUT")" "根级通配 /** 已剔除"
check_eq "configToken 写入生成配置" "$(jq -r '.configToken' "$ONAPP/mock.config.json")" "rt-token"
check_eq "在线 init 对比自身版本给出 outdated" "$(jq -r '.sdk.status' <<<"$OUT")" "outdated"
check_eq "在线 init 给出升级命令" "$(jq -r '.sdk.upgradeCommand' <<<"$OUT")" "npm i -D mock-frontend-sdk@9.9.9"

mkdir -p "$TMP_DIR/no-token"
run_cli init "$TMP_DIR/no-token" --project PAY --env dev --platform "$PLATFORM"
check_eq "平台要求 token 但未提供时退出码 2" "$CODE" "2"
check_contains "鉴权失败带错误码" "$ERR" "HTTP 401 MOCK_CLIENT_TOKEN_INVALID"
check_contains "鉴权失败带处置提示" "$ERR" "configToken"
check_file_not_created="$(ls "$TMP_DIR/no-token" 2>/dev/null | wc -l | tr -d ' ')"
check_eq "鉴权失败不落盘任何文件" "$check_file_not_created" "0"

PRODAPP="$TMP_DIR/prod-app"
mkdir -p "$PRODAPP"
run_cli init "$PRODAPP" --project PAY --env prod --platform "$PLATFORM" --token rt-token --json
check_eq "enabled=false 仍完成生成（退出码 0）" "$CODE" "0"
check_contains "enabled=false 给出平台原因" "$(jq -r '.warnings | join(" ")' <<<"$OUT")" "enabled=false：该环境标记为生产环境"
check_eq "enabled=false 回退默认路径" "$(jq -r '.pathsSource' <<<"$OUT")" "default"

echo "== check 校验与升级判定 =="
run_cli check "$APP" --platform "$PLATFORM" --sdk-version 1.2.0 --json
check_eq "check 合法配置退出码 0" "$CODE" "0"
check_eq "check 读取 projectCode/envCode" "$(jq -r '.projectCode + "/" + .envCode' <<<"$OUT")" "PAY/dev"
check_eq "check 报告 outdated（1.2.0 < 9.9.9）" "$(jq -r '.sdk.status' <<<"$OUT")" "outdated"
check_eq "check 给出升级命令" "$(jq -r '.sdk.upgradeCommand' <<<"$OUT")" "npm i -D mock-frontend-sdk@9.9.9"
check_eq "check 记录版本来源为 --sdk-version" "$(jq -r '.installedSdkSource' <<<"$OUT")" "--sdk-version"
run_cli check "$APP" --platform "$PLATFORM" --sdk-version 1.2.0
check_eq "人类输出 check 退出码 0（非 strict）" "$CODE" "0"
check_contains "人类输出打印升级提示" "$ERR" "[升级提示] 当前 SDK 1.2.0，平台最新 9.9.9"
run_cli check "$APP" --platform "$PLATFORM" --sdk-version 1.2.0 --strict
check_eq "--strict 下过期 SDK 退出码 1" "$CODE" "1"
run_cli check "$APP" --platform "$PLATFORM" --sdk-version 9.9.9 --strict --json
check_eq "与平台同版本 --strict 退出码 0" "$CODE" "0"
check_eq "同版本判定 up-to-date" "$(jq -r '.sdk.status' <<<"$OUT")" "up-to-date"
run_cli check "$APP" --platform "$PLATFORM" --sdk-version 0.9.0 --json
check_eq "低于 minimumVersion 判定 unsupported" "$(jq -r '.sdk.status' <<<"$OUT")" "unsupported"
run_cli check "$APP" --platform "$PLATFORM" --sdk-version 0.9.0 --strict
check_eq "低于最低支持版本 --strict 退出码 1" "$CODE" "1"
check_contains "低于最低支持版本说明最低版本" "$OUT" "低于平台最低支持版本 1.0.0"

mkdir -p "$APP/node_modules/mock-frontend-sdk"
printf '{"name":"mock-frontend-sdk","version":"8.0.0"}\n' > "$APP/node_modules/mock-frontend-sdk/package.json"
run_cli check "$APP" --platform "$PLATFORM" --json
check_eq "check 从 node_modules 读取已装版本" "$(jq -r '.installedSdkVersion' <<<"$OUT")" "8.0.0"
check_eq "node_modules 旧版本判定 outdated" "$(jq -r '.sdk.status' <<<"$OUT")" "outdated"

MISSAPP="$TMP_DIR/missing-sdk-app"
mkdir -p "$MISSAPP"
cp "$APP/mock.config.json" "$MISSAPP/mock.config.json"
run_cli check "$MISSAPP" --platform "$PLATFORM" --json
check_eq "未安装 SDK 判定 missing" "$(jq -r '.sdk.status' <<<"$OUT")" "missing"
check_eq "未安装 SDK 给出安装命令" "$(jq -r '.sdk.upgradeCommand' <<<"$OUT")" "npm i -D mock-frontend-sdk@9.9.9"

run_cli check "$APP" --offline --json
check_eq "离线 check 仍校验配置通过" "$CODE" "0"
check_eq "离线 check 不误报最新（unknown）" "$(jq -r '.sdk.status' <<<"$OUT")" "unknown"
check_contains "离线 check 说明跳过平台版本对比" "$(jq -r '.sdk.message' <<<"$OUT")" "跳过平台版本对比"

run_cli check "$APP" --platform "http://127.0.0.1:1" --json
check_eq "平台不可达 check 仍通过" "$CODE" "0"
check_eq "平台不可达不误报最新（unknown）" "$(jq -r '.sdk.status' <<<"$OUT")" "unknown"
check_contains "平台不可达说明未检查升级" "$(jq -r '.sdk.message' <<<"$OUT")" "未检查升级"

echo "== check 校验失败与项目提示 =="
CJSAPP="$TMP_DIR/cjs-app"
mkdir -p "$CJSAPP"
cp "$APP/mock.config.json" "$CJSAPP/mock.config.json"
printf '{"name":"demo","version":"1.0.0"}\n' > "$CJSAPP/package.json"
run_cli check "$CJSAPP" --offline --json
check_contains "package.json 无 type:module 提示改名 vite.config.mjs" "$(jq -r '.warnings | join(" ")' <<<"$OUT")" "vite.config.mjs"
printf '{"name":"demo","version":"1.0.0","type":"module"}\n' > "$CJSAPP/package.json"
run_cli check "$CJSAPP" --offline --json
check_eq "ESM 项目不再提示" "$(jq -r '.warnings | length' <<<"$OUT")" "0"

printf '{ not json' > "$CJSAPP/mock.config.json"
run_cli check "$CJSAPP" --offline
check_eq "非法 JSON 退出码 1" "$CODE" "1"
check_contains "非法 JSON 说明原因" "$ERR" "不是合法 JSON"

printf '{"enabled":true,"projectCode":"PAY","envCode":"dev","paths":["/**"]}' > "$CJSAPP/mock.config.json"
run_cli check "$CJSAPP" --offline
check_eq "根级通配配置退出码 1" "$CODE" "1"
check_contains "根级通配配置说明原因" "$ERR" "根级通配"

printf '{"enabled":true,"projectCode":"","envCode":"dev","paths":["/api/**"]}' > "$CJSAPP/mock.config.json"
run_cli check "$CJSAPP" --offline
check_eq "缺 projectCode 配置退出码 1" "$CODE" "1"
check_contains "缺 projectCode 配置说明原因" "$ERR" "projectCode 和 envCode"

EMPTYAPP="$TMP_DIR/empty-app"
mkdir -p "$EMPTYAPP"
run_cli check "$EMPTYAPP" --offline
check_eq "缺少配置文件退出码 1" "$CODE" "1"
check_contains "缺少配置文件提示先 init" "$ERR" "未找到"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
