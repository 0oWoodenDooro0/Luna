#!/usr/bin/env bash
# ==============================================================================
# Luna Cloud VM Deployment Script (scripts/deploy-vm.sh)
#
# Intended to be installed on the cloud VM (e.g. ~/deploy-luna.sh) and invoked
# by GitHub Actions over SSH (optionally pinned via authorized_keys command=).
# ==============================================================================

set -euo pipefail

export PATH="${PATH:-}:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

DEPLOY_DIR="${LUNA_DEPLOY_DIR:-$HOME/luna-bot}"
WAIT_SECONDS="${LUNA_DEPLOY_WAIT_SECONDS:-5}"
LOCK_FILE="${LUNA_DEPLOY_LOCK_FILE:-/tmp/luna-deploy.lock}"

if ! [[ "$WAIT_SECONDS" =~ ^[0-9]+$ ]]; then
  echo "[deploy] ERROR: LUNA_DEPLOY_WAIT_SECONDS must be a non-negative integer (got '$WAIT_SECONDS')." >&2
  exit 1
fi

if command -v flock >/dev/null 2>&1; then
  exec 9>"$LOCK_FILE"
  if ! flock -w 120 9; then
    echo "[deploy] ERROR: Timed out waiting for deployment lock ($LOCK_FILE)." >&2
    exit 1
  fi
fi

if [ ! -d "$DEPLOY_DIR" ]; then
  echo "[deploy] ERROR: Deployment directory not found: $DEPLOY_DIR" >&2
  exit 1
fi

cd "$DEPLOY_DIR"

echo "[deploy] Pulling latest images in $DEPLOY_DIR..."
docker compose pull

echo "[deploy] Recreating services..."
docker compose up -d --remove-orphans

if [ "$WAIT_SECONDS" -gt 0 ]; then
  echo "[deploy] Waiting ${WAIT_SECONDS}s for services to stabilize..."
  sleep "$WAIT_SECONDS"
fi

expected_services="$(docker compose config --services)"
if [ -z "$expected_services" ]; then
  echo "[deploy] ERROR: No services found in docker compose configuration." >&2
  exit 1
fi
running_services="$(docker compose ps --status running --services)"

missing=0
while IFS= read -r svc; do
  [ -z "$svc" ] && continue
  if ! printf '%s\n' "$running_services" | grep -Fxq "$svc"; then
    echo "[deploy] ERROR: Service '$svc' is not running!" >&2
    missing=1
  fi
done <<< "$expected_services"

if [ "$missing" -ne 0 ]; then
  echo "[deploy] Container status:" >&2
  docker compose ps -a >&2
  echo "[deploy] Recent logs:" >&2
  docker compose logs --tail=50 >&2
  exit 1
fi

echo "[deploy] Cleaning up dangling images..."
docker image prune -f

echo "[deploy] Deployment succeeded."
docker compose ps
