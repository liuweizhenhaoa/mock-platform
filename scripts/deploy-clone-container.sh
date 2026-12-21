#!/usr/bin/env bash
# Deploy / roll back the trade-mock-clone container from a persistent release directory.
#
# Two problems this rewrite closes:
#
#   1. Everything the container needed lived under /tmp (mock.jar + H2 data + the Linux JRE),
#      so one macOS cleanup wiped a live service. MOCK_CLONE_HOME (default
#      ~/data/mock-platform-clone) now holds jre/, data/, releases/, backups/ and a `current`
#      symlink; the container mounts the resolved paths read-only (jar, JRE) and the data
#      directory read-write.
#   2. The old flow ran `docker rm -f` *before* it knew whether the new jar could boot, so a
#      bad jar took 8081 down and the only way back was a manual rebuild. Now a candidate
#      container boots first on a snapshot of the real data, /api/ready + /api/health must pass,
#      and only then does the live container move aside. If the swapped-in container is unhealthy
#      the previous container is renamed back and restarted, and `current` points at the old
#      release again — the deploy fails, the service stays up.
#
# Container identity is preserved: same network (trade-e2e), same static IP, same image, same
# working directory /app, same command and environment, so the host forwarder on 127.0.0.1:8081
# and trade18080 keep working untouched.
#
# Usage:
#   scripts/deploy-clone-container.sh                 # release the built jar, gate, swap, health
#   scripts/deploy-clone-container.sh --restart       # same jar, new container (still gated)
#   scripts/deploy-clone-container.sh --rollback      # repoint current at the previous release
#   scripts/deploy-clone-container.sh --rollback ID   # repoint at a listed release id
#   scripts/deploy-clone-container.sh --releases      # list releases and which one is current
#   scripts/deploy-clone-container.sh --migrate-data  # one-time: copy the old /tmp data dir in
#   scripts/deploy-clone-container.sh --status        # mounts, container, health, releases
#
# Knobs (env): JAR, MOCK_CLONE_HOME, CONTAINER, NETWORK, CONTAINER_IP, IMAGE, HEALTH_URL,
#   HEALTH_TIMEOUT, CANDIDATE_PORT, KEEP_RELEASES, KEEP_PREV=1, ALLOW_TMP_PATHS=1.
#
# Exit codes: 0 deployed/healthy, 1 failed (and, after a swap, rolled back), 2 bad arguments.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

HOME_DIR="${MOCK_CLONE_HOME:-$HOME/data/mock-platform-clone}"
JRE_DIR="${MOCK_CLONE_HOME:-$HOME/data/mock-platform-clone}/jre"
DATA_DIR="${DATA_DIR:-$HOME_DIR/data}"
RELEASES_DIR="${RELEASES_DIR:-$HOME_DIR/releases}"
BACKUP_DIR="${BACKUP_DIR:-$HOME_DIR/backups}"
CURRENT_LINK="$HOME_DIR/current"
LEGACY_DATA_DIR="${LEGACY_DATA_DIR:-/tmp/mock-clone-data}"
LEGACY_JDK_DIR="${LEGACY_JDK_DIR:-/tmp/trade-jre/jdk-21.0.2}"

JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
CONTAINER="${CONTAINER:-trade-mock-clone}"
NETWORK="${NETWORK:-trade-e2e}"
CONTAINER_IP="${CONTAINER_IP:-192.168.148.3}"
IMAGE="${IMAGE:-python:3.12-slim}"
HEALTH_URL="${HEALTH_URL:-http://127.0.0.1:8081/api/health}"
READY_URL="${READY_URL:-http://127.0.0.1:8081/api/ready}"
HEALTH_TIMEOUT="${HEALTH_TIMEOUT:-120}"
KEEP_RELEASES="${KEEP_RELEASES:-5}"
JAVA_OPTS="${JAVA_OPTS:--Xms128m -Xmx512m}"

MODE="deploy"
ROLLBACK_TARGET=""
case "${1:-}" in
  "") MODE="deploy" ;;
  --restart) MODE="restart" ;;
  --releases) MODE="releases" ;;
  --status) MODE="status" ;;
  --migrate-data) MODE="migrate" ;;
  --rollback) MODE="rollback"; ROLLBACK_TARGET="${2:-}" ;;
  -h|--help) sed -n '1,40p' "${BASH_SOURCE[0]}"; exit 0 ;;
  *) printf '[deploy] unknown argument: %s (see --help)\n' "$1" >&2; exit 2 ;;
esac

log() { printf '[deploy] %s\n' "$*"; }
die() { printf '[deploy] FAIL: %s\n' "$*" >&2; exit 1; }

# --------------------------------------------------------------------------- helpers

require_tools() {
  for tool in docker curl; do
    command -v "$tool" >/dev/null 2>&1 || die "missing required tool: $tool"
  done
  docker info >/dev/null 2>&1 || die "docker daemon is not reachable"
}

# A path under /tmp is exactly the failure this script exists to remove.
assert_persistent() { # assert_persistent <label> <path>
  local label="$1" path="$2"
  case "$path" in
    /tmp/* | /private/tmp/* | /var/folders/*)
      if [ "${ALLOW_TMP_PATHS:-0}" = "1" ]; then
        log "WARN: $label lives under a volatile path ($path)"
      else
        die "$label points at a volatile path ($path); move it out of /tmp or set ALLOW_TMP_PATHS=1"
      fi ;;
  esac
}

free_port() {
  node -e '
    const net = require("net")
    const server = net.createServer()
    server.listen(0, "127.0.0.1", () => {
      const port = server.address().port
      server.close(() => process.stdout.write(String(port)))
    })
  ' 2>/dev/null || printf '18091'
}

container_exists() { docker inspect "$1" >/dev/null 2>&1; }
container_running() { [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null || echo false)" = "true" ]; }

wait_url() { # wait_url <url> <label> <tries>
  local url="$1" label="$2" tries="${3:-$HEALTH_TIMEOUT}" i=1
  while [ "$i" -le "$tries" ]; do
    if curl -fsS -m 2 "$url" >/dev/null 2>&1; then return 0; fi
    i=$((i + 1)); sleep 1
  done
  log "timeout waiting for $label ($url)"
  return 1
}

run_container() { # run_container <name> <jar> <data-dir> <publish "none"|PORT> <static-ip "">
  local name="$1" jar="$2" data="$3" publish="$4" ip="$5"
  local args=(run -d --name "$name" --network "$NETWORK" --restart no -w /app
    -v "$data:/app/data"
    -v "$jar:/app/mock.jar:ro"
    -v "$JDK_DIR:/opt/jdk:ro"
    -e MOCK_AUTH_ENABLED=false
    -e LANG=C.UTF-8)
  if [ -n "$ip" ]; then args+=(--ip "$ip"); fi
  if [ "$publish" != "none" ]; then args+=(-p "127.0.0.1:$publish:8081"); fi
  args+=("$IMAGE")
  docker "${args[@]}" \
    /opt/jdk/bin/java $JAVA_OPTS -jar /app/mock.jar \
    --server.port=8081 --server.address=0.0.0.0 >/dev/null
}

release_id() {
  local sha="nogit"
  sha="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo nogit)"
  printf '%s-%s' "$(date +%Y%m%d-%H%M%S)" "$sha"
}

list_releases() {
  [ -d "$RELEASES_DIR" ] || return 0
  find "$RELEASES_DIR" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sed 's|.*/||' | sort
}

current_release() {
  [ -L "$CURRENT_LINK" ] || { printf ''; return; }
  basename "$(readlink "$CURRENT_LINK")"
}

# --------------------------------------------------------------------------- modes

require_layout() {
  mkdir -p "$DATA_DIR" "$RELEASES_DIR" "$BACKUP_DIR" "$JRE_DIR"
  JDK_DIR="${JDK_DIR_OVERRIDE:-}"
  if [ -z "$JDK_DIR" ]; then
    JDK_DIR="$(find "$JRE_DIR" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort | tail -1)"
    [ -n "$JDK_DIR" ] || die "no JRE under $JRE_DIR (a Linux x64 JDK 21 is required; see docs/DEVELOPMENT.md)"
  fi
  [ -x "$JDK_DIR/bin/java" ] || die "$JDK_DIR/bin/java is not executable (is it a Linux x64 JDK?)"
  assert_persistent "MOCK_CLONE_HOME" "$HOME_DIR"
  assert_persistent "JDK_DIR" "$JDK_DIR"
  assert_persistent "DATA_DIR" "$DATA_DIR"
}

show_status() {
  require_layout
  printf 'home        %s\n' "$HOME_DIR"
  printf 'current     %s\n' "$(current_release)"
  printf 'data dir    %s (%s)\n' "$DATA_DIR" "$(ls "$DATA_DIR" 2>/dev/null | tr '\n' ' ')"
  printf 'jre         %s\n' "$JDK_DIR"
  printf 'container   %s\n' "$(docker inspect -f '{{.Name}} {{.State.Status}} started {{.State.StartedAt}}' "$CONTAINER" 2>/dev/null || echo absent)"
  printf 'mounts      %s\n' "$(docker inspect -f '{{range .Mounts}}{{.Source}}=>{{.Destination}} {{end}}' "$CONTAINER" 2>/dev/null || echo '-')"
  printf 'health      %s\n' "$(curl -fsS -m 3 "$HEALTH_URL" 2>/dev/null | head -c 200 || echo unreachable)"
  printf 'releases    %s\n' "$(list_releases | tr '\n' ' ')"
}

# One-time move off /tmp: the old layout kept the H2 directory, the deployed jar and the Linux
# JRE under /tmp, all of which a macOS cleanup deletes.
migrate_data() {
  mkdir -p "$DATA_DIR" "$RELEASES_DIR" "$BACKUP_DIR" "$JRE_DIR"
  if [ -f "$DATA_DIR/mockdb.mv.db" ]; then
    die "$DATA_DIR already has a database; refusing to overwrite"
  fi
  if [ ! -f "$LEGACY_DATA_DIR/mockdb.mv.db" ]; then
    die "no database to migrate at $LEGACY_DATA_DIR"
  fi
  log "stopping $CONTAINER so H2 closes before the copy"
  if container_running "$CONTAINER"; then
    docker stop -t 30 "$CONTAINER" >/dev/null
  fi
  cp -a "$LEGACY_DATA_DIR/." "$DATA_DIR/"
  rm -f "$DATA_DIR/mock.jar" "$DATA_DIR"/*.tmp 2>/dev/null || true
  log "copied the data directory to $DATA_DIR ($(ls "$DATA_DIR" | tr '\n' ' '))"
  if [ -z "$(find "$JRE_DIR" -mindepth 1 -maxdepth 1 -type d 2>/dev/null)" ]; then
    if [ -x "$LEGACY_JDK_DIR/bin/java" ]; then
      cp -a "$LEGACY_JDK_DIR" "$JRE_DIR/"
      log "copied the Linux JRE to $JRE_DIR/$(basename "$LEGACY_JDK_DIR")"
    else
      log "WARN: no JRE under $JRE_DIR and none at $LEGACY_JDK_DIR; unpack a Linux x64 JDK 21 there"
    fi
  fi
  if [ ! -L "$CURRENT_LINK" ]; then
    local id="$RELEASES_DIR/$(release_id)"
    if [ -f "$LEGACY_DATA_DIR/mock.jar" ]; then
      mkdir -p "$id"
      cp "$LEGACY_DATA_DIR/mock.jar" "$id/mock.jar"
      ln -sfn "$id" "$CURRENT_LINK"
      log "seeded release $(basename "$id") from the old deployed jar"
    else
      log "WARN: $LEGACY_DATA_DIR/mock.jar is missing; deploy without flags to build the first release"
    fi
  fi
  log "migration done; run: scripts/deploy-clone-container.sh --restart"
}

show_releases() {
  require_layout
  local cur; cur="$(current_release)"
  local found=0
  while IFS= read -r id; do
    [ -n "$id" ] || continue
    found=1
    local marker=" "
    [ "$id" = "$cur" ] && marker="*"
    printf '%s %s  (%s bytes)\n' "$marker" "$id" "$(wc -c < "$RELEASES_DIR/$id/mock.jar" 2>/dev/null | tr -d ' ')"
  done < <(list_releases)
  [ "$found" = 1 ] || log "no releases under $RELEASES_DIR yet"
}

pick_rollback_target() {
  local want="$1" cur; cur="$(current_release)"
  if [ -n "$want" ]; then
    [ -d "$RELEASES_DIR/$want" ] || die "no release $want (see --releases)"
    printf '%s' "$want"
    return
  fi
  [ -n "$cur" ] || die "nothing deployed yet; nothing to roll back to"
  local prev=""
  while IFS= read -r id; do
    [ -z "$id" ] && continue
    [ "$id" = "$cur" ] && break
    prev="$id"
  done < <(list_releases)
  [ -n "$prev" ] || die "only one release present ($cur); pass an explicit id"
  printf '%s' "$prev"
}

# --------------------------------------------------------------------------- deploy

PREV_NAME=""
CANDIDATE_NAME=""
SNAPSHOT_DIR=""
NEW_RELEASE=""
PREV_RELEASE=""

cleanup_stale() {
  # A leftover candidate holds no data and no name we need, so drop it. `-prev` is the fallback
  # from an interrupted run, so it is only removed once the new release has passed its gate.
  if container_exists "$CONTAINER-candidate"; then
    log "removing leftover $CONTAINER-candidate from an earlier interrupted run"
    docker rm -f "$CONTAINER-candidate" >/dev/null 2>&1 || true
  fi
  if container_exists "$CONTAINER-prev"; then
    log "found $CONTAINER-prev from an earlier interrupted run; it is replaced only after the candidate passes"
  fi
}

abort_keeping_service() { # abort_keeping_service <reason>
  if [ -n "$CANDIDATE_NAME" ]; then
    docker rm -f "$CANDIDATE_NAME" >/dev/null 2>&1 || true
    CANDIDATE_NAME=""
  fi
  # Whatever happens to the containers, `current` must not point at a release that failed.
  if [ -n "${NEW_RELEASE:-}" ]; then
    if [ -n "${PREV_RELEASE:-}" ] && [ -d "$RELEASES_DIR/$PREV_RELEASE" ]; then
      ln -sfn "$RELEASES_DIR/$PREV_RELEASE" "$CURRENT_LINK"
      log "current restored -> $PREV_RELEASE"
    else
      rm -f "$CURRENT_LINK"
      log "current unlinked (there was no previous release)"
    fi
    if [ "${KEEP_FAILED_RELEASE:-0}" != "1" ]; then
      rm -rf "$RELEASES_DIR/$NEW_RELEASE"
      log "removed the failed release $NEW_RELEASE"
      NEW_RELEASE=""
    fi
  fi
  if [ -n "$PREV_NAME" ] && container_exists "$PREV_NAME"; then
    log "ROLLBACK: removing the failed container and restoring $PREV_NAME"
    docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
    docker rename "$PREV_NAME" "$CONTAINER"
    docker start "$CONTAINER" >/dev/null
    PREV_NAME=""
    if wait_url "$HEALTH_URL" "restored service" "$HEALTH_TIMEOUT"; then
      log "rollback complete: the previous version is serving $HEALTH_URL again"
    else
      log "WARN: the old container is running but $HEALTH_URL did not answer"
    fi
  fi
  if [ -n "$SNAPSHOT_DIR" ]; then log "pre-deploy data snapshot kept at $SNAPSHOT_DIR"; fi
  die "$1"
}

deploy() {
  require_tools
  require_layout
  if [ -n "${RELEASE_JAR:-}" ]; then
    MODE="deploy"
    JAR="$RELEASE_JAR"
  fi
  local jar_source="$JAR" id=""
  if [ "$MODE" = "restart" ] || [ "$MODE" = "rollback" ]; then
    [ -L "$CURRENT_LINK" ] || die "no current release; run the deploy without flags first"
  else
    [ -f "$jar_source" ] || die "missing jar: $jar_source (run: mvn -DskipTests package)"
  fi
  cleanup_stale

  # 1. release the artifact, then atomically repoint `current`.
  if [ "$MODE" = "deploy" ]; then
    id="$(release_id)"
    mkdir -p "$RELEASES_DIR/$id"
    cp "$jar_source" "$RELEASES_DIR/$id/mock.jar.part"
    mv "$RELEASES_DIR/$id/mock.jar.part" "$RELEASES_DIR/$id/mock.jar"
    PREV_RELEASE="$(current_release)"
    ln -sfn "$RELEASES_DIR/$id" "$CURRENT_LINK"
    NEW_RELEASE="$(basename "$id")"
    log "released $(basename "$RELEASES_DIR/$id") ($(wc -c < "$RELEASES_DIR/$id/mock.jar" | tr -d ' ') bytes)"
  elif [ "$MODE" = "rollback" ]; then
    local target; target="$(pick_rollback_target "$ROLLBACK_TARGET")"
    PREV_RELEASE="$(current_release)"
    ln -sfn "$RELEASES_DIR/$target" "$CURRENT_LINK"
    log "current -> $target (was ${PREV_RELEASE:-none})"
  else
    PREV_RELEASE="$(current_release)"
  fi
  local release_dir
  release_dir="$(readlink "$CURRENT_LINK")"
  [ -f "$release_dir/mock.jar" ] || die "$release_dir/mock.jar is missing"

  # 2. snapshot the live database: it doubles as the pre-deploy backup and as what the
  #    candidate boots against, so an unproven jar never touches the real data directory.
  local snapshot="$BACKUP_DIR/pre-$(date +%Y%m%d-%H%M%S)-$(basename "$release_dir")"
  if [ -f "$DATA_DIR/mockdb.mv.db" ]; then
    mkdir -p "$snapshot"
    cp -a "$DATA_DIR/." "$snapshot/"
    log "data snapshot -> $snapshot ($(ls "$snapshot" | tr '\n' ' '))"
  else
    mkdir -p "$snapshot"
    log "WARN: no database in $DATA_DIR yet; the candidate boots an empty one"
  fi
  SNAPSHOT_DIR="$snapshot"

  # 3. candidate on a throwaway loopback port, snapshot data, same image/JRE/command.
  CANDIDATE_NAME="$CONTAINER-candidate"
  local cport; cport="${CANDIDATE_PORT:-$(free_port)}"
  log "starting candidate $CANDIDATE_NAME on 127.0.0.1:$cport"
  run_container "$CANDIDATE_NAME" "$release_dir/mock.jar" "$snapshot" "$cport" ""
  if ! wait_url "http://127.0.0.1:$cport/api/ready" "candidate /api/ready" "$HEALTH_TIMEOUT"; then
    docker logs --tail 60 "$CANDIDATE_NAME" >&2 2>&1 || true
    abort_keeping_service "candidate never became ready; the live service was not touched"
  fi
  if ! curl -fsS -m 5 "http://127.0.0.1:$cport/api/projects" >/dev/null 2>&1; then
    abort_keeping_service "candidate is ready but /api/projects failed; the live service was not touched"
  fi
  log "candidate healthy"

  # 4. swap. The candidate is removed first so only one JVM holds the H2 files, then the live
  #    container is stopped (clean H2 shutdown), renamed aside, and the new one takes its place.
  docker rm -f "$CANDIDATE_NAME" >/dev/null 2>&1 || true
  CANDIDATE_NAME=""
  if container_exists "$CONTAINER"; then
    if container_exists "$CONTAINER-prev"; then
      log "replacing $CONTAINER-prev left by an interrupted run"
      docker rm -f "$CONTAINER-prev" >/dev/null 2>&1 || true
    fi
    docker stop -t 30 "$CONTAINER" >/dev/null
    docker rename "$CONTAINER" "$CONTAINER-prev"
    PREV_NAME="$CONTAINER-prev"
    log "moved the running container aside as $CONTAINER-prev"
  fi
  log "starting $CONTAINER from $(basename "$release_dir")"
  if ! run_container "$CONTAINER" "$release_dir/mock.jar" "$DATA_DIR" "none" "$CONTAINER_IP"; then
    abort_keeping_service "docker refused to start the new container"
  fi
  if ! wait_url "$HEALTH_URL" "swapped service ($HEALTH_URL)" "$HEALTH_TIMEOUT"; then
    docker logs --tail 80 "$CONTAINER" >&2 2>&1 || true
    abort_keeping_service "new container failed its health check; rolled back to ${PREV_RELEASE:-previous}"
  fi
  wait_url "$READY_URL" "swapped service /api/ready" 30 || log "WARN: /api/ready did not answer"

  # 5. success: retire the old container and prune old releases.
  if [ "${KEEP_PREV:-0}" = "1" ]; then
    log "KEEP_PREV=1: leaving $CONTAINER-prev stopped for inspection"
  elif [ -n "$PREV_NAME" ] && container_exists "$PREV_NAME"; then
    docker rm -f "$PREV_NAME" >/dev/null 2>&1 || true
    PREV_NAME=""
  fi
  NEW_RELEASE=""
  prune_releases
  log "deployed $(basename "$release_dir"); $HEALTH_URL is healthy"
}

prune_releases() {
  case "${KEEP_RELEASES:-0}" in '' | *[!0-9]* | 0) return 0 ;; esac
  local cur; cur="$(current_release)"
  local ids=() id i n
  while IFS= read -r id; do [ -n "$id" ] && ids+=("$id"); done < <(list_releases)
  n=${#ids[@]}
  if [ "$n" -gt "$KEEP_RELEASES" ]; then
    for (( i = 0; i < n - KEEP_RELEASES; i++ )); do
      [ "${ids[$i]}" = "$cur" ] && continue
      rm -rf "$RELEASES_DIR/${ids[$i]}"
      log "pruned old release ${ids[$i]}"
    done
  fi
  # Pre-deploy snapshots cost ~18 MB each; the last three are enough to restore by hand.
  local snaps=() s
  while IFS= read -r s; do [ -n "$s" ] && snaps+=("$s"); done < <(
    find "$BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -name 'pre-*' 2>/dev/null | sort)
  n=${#snaps[@]}
  for (( i = 0; i < n - 3; i++ )); do
    rm -rf "${snaps[$i]}"
    log "pruned old data snapshot $(basename "${snaps[$i]}")"
  done
}

case "$MODE" in
  status) require_tools; show_status ;;
  releases) require_tools; show_releases ;;
  migrate) require_tools; migrate_data ;;
  *) deploy ;;
esac
