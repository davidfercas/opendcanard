# syntax=docker/dockerfile:1

# ---------------------------------------------------------------------------
# OpenCanard server image
#
#   docker build -t opencanard .
#   docker run -d --name opencanard -p 8815:8815 -p 8084:8084 \
#       -v opencanard-data:/opt/opencanard/data \
#       -v opencanard-metadata:/opt/opencanard/metadata \
#       opencanard
# ---------------------------------------------------------------------------

# ---- Build stage: compile and assemble the server distribution ------------
FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /build

COPY . .

# The Maven cache is kept between builds (needs BuildKit, the default in current Docker)
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -DskipTests -pl opencanard-server -am package

RUN apt-get update \
    && apt-get install -y --no-install-recommends unzip \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir /dist \
    && unzip -q opencanard-server/target/opencanard.zip -d /dist


# ---- Runtime stage ---------------------------------------------------------
# A glibc-based image is required: DuckDB and Arrow ship native libraries
# that do not work on Alpine (musl).
FROM eclipse-temurin:25-jre

# curl: the HEALTHCHECK below speaks HTTPS when tls.enabled=true
# upgrade: security fixes published after the base image was built (the Trivy scan in CI checks this)
RUN apt-get update \
    && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && rm -f /usr/bin/pebble

# pebble (removed above) is the Ubuntu base image's service manager. OpenCanard does not use it (start.sh is the
# entrypoint), and its bundled Go runtime carries HIGH advisories that the base image has not fixed yet.

RUN groupadd --system --gid 10001 opencanard \
    && useradd --system --uid 10001 --gid opencanard \
               --home-dir /opt/opencanard --shell /usr/sbin/nologin opencanard

COPY --from=build /dist/opencanard /opt/opencanard

RUN mkdir -p /opt/opencanard/data /opt/opencanard/metadata /opt/opencanard/logs \
    && chmod +x /opt/opencanard/bin/start.sh \
    && chown -R opencanard:opencanard /opt/opencanard

# DuckDB stores its extensions (the "arrow" extension is downloaded on first
# start) under $HOME/.duckdb
ENV HOME=/opt/opencanard \
    OPENCANARD_XMS=512m \
    OPENCANARD_XMX=2g

WORKDIR /opt/opencanard
USER opencanard

# 8815: Arrow Flight (gRPC)   8084: REST API
EXPOSE 8815 8084

VOLUME ["/opt/opencanard/data", "/opt/opencanard/metadata", "/opt/opencanard/logs"]

# Uses the default REST port; adjust it if you change opencanard.rest.port. HTTPS first (tls.enabled=true; the
# certificate is not checked, this only asks the local server whether it is up), then plain HTTP.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsk -o /dev/null https://127.0.0.1:8084/health || curl -fs -o /dev/null http://127.0.0.1:8084/health

# start.sh ends with "exec java", so the JVM is PID 1 and receives SIGTERM from "docker stop"
ENTRYPOINT ["/opt/opencanard/bin/start.sh"]
