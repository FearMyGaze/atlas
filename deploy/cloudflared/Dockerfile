# Small wrapper around the official cloudflared binary so the base Compose
# stack can run a tunnel connector automatically when CLOUDFLARE_TUNNEL_TOKEN
# is set, and exit cleanly without restart-looping when it is not.
FROM cloudflare/cloudflared:latest AS cloudflared

FROM alpine:3.21

RUN apk add --no-cache ca-certificates && \
    addgroup -S -g 10001 cloudflared && \
    adduser -S -D -H -u 10001 -G cloudflared cloudflared

COPY --from=cloudflared /usr/local/bin/cloudflared /usr/local/bin/cloudflared
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

USER cloudflared
ENTRYPOINT ["/entrypoint.sh"]
