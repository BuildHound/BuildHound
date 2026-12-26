# 117 — Build with Azul Zulu instead of Eclipse Temurin

## 1. Source

Owner request. CI on `main` (c4e9781) failed because `actions/setup-java` could not resolve Temurin
26: Adoptium's API answered 403 during an outage. The switch gets CI off that API. It does not bring
newer patches: Zulu and Temurin both have 26.0.2.1 as their latest JDK 26.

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
- `gradle/gradle-daemon-jvm.properties`. It asks for a JDK 21 daemon from any vendor, and its download
  URLs lead to Temurin 21 on GitHub. They are used only when a machine has no JDK 21. The
  composite-action and publish jobs install only JDK 26, so their JDK 21 comes from the runner image.
- Leaving JDK 26 for a maintained or LTS toolchain. That is a separate decision.
- Historical documents that mention Temurin.

## 3. Design

Zulu 26 is available for every CI platform (Linux x64, macOS aarch64, Windows x64), and `setup-java`
supports it. One `setup-java` step installs all its JDKs from one distribution, so in jobs that install
JDK 21, that also becomes Zulu. The floor job runs Gradle and its tests on it. Elsewhere the test JVM is
any JDK 21 Gradle finds, and CI showed it choosing the runner's Temurin 21 (or, on Windows, one cached
in the Gradle user home). That is left alone: pinning a test vendor would make contributors download it. Version lists keep their order because the last
entry becomes `JAVA_HOME`. Bytecode and API levels do not change.

The vendor stays pinned rather than removed so that contributors and CI compile with the same
vendor and major version. `buildhound.toolchain` overrides still accept any vendor.

## 4. Test strategy

- `actionlint`; a local compile with toolchain auto-download disabled, which proves the pin matches an
  installed Zulu 26.
- Full PR CI on Linux, macOS, Windows and the Gradle 8.14 floor. Test tasks may be restored from the
  build cache despite the vendor change, so the logs are checked for execution. If they were restored,
  one temporary `--rerun` commit supplies an uncached run and is dropped afterwards.

## 5. Risks

- PR CI does not run the publish or nightly workflows. The publish jobs install only JDK 26; the one PR
  job with that setup runs just `help`, so a problem specific to it would first show at release time.
- Contributors without Zulu 26 download it once through foojay.
- Availability now depends on Azul's API instead of Adoptium's. This moves the dependency; it does not
  remove it. JDK 21 may now be a download where Temurin 21 was preinstalled on the runner.
- `setup-java` checks Temurin against a bundled GPG key by default, though a failure only warns. For Zulu
  it checks only a SHA-256 from the API that also supplies the URL. Accepted: a detection signal is lost,
  not a blocking control. Installing a Zulu archive pinned by SHA-256 would harden the publish workflow.

## 6. Exit criteria

- Every PR CI job that sets up Java passes with the Zulu JDKs it installs, and none downloads a JDK from
  Adoptium.
- Tests are shown to have executed, not only been restored, against Zulu 26-compiled code on every
  platform, and on a Zulu 21 JVM in the floor job.

Result (2026-12-26): both met. PR CI executed the plugin functional, server, commons and MCP tests in all
four build jobs. A separate uncached run (51953139317) executed the five test tasks CI had restored from
cache, with no failures on Linux, macOS, Windows or the floor.
