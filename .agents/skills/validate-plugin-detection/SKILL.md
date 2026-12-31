---
name: validate-plugin-detection
description: Validate AGP, KGP or KSP detection changes against the real Now in Android composite build.
---

# Validate plugin detection

1. **Establish expected versions.** From the repository root inspect
   [the sample catalog](../../../samples/nowinandroid/gradle/libs.versions.toml) and the
   plugins applied by `samples/nowinandroid/build-logic`. Record the expected AGP
   (`androidGradlePlugin`), KGP (`kotlin`) and KSP (`ksp`) versions. Confirm
   `includeBuild("../..")` and `dev.buildhound` in the sample settings. Remove any
   test-only `buildhound.internal.toolchain.*` overrides from the invocation so the
   real [reflection probes](../../../buildhound-gradle-plugin/src/main/kotlin/dev/buildhound/gradle/ToolchainDetection.kt)
   run. Use the normal non-isolated-projects path.
2. **Check prerequisites.** Set `JAVA_HOME` and `ANDROID_HOME` in the shell that will
   run Gradle, or supply the SDK through the sample's ignored `sdk.dir`.
   Confirm the sample wrapper can launch on JDK 21+ with `samples/nowinandroid/gradlew -p samples/nowinandroid --version`.
   If the default compiler is unavailable, append `-Pbuildhound.toolchain=21` consistently
   to the sample builds. Record any missing SDK or JDK as a blocker.
3. **Run both passes together.** Record any previous payload ID. Run this whole block
   from the root so both builds share one fresh project cache. The [benchmark init
   script](../../../.github/buildhound-sample-benchmark.init.gradle.kts) disables uploads
   for `help`.

   ```sh
   (
     set -eu
     sample=samples/nowinandroid
     payload="$sample/build/buildhound/build-payload.json"
     cache=$(mktemp -d)
     printf 'Project cache to remove afterwards: %s\n' "$cache"
     for pass in store hit; do
       "$sample/gradlew" -p "$sample" --project-cache-dir "$cache" \
         -I "$PWD/.github/buildhound-sample-benchmark.init.gradle.kts" \
         --configuration-cache --console=plain help
       jq --arg pass "$pass" \
         '{pass: $pass, buildId, cache: .environment.configurationCache, toolchain}' "$payload"
     done
   )
   ```

   Require two successful builds with distinct, fresh IDs. Match Gradle's store and
   reuse messages to `MISS_STORED` then `HIT` in the payloads. Compare `toolchain.agp`,
   `toolchain.kgp` and `toolchain.ksp` in each payload with the expected versions.
4. **Interpret reuse.** A hit replays collected parameters
   and cannot by itself exercise `whenReady`. For an independent diagnostic only, run
   the block once with `for pass in diagnostic; do` and `--no-configuration-cache`
   in place of `--configuration-cache`. Check for `DISABLED`. Keep the root build cache settings
   unchanged. A passing diagnostic cannot replace the store and hit checks.
5. **Report** the revision, expected and observed versions, cache states and build IDs.
   Investigate mismatches in `ToolchainDetection.kt`, the `whenReady` guards and the
   Flow parameters in `TelemetryFinalizerAction.kt`. A seam test alone cannot establish
   that the real plugins were detected. Remove only the cache created for this check.
