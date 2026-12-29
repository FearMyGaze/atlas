FROM alpine:3.21 AS downloader

ARG POCKETBASE_VERSION=0.22.57
ARG TARGETOS=linux
ARG TARGETARCH=amd64
ARG TARGETVARIANT

RUN apk add --no-cache ca-certificates wget unzip

WORKDIR /download

# Download the official PocketBase release and verify its published checksum.
# The muchobien Docker image does not publish 0.22.x tags after 0.22.32, which
# lacks security fixes backported in 0.22.48/0.22.57.
RUN set -eux; \
    arch="${TARGETARCH}${TARGETVARIANT}"; \
    asset="pocketbase_${POCKETBASE_VERSION}_${TARGETOS}_${arch}.zip"; \
    base="https://github.com/pocketbase/pocketbase/releases/download/v${POCKETBASE_VERSION}"; \
    wget -q "${base}/checksums.txt" -O checksums.txt; \
    wget -q "${base}/${asset}" -O "${asset}"; \
    awk -v archive="${asset}" '$2 == archive' checksums.txt > checksum.txt; \
    grep -q . checksum.txt; \
    sha256sum -c checksum.txt; \
    unzip -q "${asset}" pocketbase -d /download; \
    chmod +x /download/pocketbase

FROM alpine:3.21

RUN apk add --no-cache ca-certificates tzdata su-exec && \
    addgroup -S -g 1000 pocketbase && \
    adduser -S -D -H -u 1000 -G pocketbase pocketbase && \
    mkdir -p /pb_data /pb_public /pb_hooks /pb_migrations && \
    chown -R pocketbase:pocketbase /pb_data /pb_public /pb_hooks /pb_migrations

COPY --from=downloader /download/pocketbase /usr/local/bin/pocketbase
COPY --chown=pocketbase:pocketbase entrypoint.sh /usr/local/bin/entrypoint.sh
RUN chmod +x /usr/local/bin/entrypoint.sh

WORKDIR /pb_data
# The entrypoint normally starts as root only to repair ownership of a
# pre-existing /pb_data volume, then immediately re-execs itself as the
# non-root `pocketbase` user via su-exec. The running server is non-root.
# When running outside Compose as root, grant only CHOWN, SETUID, and SETGID
# (see docker-compose.yml) so the entrypoint can repair ownership and drop
# privileges; alternatively start the container directly as uid 1000 on a
# fresh writable volume.

EXPOSE 8090
VOLUME ["/pb_data"]

ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
