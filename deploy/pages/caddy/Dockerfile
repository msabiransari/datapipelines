# DP Pages Host-allowlisting TLS edge fixture (#1353, deployment.md).
# Pinned by OCI manifest-index digest; verified by scripts/verify-image-pins.sh and scanned by scripts/container-scan.sh.
FROM caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0

RUN apk upgrade --no-cache && \
    addgroup -S -g 10001 datapipelines && \
    adduser -S -u 10001 -G datapipelines datapipelines && \
    mkdir -p /config/caddy /data/caddy /etc/caddy && \
    chown -R datapipelines:datapipelines /config/caddy /data/caddy

COPY --chown=root:root Caddyfile /etc/caddy/Caddyfile

USER datapipelines

HEALTHCHECK --interval=10s --timeout=3s --start-period=5s --retries=3 \
  CMD wget -qO- http://127.0.0.1:2019/config/ >/dev/null 2>&1 || exit 1

EXPOSE 8443
ENTRYPOINT ["caddy"]
CMD ["run", "--config", "/etc/caddy/Caddyfile", "--adapter", "caddyfile"]
