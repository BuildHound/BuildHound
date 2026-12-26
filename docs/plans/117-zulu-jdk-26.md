# 117 — Build with Azul Zulu instead of Eclipse Temurin

## 1. Source

Owner request. CI on `main` (c4e9781) failed because `actions/setup-java` could not resolve Temurin
26: Adoptium's API answered 403 during an outage. Temurin 26 support was also scheduled to end in
September 2026 (plan 111), so the pin points at a line that is no longer maintained.

## 2. Scope

In scope:

- `distribution: temurin` becomes `zulu` in this repository's own CI: the `setup-build` composite
  action, `ci.yml`'s composite-action job, `nightly-benchmark.yml`, and both jobs of
  `publish-gradle-plugin.yml` (together, because the publish job compares its publication digest
  with the validation job's).
- The JDK 26 toolchain vendor in `Conventions.kt` becomes `AZUL`. Without it, Gradle would reject the
  installed Zulu JDK and ask foojay for an Adoptium one.
- A decision-log row in `docs/architecture.md`.

Out of scope:

- The server image. Its `eclipse-temurin` 25 and 21 bases come from Docker Hub by digest, do not use
  Adoptium's API, and build with `-Pbuildhound.toolchain=25`, which bypasses the vendor pin.
- The consumer examples in `buildhound-ci-assets`. They install JDK 21, which consumers choose.
- Leaving JDK 26 for an LTS toolchain. That is a separate decision.
- Historical documents that mention Temurin.

## 3. Design

Zulu 26 is available for every CI platform (Linux x64, macOS aarch64, Windows x64), and `setup-java`
supports it. One `setup-java` step installs both JDKs from one distribution, so JDK 21, which runs
Gradle 8.14 and the test JVMs, also becomes Zulu. Version lists keep their order because the last
entry becomes `JAVA_HOME`. Bytecode and API levels do not change.

The vendor stays pinned rather than removed so that contributors and CI compile with the same JDK
build. `buildhound.toolchain` overrides still accept any vendor.

## 4. Test strategy

- `actionlint`; a local compile with toolchain auto-download disabled, which proves the pin matches an
  installed Zulu 26.
- Full PR CI on Linux, macOS, Windows and the Gradle 8.14 floor. Test tasks may be restored from the
  build cache despite the vendor change, so the logs are checked for execution. If they were restored,
  one temporary `--rerun` commit supplies an uncached run and is dropped afterwards.

## 5. Risks

- PR CI does not run the publish or nightly workflows. Both use the same distribution and version as
  jobs that it does run.
- Contributors without Zulu 26 download it once through foojay.
- Availability now depends on Azul's API instead of Adoptium's. This moves the dependency; it does not
  remove it.

## 6. Exit criteria

- Every CI job that sets up Java passes on Zulu, with no Adoptium download in the logs.
- Unit and functional tests are shown to have executed, not only been restored, on Zulu.
