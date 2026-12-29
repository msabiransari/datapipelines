# DP Pages operator and WAL custodian image (#1350, deployment.md §3).
# Single-stage Alpine JRE 21 image shipping PostgreSQL 16 native client tools
# (`psql`, `pg_basebackup`, `pg_receivewal`, `pg_verifybackup`), `dp-pages-store`, and `dp-pages-permit-helper`.
FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

RUN apk upgrade --no-cache && \
    apk add --no-cache \
      postgresql16-client \
      ca-certificates \
      flock \
      bash && \
    apk add --no-cache --virtual .user-setup shadow && \
    delgroup ping && \
    groupadd --system --gid 999 datapipelines && \
    useradd --system --uid 999 --gid datapipelines datapipelines && \
    apk del --no-network .user-setup

COPY --chown=root:root modules/pages-store/build/install/dp-pages-store /opt/dp-pages-store
RUN chmod 0755 /opt/dp-pages-store/bin/dp-pages-store /opt/dp-pages-store/bin/dp-pages-permit-helper

ENV PATH="/opt/dp-pages-store/bin:/usr/libexec/postgresql16:${PATH}"

USER datapipelines

ENTRYPOINT ["/opt/dp-pages-store/bin/dp-pages-store"]
