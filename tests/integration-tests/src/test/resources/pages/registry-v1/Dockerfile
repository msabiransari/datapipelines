# Test only (#1349 A1): the compatible serving image with a strict format-1 registry decoder. Never published.
# The decoder jar goes on the loader path the image already has, ahead of the application's own classes; the entry
# point, the design inventory, the witness floors and every other layer are the compatible image's.
#   docker build --build-arg COMPATIBLE_IMAGE=<image> -t <tag> tests/integration-tests/src/test/resources/pages/registry-v1
ARG COMPATIBLE_IMAGE
FROM ${COMPATIBLE_IMAGE} AS compatible

FROM eclipse-temurin:21-jdk AS decoder
WORKDIR /build
COPY --from=compatible /app/datapipelines.jar app.jar
COPY decoder/RegistryCodec.java src/co/datapipelines/pages/witness/RegistryCodec.java
RUN jar xf app.jar BOOT-INF/lib && \
    javac -proc:none -cp 'BOOT-INF/lib/*' -d classes src/co/datapipelines/pages/witness/RegistryCodec.java && \
    jar cf registry-v1.jar -C classes .

FROM compatible
COPY --from=decoder --chown=0:0 --chmod=0444 /build/registry-v1.jar /app/lib/registry-v1.jar
