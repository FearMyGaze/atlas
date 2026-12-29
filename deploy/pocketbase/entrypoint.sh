#!/usr/bin/env sh
set -eu

# Lightweight PocketBase entrypoint modeled after muchobien/pocketbase-docker:
# repair volume ownership if started as root, drop privileges, create/update
# the admin from PB_ADMIN_* when configured, then serve.
if [ "$(id -u)" = "0" ]; then
    mkdir -p /pb_data /pb_public /pb_hooks /pb_migrations
    chown -R pocketbase:pocketbase /pb_data /pb_public /pb_hooks /pb_migrations
    exec su-exec pocketbase /usr/local/bin/entrypoint.sh "$@"
fi

PB_HOST="${PB_HOST:-0.0.0.0}"
PB_PORT="${PB_PORT:-8090}"

create_superuser() {
    if [ -n "${PB_ADMIN_EMAIL:-}" ] && [ -n "${PB_ADMIN_PASSWORD:-}" ]; then
        encryption_env=""
        while [ "$#" -gt 0 ]; do
            case "$1" in
                --encryptionEnv)
                    encryption_env="${2:-}"
                    if [ "$#" -gt 1 ]; then
                        shift
                    fi
                    ;;
                --encryptionEnv=*)
                    encryption_env="${1#*=}"
                    ;;
            esac
            shift
        done
        set --
        if [ -n "$encryption_env" ]; then
            set -- --encryptionEnv "$encryption_env"
        fi
        if ! /usr/local/bin/pocketbase admin update \
            "$PB_ADMIN_EMAIL" "$PB_ADMIN_PASSWORD" \
            --dir=/pb_data "$@" >/dev/null 2>&1; then
            /usr/local/bin/pocketbase admin create \
                "$PB_ADMIN_EMAIL" "$PB_ADMIN_PASSWORD" \
                --dir=/pb_data "$@"
        fi
    fi
}

serve() {
    if [ -n "${PB_ENCRYPT_KEY:-}" ]; then
        set -- --encryptionEnv=PB_ENCRYPT_KEY "$@"
    fi
    create_superuser "$@"
    exec /usr/local/bin/pocketbase serve \
        --http="${PB_HOST}:${PB_PORT}" \
        --dir=/pb_data \
        --publicDir=/pb_public \
        --hooksDir=/pb_hooks \
        "$@"
}

if [ "$#" -eq 0 ]; then
    serve
fi

case "$1" in
    --help | -h | --version | -v)
        exec /usr/local/bin/pocketbase "$@"
        ;;
esac

if [ "${1#-}" != "$1" ]; then
    serve "$@"
fi

exec /usr/local/bin/pocketbase "$@"
