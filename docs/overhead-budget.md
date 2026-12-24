# Plugin overhead budget (plan 034)

"Never fail the build" is necessary but not sufficient for adoption — "never slow the build
*noticeably*" is the real bar. This is the stated, **measured** overhead budget for the BuildHound
Gradle plugin, and the self-benchmark harness + CI job that enforce it.

## The four axes

gradle-profiler drives a fixed synthetic fixture from outside the JVM twice — plugin applied vs not —
and reports the mean total build time per scenario. **Overhead = `mean(plugin-on) − mean(plugin-off)`**
for the matching scenario. Each roadmap cost axis maps to one scenario:

| Axis | Scenario | What it isolates |
|---|---|---|
| **Configuration** (steady state) | `cc_hit` | Config-phase cost on a configuration-cache hit (`--measure-config-time`). |
| **Per-task** | `incremental` | `TaskEventCollector.onFinish`'s marginal cost on a task-dense, non-ABI incremental build. |
| **Finalizer** | `no_op` | The Flow finalizer's fixed build-end share (assemble → HTML render → file writes) on an up-to-date build. |
| **Upload** | `no_op_upload` vs `no_op_ci` | The synchronous-with-spool upload path, isolated by a loopback do-nothing HTTP sink — both plugin-on **and both CI mode**, so only the `server.url` (upload) differs, not the mode switch's context cost. |

## The budget

| Axis | Provisional cap |
|---|---|
| Configuration | ≤ 40 ms **or** ≤ 3 % of the plugin-off mean |
| Per-task | ≤ 5 % of the plugin-off mean |
| Finalizer | ≤ 150 ms **or** ≤ 8 % of the plugin-off mean |
| Upload | ≤ 250 ms over the CI-mode, no-server `no_op_ci` mean |

Each cap is the **looser** of its absolute floor and its percentage, so a fast fixture on a fast runner
never trips a percentage cap on sub-millisecond noise, and a slow runner never lets a large absolute
regression hide inside a percentage. A percentage breach counts **only when the plugin-on/off means are
statistically separated** — the delta must exceed the combined stddev — so same-machine timing noise
can't mint a false breach.

> **These are provisional.** The committed caps in `OverheadBudget.DEFAULT`
> (`buildhound-commons`) are **calibrated on the CI reference runner** from the first green harness
> run and updated with headroom (recorded in the architecture decision log). The shapes above are the
> starting point; the budget is a *guardrail against regressions*, not a microbenchmark.

**Every axis is measured on `total execution time`**, including the configuration axis. The axis
table above describes `cc_hit` as isolating config-phase cost, which would be gradle-profiler's
`task start` column; `AxisSample` carries no metric selector, so honouring that reading means adding
one and rewiring the budget. Recorded as a known follow-up in plan 106 §5 rather than left implicit —
until it lands, "configuration" means *total build time on a configuration-cache hit*, which is the
quantity the `mean(on) − mean(off)` formula above actually computes.

## Running it locally

```sh
# Requires gradle-profiler and python3 on PATH.
buildhound-ci-assets/overhead/run-overhead.sh
```

It runs gradle-profiler on `buildhound-ci-assets/overhead/fixture/` twice (`-Pbuildhound.overhead.plugin=on|off`),
runs the **toggle self-test** (plugin-on must emit `build/buildhound/` telemetry, plugin-off must not —
an anti-rot check so a broken toggle can't report a spuriously tiny overhead), and evaluates the two
`benchmark.csv` files against the budget. It exits non-zero on a breach and prints a Markdown table:

```
| Axis | Baseline (ms) | Plugin (ms) | Δ (ms) | Δ (%) | Allowance (ms) | Separated | Verdict |
```

The verdict math is `OverheadCalculator` in `buildhound-commons` (unit-tested on every `./gradlew
build`); the shell is glue. To evaluate two existing CSVs directly:

```sh
buildhound-ci-assets/overhead/bin/buildhound-overhead <plugin-on>/benchmark.csv <plugin-off>/benchmark.csv
```

## The CI job

`.github/workflows/overhead-budget.yml`: Ubuntu, installs a pinned gradle-profiler, runs the
harness, uploads the Markdown table + raw CSVs as the `overhead-budget` artifact, and **fails on a
breach**. It is **watched (non-blocking)** to start — same-machine timing on shared CI is noisy.

**Parked on demand (2026-08-11).** The job no longer runs on push or pull_request; it runs only on
`workflow_dispatch` — from the Actions tab, or `gh workflow run overhead-budget.yml --ref <branch>`. It had been
red on every run since plan 106 repaired it, always for the known cause below rather than for
anything the PR under test did, and a check that is always red stops being read. Nothing else about
the job changed: the caps, the harness, the artifact and the failure semantics are identical, and
re-enabling is adding `push`/`pull_request` triggers to the workflow. Run it on demand before merging a change that could
plausibly move plugin cost. Un-park it in the same PR that fixes the probe cost.

**Promote-to-blocking criterion:** once ~2 weeks of runs show the plugin-on/off deltas are
consistently separated from run-to-run variance on the reference runner (no false breaches, and real
regressions caught by a deliberately-tightened-budget check), drop `continue-on-error` and record the
promotion in the decision log — the same promote-or-defer discipline as the macOS/Windows/IP jobs
(plan 021).

> **First reference-runner measurement (Actions run 31337018812, 4m25s):** configuration 336.7 ms,
> per-task 510.5 ms, finalizer 591.5 ms over their caps; upload −4.3 ms (ok). Milder than a laptop
> (finalizer 1825 ms there) because the probe's cost scales with live JVM count and a clean runner
> has few. These are the calibration inputs the note above asks for — but calibrate against a *fixed*
> plugin, not against this, or the caps would be sized to accommodate the regression.
>
> **The promotion clock has not started.** That criterion asks for runs with no *false* breaches,
> which cannot be assessed while every run carries a *true* one: the repaired harness (plan 106)
> reports a real breach on three axes, caused by the process probe's per-JVM subprocess cost — see
> plan 106 §7 for the numbers and the isolation. Until that cost is addressed, a red
> `overhead-budget` is the expected state and carries no information about runner noise. Read
> `overhead-table.md` from the artifact before treating a red run as a new regression.
>
> Note also that the harness only began producing measurements at all with plan 106; every run
> before that reported success in ~17 s **without running the benchmark**, so no historical green
> on this job is evidence of anything.

> **Update (2026-12-25, plan 118): the probe cost is fixed, but the budget is not yet re-measured on
> the reference runner.** Locally the finalizer axis fell from 590 ms with one live JVM (2361 ms with
> five) to 101 ms with two. That is inside the 150 ms cap. The remaining fixed cost also counts against
> the configuration (40 ms) and per-task (5 %) axes, which may therefore still breach. Run the job on
> demand before un-parking it.

## Reading the artifact

Each CI run publishes `overhead-table.md` (the verdict table) and both `benchmark.csv` files. A
`⚠ MISSING` verdict means a required scenario was absent from a CSV (a garbled profiler run) — it is
counted as a breach so a broken measurement never reports a false pass.

## What `benchmark.csv` actually looks like

Three facts about gradle-profiler 0.24.0's output, each of which was assumed wrong when the harness
was written and each of which alone made the budget unverifiable (plan 106). Re-check them against
`--dump-scenarios` and a real CSV before bumping the pinned profiler version:

1. **No summary rows.** No `mean`, `median`, `min`, `max` or `stddev` — only `warm-up build #N` and
   `measured build #N`. `ProfilerCsv` computes the mean and the sample stddev from the measured rows.
2. **One column per scenario per metric.** `--measure-config-time` adds a second column,
   `task start`, under the same scenario name — and it is a *cumulative timestamp*, not a duration.
   Columns are selected by the `value` row, never by position.
3. **Column names come from the scenario `title`, falling back to the scenario id.**
   `overhead.scenarios` therefore sets no titles: the ids are what `OverheadBudget`'s axes reference.

Also: gradle-profiler has no `-P` (or `--gradle-argument`) option. A Gradle project property reaches
the build only through a scenario's `gradle-args`, and a `${VAR}` inside a **quoted** HOCON string is
not substituted — concatenate (`"-Pflag="${VAR}`) or the literal text reaches Gradle.
