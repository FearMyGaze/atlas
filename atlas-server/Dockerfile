FROM rust:1-alpine AS builder

RUN apk add --no-cache git ca-certificates build-base

WORKDIR /build

# Cache dependency compilation separately from application sources.
COPY Cargo.toml Cargo.lock ./
RUN mkdir -p src && echo 'fn main() {}' > src/main.rs && \
    cargo build --release --locked

COPY src ./src
RUN touch src/main.rs src/lib.rs && cargo build --release --locked

FROM alpine:3.21

RUN apk add --no-cache ca-certificates ffmpeg python3 py3-pip deno && \
    pip3 install --break-system-packages yt-dlp && \
    addgroup -S -g 1000 atlas && \
    adduser -S -D -H -u 1000 -G atlas atlas && \
    mkdir -p /app /data /tmp/.cache && \
    chown -R atlas:atlas /app /data /tmp/.cache

WORKDIR /app
COPY --from=builder --chown=atlas:atlas /build/target/release/atlas /app/server

ENV DATA_PATH=/data \
    TMP_PATH=/data/tmp \
    HOME=/tmp \
    XDG_CACHE_HOME=/tmp/.cache \
    TMPDIR=/tmp \
    PYTHONDONTWRITEBYTECODE=1

USER atlas

EXPOSE 8080

VOLUME ["/data"]

CMD ["./server"]
