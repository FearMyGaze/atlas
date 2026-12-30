#!/bin/sh
# Resolve Atlas storage host paths and run Docker Compose.
#
# Paths are configured in .env:
#   DATA_HOST_PATH      app /data (encrypted user files)
#   PB_DATA_HOST_PATH   PocketBase /pb_data (database/metadata)
#   TMP_HOST_PATH       app /tmp (temporary downloads/transcodes)
#
# If a configured /Volumes/... external disk is not mounted, fall back to the
# corresponding local directory in this repository (./data, ./pb_data, ./tmp).
# A mounted disk is used even when its target folder is empty.

set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
ENV_FILE="${ATLAS_ENV_FILE:-$ROOT/.env}"

read_env_value() {
  key="$1"
  # Shell environment overrides .env, matching Docker Compose precedence.
  eval "current=\${$key:-}"
  if [ -n "$current" ]; then
    printf '%s' "$current"
    return 0
  fi
  if [ -f "$ENV_FILE" ]; then
    line=$(grep -E "^[[:space:]]*${key}=" "$ENV_FILE" | tail -n 1 || true)
    if [ -n "$line" ]; then
      value=${line#*=}
      value=$(printf '%s' "$value" | tr -d '\r')
      case "$value" in
        \"*\") value=${value#\"}; value=${value%\"} ;;
        \'*\') value=${value#\'}; value=${value%\'} ;;
      esac
      printf '%s' "$value"
      return 0
    fi
  fi
  return 0
}

is_external_volume_mounted() {
  path="$1"
  case "$path" in
    /Volumes/*)
      rest=${path#/Volumes/}
      first=${rest%%/*}
      mountpoint="/Volumes/$first"
      [ -n "$first" ] && mount | grep -F " on $mountpoint " >/dev/null 2>&1
      ;;
    *)
      return 0
      ;;
  esac
}

resolve_storage() {
  key="$1"
  default_rel="$2"
  label="$3"
  raw=$(read_env_value "$key")
  if [ -z "$raw" ]; then
    raw="./$default_rel"
  fi
  fallback="$ROOT/$default_rel"
  case "$raw" in
    /*)
      if ! is_external_volume_mounted "$raw"; then
        printf 'atlas: %s %s is not mounted; using local fallback %s\n' "$label" "$raw" "$fallback" >&2
        mkdir -p "$fallback"
        RESOLVED_PATH="$fallback"
        return 0
      fi
      if [ -e "$raw" ] && [ ! -d "$raw" ]; then
        printf 'atlas: %s %s is not a directory; using local fallback %s\n' "$label" "$raw" "$fallback" >&2
        mkdir -p "$fallback"
        RESOLVED_PATH="$fallback"
        return 0
      fi
      if [ ! -d "$raw" ]; then
        parent=$(dirname -- "$raw")
        if [ ! -d "$parent" ]; then
          printf 'atlas: %s parent %s is not available; using local fallback %s\n' "$label" "$parent" "$fallback" >&2
          mkdir -p "$fallback"
          RESOLVED_PATH="$fallback"
          return 0
        fi
        mkdir -p "$raw"
      fi
      RESOLVED_PATH="$raw"
      ;;
    *)
      rel=${raw#./}
      abs="$ROOT/$rel"
      mkdir -p "$abs"
      RESOLVED_PATH="$abs"
      ;;
  esac
}

resolve_storage DATA_HOST_PATH data "data path"
DATA_PATH="$RESOLVED_PATH"
resolve_storage PB_DATA_HOST_PATH pb_data "PocketBase data path"
PB_PATH="$RESOLVED_PATH"
resolve_storage TMP_HOST_PATH tmp "temp path"
TMP_PATH="$RESOLVED_PATH"

export DATA_HOST_PATH="$DATA_PATH"
export PB_DATA_HOST_PATH="$PB_PATH"
export TMP_HOST_PATH="$TMP_PATH"

MODE=compose
REMOTE=0
TAILSCALE=0
CLOUDFLARE=0
CLOUDFLARE_QUICK=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --status) MODE=status; shift ;;
    --remote) REMOTE=1; shift ;;
    --tailscale) TAILSCALE=1; shift ;;
    --cloudflare) CLOUDFLARE=1; shift ;;
    --cloudflare-quick) CLOUDFLARE_QUICK=1; shift ;;
    --) shift; break ;;
    *) break ;;
  esac
done

if [ $((REMOTE + TAILSCALE + CLOUDFLARE + CLOUDFLARE_QUICK)) -gt 1 ]; then
  printf 'atlas: choose only one of --remote, --tailscale, --cloudflare, or --cloudflare-quick\n' >&2
  exit 2
fi

if [ "$MODE" = "status" ]; then
  printf 'DATA_HOST_PATH=%s\n' "$DATA_HOST_PATH"
  printf 'PB_DATA_HOST_PATH=%s\n' "$PB_DATA_HOST_PATH"
  printf 'TMP_HOST_PATH=%s\n' "$TMP_HOST_PATH"
  exit 0
fi

if [ "$REMOTE" = "1" ]; then
  exec docker compose --project-directory "$ROOT" --env-file "$ENV_FILE" \
    -f "$ROOT/deploy/docker-compose.yml" \
    -f "$ROOT/deploy/docker-compose.remote.yml" "$@"
elif [ "$TAILSCALE" = "1" ]; then
  exec docker compose --project-directory "$ROOT" --env-file "$ENV_FILE" \
    -f "$ROOT/deploy/docker-compose.yml" \
    -f "$ROOT/deploy/docker-compose.tailscale.yml" "$@"
elif [ "$CLOUDFLARE" = "1" ]; then
  exec docker compose --project-directory "$ROOT" --env-file "$ENV_FILE" \
    -f "$ROOT/deploy/docker-compose.yml" \
    -f "$ROOT/deploy/docker-compose.cloudflare.yml" "$@"
elif [ "$CLOUDFLARE_QUICK" = "1" ]; then
  exec docker compose --project-directory "$ROOT" --env-file "$ENV_FILE" \
    -f "$ROOT/deploy/docker-compose.yml" \
    -f "$ROOT/deploy/docker-compose.cloudflare-quick.yml" "$@"
else
  exec docker compose --project-directory "$ROOT" --env-file "$ENV_FILE" \
    -f "$ROOT/deploy/docker-compose.yml" "$@"
fi
