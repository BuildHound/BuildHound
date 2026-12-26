# 075 — internal-adapters: re-establish toggle intent on a configuration-cache hit

**Status: implemented; closed 2026-12-26.**

## 1. Source

§3.2 security/privacy review of plan 074 (folding internal-adapters behind the central
`buildhound { internalAdapters { } }` block). The review confirmed the consent model holds on the
configuration-cache **miss** path, but found one **MEDIUM** consent-model gap on the CC-**hit** path
that plan 074 accepted-with-note and deferred here. Touches spec §3.1 and the architecture decision log.

## 2. The problem

The internal-adapters toggles (`collectCacheOrigins`, `collectDeprecations`, `collectLogWarnings`) are
read at **configuration time** — core's `taskGraph.whenReady` calls `InternalAdaptersWiring.install(...)`,
which calls `InternalAdaptersState.configure(...)` to set the **daemon-static** toggles and (when a
toggle is on) registers a **daemon-scoped** build-operation / logging listener that persists for the
JVM's life (this persistence is *how* capture legitimately survives a CC hit — plan 044).

On a configuration-cache **hit**, `whenReady` does not run, so `configure()` does not run and the
daemon-static toggles keep the **previous build's** values. Reachable sequence in one warm daemon:

1. `./gradlew help` (all toggles off) → CC miss → all-off entry stored, no listener.
2. `./gradlew help -Pbuildhound.internalAdapters.collectLogWarnings=true` → CC miss (the tracked
   property changes the CC key) → listener registered, toggle=true.
3. `./gradlew help` (all off) → **CC HIT** on step 1's entry → `whenReady` skipped → toggle stays true
   → the still-registered listener captures WARN lines → `extensions.internalAdapters` is emitted for a
   build whose own configuration consented to nothing.

> **Correction (2026-12-24).** This exact sequence cannot hit: Gradle keeps one entry per cache key and
> replaces it when the `-P` value changes, so build 3 misses, and the `@Disabled` test's "Reusing
> configuration cache" assertion could never have passed. The bug is reachable when build 2 requests
> *different tasks*, which gives it its own entry. The tests use that shape, and they fail with the fix
> removed.

Captured text is still scrubbed (no raw secret/PII leak), so this is a **consent-model** edge, not a
data-exposure bug. It pre-existed for the warning catchers (plan 044's daemon-static toggles) and plan
074 **widened** it: bundling means the victim build only needs `dev.buildhound` applied (not a second
plugin), and it now also covers the new `collectCacheOrigins`.

Pinned by the `@Disabled` functional test
`InternalAdaptersCaptureFunctionalTest.an all-off CC-hit build after a toggle-on build in the same
daemon must not capture (plan 075)` — this plan's acceptance criterion (remove `@Disabled`, it passes).

## 3. Why it is not a one-line fix

The reset must run **before the first build operation** on a CC-hit build, and a settings plugin has no
configuration-time hook that runs on a CC hit (the whole configuration is replayed from cache). So:

- Resetting toggles in the Flow finalizer (build end) or gating `whenReady` differently cannot help — a
  finalizer reset would also break the legitimate "capture survives a CC hit with the *same* toggle
  state" behavior (plan 044), which a functional test asserts.
- The fix must carry the current build's toggle **intent** through CC-surviving state and re-apply it at
  **execution time**, before any build op the listener cares about.

## 4. Design (validated 2026-12-24; replaces the service-parameter candidate)

The original candidate was to carry the toggles as `TaskEventCollector` service parameters and apply
them when the service is instantiated. **That does not work.** A probe build on Gradle 9 shows the
service is created lazily on the build-event listener thread when the first task *finishes*, on both a
configuration-cache store and a hit. The first task's log lines and cache operations would already have
been captured under the previous build's toggles, and the pinned scenario has only one task.

The Flow finalizer is the seam that works: it runs on every build, and its parameters are stored in the
configuration-cache entry, so on a hit it receives the toggles of the build that is actually running.

1. `TelemetryFinalizerAction.Parameters` gains the three effective toggles (each already combined with
   the master switch, as in `whenReady`).
2. The finalizer's first step, **before** the `enabled`/`mode` short-circuits, calls
   `InternalAdaptersState.settleBuild(...)`. It sets the daemon-static toggles to this build's intent,
   closes capture, and hands the collector a copy holding only the streams this build enabled.
3. The dropped-warning count is split per stream, so a retained stream never reports drops from a
   discarded one.

4. **Build boundaries (added after review).** Settling alone left two gaps, both reproduced by
   reviewers: a listener callback already past its toggle check could add a row after the finalizer had
   filtered, and rows logged after the finalizer, or by a build of another project in the same daemon,
   reached the next opted-in payload. The second predates this plan. The build-operation listener now
   opens a fresh accumulator when Gradle's root "Run build" operation starts, which also happens on a
   cache hit (checked on Gradle 9.9.4), and capture is closed from settling until then. Listeners read
   the accumulator *before* the toggle, so a late callback holds the discarded one. A root operation that
   ends without settling (no plugin, another classloader's copy of it, or an early failure) turns the
   toggles off. The WARN-log catcher now also needs the build-operation listener.
5. A toggle wired to a provider that is absent or throws counts as off. The first version let it throw,
   which failed the build when Gradle stored the configuration-cache entry.

`settleBuild` touches only module state, so no internal Gradle type is linked for an all-off build.

**What this guarantees, precisely:** a build's payload contains only streams that build enabled, and only
rows captured during that build. Until it ends, an all-off hit following a toggle-on build, or a single
build without the plugin, can still hold captured rows in daemon memory; they are never serialized.

**Accepted trade-off:** after an all-off build, a toggle-on build that *hits* the cache captures nothing,
because nothing can re-arm the listener before its first task. Its own finalizer re-arms the toggles, so
the next build captures again, provided this daemon already registered the listeners (only a cache miss
does). A build without the plugin costs the next opted-in hit its capture in the same way. Today the same loss follows an all-off cache miss and lasts until the next
miss, so this is an improvement there and a one-build loss after an all-off hit. Losing a diagnostic
sample is preferred over holding data without consent.

## 5. Test strategy

- Un-`@Disable` the pinned scenario test and make it pass (the acceptance criterion).
- Keep `capture survives a configuration-cache store then reuse (same toggle state)` green — the fix
  must not break legitimate same-state CC-hit capture.
- The un-disabled scenario asserts "Reusing configuration cache", so the new finalizer parameters add no
  input that defeats reuse.
- Functional: a disabled CC-hit build after a toggle-on build leaves no rows for a later enabled build.
- Functional: a toggle-on hit after an all-off build re-arms capture for the build after it.
- Functional: rows logged after the finalizer, and by a project without the plugin, never reach the next
  opted-in payload, on a miss or a hit; a toggle wired to an absent provider keeps the build and payload.
- Unit: a callback in flight during settling reaches neither payload; nothing is captured between builds.
- The cache-hit tests share one daemon per class instead of `freshDaemon()` (plan 114's rule), because
  state surviving between builds in a warm daemon is what they test.
- Unit: `settleBuild` drops exactly the streams that are off, including their drop counts.

## 6. Exit criteria

`./gradlew build` green with the previously-`@Disabled` scenario test enabled and passing; the
same-toggle-state CC-hit capture test still green. Spec §3.1 / architecture §7 updated to record the
gap as closed. Two clean-context reviews (kotlin-gradle + mandatory §3.2) pass or findings are addressed.

## Closing evidence (2026-12-26)

Merged in [PR #168](https://github.com/BuildHound/BuildHound/pull/168); CI passed on Linux, macOS, Windows and the Gradle 8.14 floor. CodeQL's `Analyze (java-kotlin)` failed only because it does not support Kotlin 2.5 yet, the gap the owner accepted in plan 113.

- The formerly disabled scenario runs and passes in `InternalAdaptersCaptureFunctionalTest`, as does
  `capture survives a configuration-cache store then reuse (same toggle state)`.
- Spec §3.1 and the architecture decision log record the gap as closed.
- Both reviews ran twice; the PR lists the accepted limits. The last small fixes were tested but not
  reviewed again.
