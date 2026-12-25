# 113 — Build with Kotlin 2.5.0, keep the Gradle 8.14 floor

**Status: implemented; closed 2026-12-25.**

## Source

Owner request (2026-12-24): support Kotlin 2.5.0. Dependabot's grouped bump (PR #161) fails with
`API version 2.0 is no longer supported; use version 2.2 or greater instead`. Architecture §2
rule 10 predicted this and named one response: raise the Gradle floor to 9.x and pin 2.2.

## Decision

Keep the 8.14 floor and replace the guard instead. Raising the floor would drop every consumer on
Gradle 8.14 only because our compiler moved.

`apiVersion = 2.0` protected one thing: code that runs on Gradle 8.14's embedded Kotlin 2.0 stdlib
must not call a newer stdlib API. Compiling those modules against stdlib **2.0.21** (the version
Gradle 8.14 embeds) gives the same protection, because a newer API is then absent at compile time.

## Scope

**In:**
- `kotlin` 2.4.10 → 2.5.0 in the version catalog.
- `embeddedInGradle` convention: `apiVersion` 2.0 → 2.2 (the lowest 2.5 accepts), and the main
  compile classpath forced to `kotlin-stdlib` 2.0.21. That version is a catalog entry with no
  library alias, so Dependabot does not bump it. The Kotlin jars that `gradleApi()` adds as files
  are filtered out of that classpath too (review finding: without this, the plugin, the adapters and
  the sharding addon still saw the running Gradle's newer stdlib).
- Architecture §2 rule 10, §3 rule 5 and the decision log.

**Out:** the Gradle floor, the other 21 updates in PR #161, and test classpaths (they resolve
stdlib 2.5; the floor job runs the plugin itself on Gradle's embedded one).

## Risks

- `kotlinx-serialization` is a prebuilt binary that declares a newer stdlib. The compile-time guard
  cannot cover it, as before. The floor job does.
- The compiler can emit calls to runtime helpers newer than 2.0.21 on its own. Neither the old pin
  nor this one is proof against that; the bytecode check below and the floor job are.

- CodeQL supports Kotlin up to 2.4.2x (2.27.7, 2026-12-14). Its `java-kotlin` analysis fails on 2.5.0
  until GitHub ships support.

## Test strategy

1. A probe that uses an API newer than 2.0 must fail to compile in each of the five embedded modules.
2. Every Kotlin stdlib class and member the embedded modules' bytecode references must exist in
   stdlib 2.0.21.
3. The full CI matrix, including the Gradle 8.14 floor job.

## Exit criteria

All three checks pass, both §3 reviews are done, and the architecture document is updated.

## Closing evidence (2026-12-25)

PR #163's CI matrix passed, the Gradle 8.14 floor job included. Its one red check, CodeQL's
`Analyze (java-kotlin)`, was accepted by the owner until GitHub supports Kotlin 2.5. Both reviews are
recorded in the PR, and architecture §2 rule 10 describes the new guard.
