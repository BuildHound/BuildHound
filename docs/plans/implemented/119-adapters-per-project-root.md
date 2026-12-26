# 119 — Internal adapters use the finishing build's own project root and salt

**Status: implemented; closed 2026-12-26.**

## 1. Source

Found while finishing [plan 075](075-internal-adapters-cc-hit-toggle-rehydration.md), which bounded
capture to one build but left two values shared by the whole Gradle daemon.

## 2. Problem

`InternalAdaptersState` keeps the salt and the project root for the daemon's life:

- **Salt.** `BuildOperationAdapter.saltOrNull` reads the salt of the project that registered the
  listener, once. A second project in the same daemon has its cache keys, origin keys and origin build
  ids hashed with the first project's salt. The same key then gets a different hash depending on which
  project the daemon served first, so hashes of one project cannot be compared between builds. It also
  breaks the documented contract that the salt is per project (spec §3.7).
- **Project root.** It is set when the listener is constructed and in `configure`, which does not run on
  a configuration-cache hit. After another project configured in the daemon, a hit scrubs warnings and
  caching-disabled reasons with that project's root. In-project paths then become `<path>` instead of
  a relative name. A root with a space in it can leave path fragments behind, which stripping the
  correct root prevents.

## 3. Design

The Flow finalizer already carries the root directory as a parameter replayed from the
configuration-cache entry. `InternalAdaptersState.settleBuild` takes it next to the toggles, and the
collector uses that root for scrubbing and to read the salt.

- `settleBuild(projectRoot, …)` hands the root over together with the settled rows, so it lives exactly as
  long as they do. A build with every toggle off hands over nothing. A null root means no root: no salt, so
  no hashes, and paths are fully redacted.
- The listener keeps raw keys in memory without touching the salt. `InternalAdaptersCollector` hashes
  them, as it already does, with the salt read from `<root>/.gradle/buildhound/internal-adapters.salt`.
  It reads the salt only when there is something to hash, so a warnings-only build creates no salt file.
- `BuildOperationAdapter` no longer needs a root, and `configure` no longer takes one. The daemon-wide
  salt field and its accessors go away.

The payload schema does not change. A project whose hashes were made with a foreign salt gets
different hashes once, after the upgrade.

## 4. Out of scope

`gradleVersion` and `perFileHashes` stay on the daemon. The Gradle version cannot change within one, and
`perFileHashes` has no effect yet.

## 5. Tests

- Unit: two builds with different roots settle in one daemon. Each payload is scrubbed with its own
  root, and the same raw key gets two different hashes that each match the project's own salt file.
- Unit: a null root gives no hashes and no exception; a warnings-only build creates no salt file.
- Functional: project A stores a configuration-cache entry, project B builds in the same daemon, then A
  hits its entry. A's in-project warning path is relative and A's cache keys equal those of its first
  build. It must fail without the fix.

## 6. Exit criteria

1. No salt or project root is kept in daemon state beyond the build that settled it.
2. The tests of §5 pass, and the functional one fails without the fix.
3. Both CLAUDE.md §3 reviews pass.

## Closing evidence (2026-12-26)

Merged in [PR #169](https://github.com/BuildHound/BuildHound/pull/169); CI passed on Linux, macOS, Windows and the Gradle 8.14 floor. CodeQL's `Analyze (java-kotlin)` failed only because it does not support Kotlin 2.5 yet, the gap the owner accepted in plan 113.

1. Met: `InternalAdaptersState` keeps no salt, and the root travels on the settled rows.
2. Met: the unit tests are in `InternalAdaptersUnitTest`; the functional test is
   `two projects in one daemon each use their own salt and root, on a CC hit too (plan 119)` and was seen
   to fail without the fix.
3. Met: both reviews ran, and their findings are fixed.
