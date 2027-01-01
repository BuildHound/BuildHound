# Developing BuildHound

Use [the workflow](../AGENTS.md) for a feature or review and [the module table](architecture.md#1-system-overview)
to choose the target. Run commands from the repository root, one Gradle invocation at a time.

On Windows with `core.symlinks=false`, Git checks out the Claude skill links as text files,
so open the [project skills](../.agents/skills/) directly or use a symlink-enabled checkout.

## Build and run

```sh
./gradlew build
./gradlew :buildhound-gradle-plugin:functionalTest
./gradlew :buildhound-server:test
./gradlew :buildhound-server:run
docker build -f buildhound-server/Dockerfile -t buildhound-server .
docker compose -f deploy/compose.yaml up --build
```

`build` includes unit and functional tests. The last three commands run the server on
port 8080, build its OCI image using the repository as context, or run it with TimescaleDB.
See [self-hosting](self-hosting.md) for configuration.

On a machine with about 8 GB of memory, run only the functional classes your change
affects, one class per invocation
(`./gradlew :buildhound-gradle-plugin:functionalTest --tests '*.<Class>'`), and leave the
full suite to CI. Every TestKit build can start a Gradle daemon, and
`CiEnvironmentBreadthFunctionalTest` starts a fresh one for each test. Seen on 2026-12-25
and 2026-12-26 on 4 cores with 7.8 GB: a full build ran past two hours, all classes one
at a time took about 21 minutes, and that class alone filled the swap when other work ran
beside it. Keep `buildhound.test.maxParallelForks` at its default of 1 there, and keep
benchmark Gradle user homes out of a temp directory that lives in memory. Classes tagged
`isolated-projects` run only in `isolatedProjectsTest`.

Three Java versions can appear in the same build. Check the launcher and daemon in
`./gradlew --version` and the compiler selection in `--info` output.

- The last JDK installed by [setup-build](../.github/actions/setup-build/action.yml)
  becomes `JAVA_HOME`. The [CI floor job](../.github/workflows/ci.yml) reverses the order
  to launch Gradle 8.14 on 21 because it cannot run on 26.
- [Daemon criteria](../gradle/gradle-daemon-jvm.properties) request 21. Plugin tests
  also use a 21 launcher (`buildhound.gradle-embedded.gradle.kts`).
- [Conventions.kt](../buildhound-build-logic/src/main/kotlin/Conventions.kt) selects an
  auto-provisioned Azul 26 compiler by default. Kotlin `-Xjdk-release` and javac `release`
  keep APIs and bytecode at 21, except for the server at 25. If provisioning fails,
  `-Pbuildhound.toolchain=21` can build the plugin or a sample. Use at least 25 when
  compiling the server. Keep local overrides in user Gradle properties or on the command line.

## TestKit and CI

Read [architecture §2](architecture.md#2-gradle-plugin-best-practices-binding) rules 6,
12, 13 and 15 for compatibility, composite builds, isolated projects and test inputs.

- Put fixtures in `buildhound-gradle-plugin/src/functionalTest/kotlin/dev/buildhound/gradle/`.
  Centralize runner options alongside `TestKitCc.kt` and `TestKitDirs.kt` and wire system
  properties and external inputs in the [plugin build](../buildhound-gradle-plugin/build.gradle.kts).
  `neutralCiEnv()` strips CI markers and `BUILDHOUND_*`. Add back each override the case
  depends on. Otherwise a fallback test can pass without ever exercising the convention.
- Use `freshDaemon()` for changed environments because daemon selection ignores those
  differences. Keep daemon directories and `-g` homes outside JUnit `@TempDir`. Use
  `newGradleUserHome()` for property precedence and local SNAPSHOT resolution. Reuse
  the same home within a configuration-cache store and hit pair. See `TestKitDirs.kt`
  for cases eligible for warm reuse.
- Exercise `includeBuild` by applying the included plugin so tasks really run during root
  configuration. Check both store and reuse as in `CompositeBuildTestCollectionFunctionalTest`.
  For AGP, KGP or KSP reflection, follow [the real sample check](../samples/README.md#validate-plugin-detection).
- For a compatibility change, derive the jobs, commands and advisory steps from
  [ci.yml](../.github/workflows/ci.yml) and the shared setup action. The `composite-action`
  self-test runs the checkout's consumer action with the wrapper because workflow linting
  misses that action's YAML. Most other builds use the provisioned `gradle` command.
  [Overhead budget](../.github/workflows/overhead-budget.yml) runs on demand (§2 rule 14).
- To establish whether a test ran, use [prove-ci-test-ran](../.agents/skills/prove-ci-test-ran/SKILL.md).
  For missing uploads see [CI telemetry](delivery.md#ci-telemetry-and-credential-slots).

## Before committing text

In Kotlin block comments write `samples/<pilot>`. The glob `samples/*` opens a nested
comment that can hide an entire init script. Gradle can accept `-I` and succeed without
running the hook. If even a temporary top-level `println` stays silent on a configuration
miss, check the header first. Remove the diagnostic and confirm the hook's effect.

Check the staged bytes after the last edit. A NUL in a Kotlin string can survive compilation.
[Git attributes](../.gitattributes) force readable diffs but cannot reject corrupt text.
This check reads index blobs, handles spaces and skips deleted paths. Investigate any listed
file, restage the repair and repeat until the scan exits successfully.

```sh
python3 - <<'PY'
import os, subprocess
def git(*args):
    return subprocess.check_output(["git", *args])
names = git("diff", "--cached", "--name-only", "--diff-filter=ACMRT", "-z")
bad = []
for raw in names.split(b"\0"):
    name = os.fsdecode(raw)
    if name.endswith((".kt", ".kts", ".md", ".js", ".json", ".sql", ".sh", ".py", ".yml", ".yaml",
                      ".html", ".css", ".toml", ".properties", ".xml", ".java", ".txt")):
        if b"\0" in git("show", ":" + name):
            bad.append(name)
for name in bad:
    print("NUL in", repr(name))
raise SystemExit(bool(bad))
PY
```

## Reviewing a vendored dashboard bundle

[VendoredAssetsTest](../buildhound-server/src/test/kotlin/dev/buildhound/server/VendoredAssetsTest.kt)
pins the upstream bytes and scans the bundle. Keep the provenance header, digest and
`THIRD-PARTY-NOTICES.md` in sync. For an upgrade, inspect actual exports and rendered
attributes as well. A minifier can split assignments or hide a style write in a helper.

1. After verifying the candidate's provenance, load it in an isolated test environment.
   Use a Node `vm` with browser stubs to enumerate `Object.keys(uPlot.paths)` and check
   the `bars` path used by `dashboard.js`. Supply a window with listener methods, `matchMedia`,
   `devicePixelRatio`, `navigator.language`, `CustomEvent` and a minimal `document.createElement`.
   Treat the VM as a test harness only. Isolate untrusted code separately.
   Render a chart under the dashboard CSP and check generated elements, style attributes
   and browser policy errors. The smoke harness substitutes a chart stub.
2. Pin byte-exact paths with `-text` in `.gitattributes`. In a disposable checkout of
   the candidate, check EOL conversion against an ordinary LF source as a positive control.
   Export only the two index entries into an empty directory.

```sh
set -eu
web=buildhound-server/src/main/resources/web
out=$(mktemp -d)
printf 'Temporary output: %s\n' "$out"
git -c core.autocrlf=true checkout-index --prefix="$out/" -- "$web/uplot.js" "$web/dashboard.js"
git show ":$web/uplot.js" > "$out/original"
cmp "$out/$web/uplot.js" "$out/original"
python3 - "$out/$web/dashboard.js" <<'PY'
import pathlib, sys
if b"\r\n" not in pathlib.Path(sys.argv[1]).read_bytes():
    sys.exit("inconclusive: control did not convert to CRLF")
PY
```

Require both a byte-identical bundle and a CRLF control.
Remove the temporary output after inspection.
