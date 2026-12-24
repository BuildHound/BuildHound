# syntax=docker/dockerfile:1
# OCI image for buildhound-server. Build from the REPOSITORY ROOT (the build needs buildhound-commons):
#
#   docker build -f buildhound-server/Dockerfile -t buildhound-server .
#
# Best practices applied (docs/architecture.md §OCI): multi-stage build, JRE-only runtime,
# non-root user, OCI annotations, no secrets in layers. Base images are **digest-pinned** (plan 042):
# the tag stays for humans, the @sha256 makes the base immutable. Refresh the digest (and re-scan) when
# bumping — resolve with `docker buildx imagetools inspect eclipse-temurin:<tag>` for all three:
# 25-jdk-jammy, 21-jdk-jammy and 25-jre-jammy. Dependabot does not watch this file.

FROM eclipse-temurin:25-jdk-jammy@sha256:511b1bc3d37a73f53a66a5bb38f15ec4564214eb4db3ecc3dad364352e7429e5 AS build

# The Gradle daemon JVM (gradle/gradle-daemon-jvm.properties, toolchainVersion=21) — digest-pinned
# and copied, never downloaded. See the note above the priming RUN.
COPY --from=eclipse-temurin:21-jdk-jammy@sha256:22f88be5b263ffcbe2e2d70eeea13478a6010736146194f0bfb7f68d91d5bbf1 /opt/java/openjdk /opt/java/jdk21
WORKDIR /workspace

# Copy the wrapper and build configuration first so dependency resolution layers cache
# independently of source changes.
COPY gradlew gradlew.bat settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/ gradle/
COPY buildhound-build-logic/ buildhound-build-logic/
COPY buildhound-commons/build.gradle.kts buildhound-commons/
COPY buildhound-server/build.gradle.kts buildhound-server/
COPY buildhound-report/build.gradle.kts buildhound-report/
# -Pbuildhound.toolchain=25: the server targets release 25 (plan 111), so the LTS JDK that is the
# build base can compile it. The repo default, JDK 26, has no Adoptium support after Sep 2026.
#
# TWO Java installations are needed here, and missing the second one broke CI once:
#   * the JDK 25 build base   -> satisfies the module's `jvmToolchain`
#   * a JDK 21 at /opt/java/jdk21 -> satisfies gradle/gradle-daemon-jvm.properties, which pins the
#     Gradle DAEMON JVM at 21 repo-wide. Without it Gradle fetches a JDK from an api.foojay.io
#     redirect that carries no checksum, and that JDK would compile the shipped artifact.
#
# auto-download=false is the guard that keeps it that way: if either installation ever stops
# matching, the build fails loudly instead of silently reaching for foojay. Note this failure
# hides behind the BuildKit cache mount — a warm cache serves a previously-provisioned JDK, so
# a green rebuild proves nothing. The mount therefore has its own id, so no JDK provisioned before
# this guard existed can be reused; give it a new id if auto-download is ever switched on again.
# The BuildKit cache mount keeps the Gradle user home (dependency downloads, wrapper
# dist) across builds even when these layers invalidate; requires BuildKit/buildx.
RUN --mount=type=cache,id=gradle-no-jdk-download,target=/root/.gradle,sharing=locked \
    ./gradlew --no-daemon -Pbuildhound.toolchain=25 -Dorg.gradle.java.installations.auto-download=false \
        -Dorg.gradle.java.installations.paths=/opt/java/jdk21 \
        :buildhound-server:dependencies --quiet > /dev/null || true

COPY buildhound-commons/ buildhound-commons/
COPY buildhound-server/ buildhound-server/
# The server bundles buildhound-report's timeline.js (served at /timeline.js) and the OpenAPI spec
# (served at /openapi.yaml, copied into resources from docs/api by processResources) — so their SOURCE,
# not just the build script, must be in the context or the runtime resources are missing and
# DashboardAssets/DocsAssets fail to initialize (only surfaces when the dashboard/docs are loaded, not
# by the /health smoke test).
COPY buildhound-report/ buildhound-report/
COPY docs/api/openapi.yaml docs/api/openapi.yaml
RUN --mount=type=cache,id=gradle-no-jdk-download,target=/root/.gradle,sharing=locked \
    ./gradlew --no-daemon -Pbuildhound.toolchain=25 -Dorg.gradle.java.installations.auto-download=false \
        -Dorg.gradle.java.installations.paths=/opt/java/jdk21 \
        :buildhound-server:installDist

FROM eclipse-temurin:25-jre-jammy@sha256:61902da0fe68cdaaf5f17c467b2caefad3fe5c82c8de7bc5a994b6d3cb32c9d0

LABEL org.opencontainers.image.title="buildhound-server" \
      org.opencontainers.image.description="BuildHound ingestion service" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.url="https://buildhound.dev" \
      org.opencontainers.image.source="https://github.com/BuildHound/BuildHound"

RUN groupadd --system --gid 10001 buildhound \
    && useradd --system --uid 10001 --gid buildhound --home-dir /nonexistent --shell /usr/sbin/nologin buildhound

COPY --from=build /workspace/buildhound-server/build/install/buildhound-server /app

USER 10001:10001
EXPOSE 8080
ENV BUILDHOUND_PORT=8080

ENTRYPOINT ["/app/bin/buildhound-server"]
