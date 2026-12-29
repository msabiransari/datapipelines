# DP Pages operator and WAL custodian image (#1350, deployment.md §3).
# Single-stage Ubuntu 24.04 Noble LTS JRE 21 image shipping PostgreSQL 16 native client tools
# (`psql`, `pg_basebackup`, `pg_receivewal`, `pg_verifybackup`), `dp-pages-store`, and `dp-pages-permit-helper`.
FROM eclipse-temurin:21-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7

RUN groupadd --system --gid 999 datapipelines && useradd --system --uid 999 --gid datapipelines datapipelines

RUN apt-get update && \
    apt-get install -y --no-install-recommends \
      postgresql-client-16 \
      ca-certificates \
      util-linux \
      bash && \
    rm -rf /var/lib/apt/lists/*

COPY --chown=root:root modules/pages-store/build/install/dp-pages-store /opt/dp-pages-store
RUN chmod 0755 /opt/dp-pages-store/bin/dp-pages-store /opt/dp-pages-store/bin/dp-pages-permit-helper

ENV PATH="/opt/dp-pages-store/bin:/usr/lib/postgresql/16/bin:${PATH}"

USER datapipelines

ENTRYPOINT ["/opt/dp-pages-store/bin/dp-pages-store"]
