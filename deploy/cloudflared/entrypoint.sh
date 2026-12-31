#!/bin/sh
set -eu

if [ -z "${TUNNEL_TOKEN:-}" ]; then
  echo "cloudflared disabled: CLOUDFLARE_TUNNEL_TOKEN is not set" >&2
  exit 0
fi

exec /usr/local/bin/cloudflared tunnel --no-autoupdate run
