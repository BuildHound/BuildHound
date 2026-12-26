# 118 — Read the process probe's JVM statistics in-process

**Status: implemented; closed 2026-12-26.**

## 1. Source

Plan [104](../104-machine-specs-and-resource-usage.md) exit criterion 5 is recorded as failed: the
reference runner measured a finalizer overhead of 591.5 ms against a 150 ms cap. Plan
[106](106-overhead-harness-repair.md) §7 isolated the cause to the process probe (plan 029),
which starts `jps` once and then `jstat -gc`, `jstat -gccapacity`, `jinfo` and `ps` for every Gradle or
Kotlin JVM on the machine. Three of those are themselves JVMs, so the cost grows with the number of
live daemons.

## 2. Scope

**In:** the plugin's process probe, its tests, and the overhead documentation.

**Out:** payload schema (same fields, same meaning), the budget caps in `OverheadBudget.DEFAULT` (they
must not be widened to pass), un-parking the `overhead-budget` job, and the plugin's non-probe cost.

## 3. Design

HotSpot publishes the counters behind `jps` and `jstat` in a memory-mapped file per JVM,
`<tmp>/hsperfdata_<user>/<pid>`. Reading that file in-process replaces both tools. Checked by hand on
JDK 21 and 26 with G1, Parallel, Serial and ZGC: the counters equal the `jstat` columns the probe uses,
including which columns are absent.

- `HsPerfData` parses the file: magic and bounds checked, size capped, a fixed allowlist of counters
  returned. `sun.rt.javaCommand` is decoded only up to its first space and reduced to a role, because its
  arguments can hold secrets (spec §3.7) and its first word can be a JAR path.
- `PerfDataJvms` trusts the directory only if the current user owns it and nobody else can write to it,
  as HotSpot does. It skips files whose pid now belongs to a younger process, and maps the counters onto `jstat` column names, so
  `ProcessParsing`'s pinned heap and GC math is unchanged.
- **Flags** (max heap, collector, compact headers) cannot change during a JVM's life. The daemon's own
  come from `HotSpotDiagnosticMXBean`; another JVM's come from one `jinfo`, cached in the daemon by pid
  plus JVM start time. Only the parsed typed values are cached.
- **`ps`** runs once for all pids instead of once per pid, and before `jinfo`, so an unresponsive peer JVM
  cannot cost the others their `ps` values.
- **Fallback:** when the running daemon cannot find its own file (perf data disabled, unusual temp
  directory), the existing `jps`/`jstat` path runs unchanged. The internal fake-`jps` test seam also
  selects it. Another JVM's unreadable file only leaves that JVM out.

In a warm daemon the probe therefore costs one `ps`.

## 4. Test strategy

- Unit: parse files written by the running JVM; compare against a real `jstat` run; reject truncated,
  oversized, wrong-magic and symlinked files; assert command arguments are never retained.
- Unit: collector call counts, so a per-pid subprocess cannot return unnoticed; cache hit, cache miss on
  pid reuse, and fallback.
- TestKit: the existing probe suite, including the hung-`jps` case.
- Overhead harness before and after, on the same machine.

## 5. Risks

- **The file layout is a HotSpot detail**, not a specification. It has been version 2.0 since JDK 1.5,
  and if the daemon cannot read its own file, everything falls back to the tools.
- **Pid reuse:** a file counts as stale when its pid's process started more than 60 s after the VM in the
  file; the margin absorbs clock adjustments. A pid reused within that minute is not noticed, and a clock
  step of over a minute forward can leave out another JVM, never the daemon itself.
- **Other users' JVMs:** root's `jps` lists every user's JVMs; this lists only the current user's.
- **Privacy:** no new field. The file also holds JVM arguments and system properties. They are read
  into memory with the rest of the file, but never decoded, kept or logged.
- **Never fail, never hang:** regular files only, bounded reads, everything guarded. Every offset must stay
  inside its entry, which keeps parsing linear: a crafted 1 MB file took a reviewer's run 12 s before.

## 6. Exit criteria

1. In a warm daemon the probe starts no JVM tool, proven by a test.
2. Values match `jstat` for the same JVM, proven by a test.
3. The local before/after harness numbers are recorded here.
4. Both §3 reviews pass with findings fixed.

Plan 104's criterion 5 closes only if a reference-runner measurement meets the caps. Non-probe cost was
130–170 ms locally in plan 106, so other axes may still breach afterwards; that would need its own plan.

## 7. Results (2026-12-25)

Local Linux VM (4 cores, 8 GB), JDK 26, gradle-profiler 0.24.0, Gradle 9.6.1, the harness's `no_op`
scenario with 5 warm-ups and 12 measured builds per variant:

| Probe | JVMs probed | Plugin on (ms) | Plugin off (ms) | Δ mean (ms) |
|---|---:|---:|---:|---:|
| before | 5 | 2612.8 | 251.2 | 2361.5 |
| before | 1 | 831.3 | 241.6 | 589.7 |
| after | 2 | 349.3 | 248.4 | 100.9 |

The one-JVM "before" figure matches the 591.5 ms the reference runner recorded in plan 104. Only the
`no_op` scenario was run; the other axes and the reference runner are still to be measured.

## Closing evidence (2026-12-26)

Merged in [PR #168](https://github.com/BuildHound/BuildHound/pull/168); CI passed on Linux, macOS, Windows and the Gradle 8.14 floor. CodeQL's `Analyze (java-kotlin)` failed only because it does not support Kotlin 2.5 yet, the gap the owner accepted in plan 113.

1. Met, with one exception: `jinfo` still runs once for each other JVM the first time it is seen; after
   that only `ps` runs. `ProcessProbeCollectorTest` pins this in
   `with perf data, a build starts jinfo once per other JVM and then only ps`.
2. Met: `matches jstat for an idle JVM` in `PerfDataJvmsTest`.
3. Met: §7. The numbers predate the later hardening of the reader and were not measured again.
4. Met: two rounds of both reviews, with findings fixed or accepted in the PR. The last small fixes were
   tested but not reviewed again.

The reference-runner measurement stays with [plan 104](../104-machine-specs-and-resource-usage.md),
criterion 5.
