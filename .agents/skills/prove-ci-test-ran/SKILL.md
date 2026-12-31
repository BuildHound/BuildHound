---
name: prove-ci-test-ran
description: Check whether a BuildHound test executed, skipped or came from cache in a specific CI run.
---

# Prove a test ran in CI

1. **Pin the question.** Record the commit, CI run and attempt, Gradle task path,
   fully qualified class and requested method, if any. [ci.yml](../../../.github/workflows/ci.yml)
   uploads `buildhound-payload-build` from the root `build` job only. It cannot prove
   another OS, floor or configuration-cache leg. For those, require that job's own evidence.
2. **Get the artifact for that run.** It expires after 7 days. Use a supplied copy or,
   with authorized Actions access, replace `<run-id>` with the numeric ID in the run URL
   and download to a new directory. Check the producer and attempt
   in Actions, especially on reruns. Continue only with one matching `build-payload.json`
   and record its `buildId`. Missing or expired evidence leaves execution unproven.

   ```sh
   out=$(mktemp -d) &&
   gh run download '<run-id>' --repo BuildHound/BuildHound --name buildhound-payload-build --dir "$out" &&
   find "$out" -type f -name build-payload.json -print
   ```

3. **Check the exact task before interpreting class counts.** Substitute the requested
   task and class. Replace `<payload-path>` with the literal path printed above.
   [TestResultCollector](../../../buildhound-gradle-plugin/src/main/kotlin/dev/buildhound/gradle/TestResultCollector.kt)
   ignores stale XML for cached and up-to-date tasks.

   ```sh
   jq --arg task ':buildhound-server:test' --arg cls 'dev.buildhound.server.DashboardScriptTest' '
     {buildId, sha: .vcs.sha, run: .ci.runId, attempt: .ci.attributes.runAttempt, job: .ci.jobId,
      outcomes: [.tasks[]? | select(.path == $task) | .outcome],
      xmlDisabled: [.testTelemetry.xmlDisabledTasks[]? | select(. == $task)],
      results: [.tests[]? | select(.taskPath == $task) |
        {truncatedClasses, classes: [.classes[]? | select(.className == $cls) |
          {className, passed, failed, skipped}]}]}' '<payload-path>'
   ```

   Cross-check recorded CI fields against the producing job and checkout. On PRs
   distinguish the tested merge revision from the branch tip. Resolve mismatches first.
   Require one `EXECUTED` outcome to claim successful task execution. A `FAILED` task may
   still have test evidence. `FROM_CACHE`, `UP_TO_DATE`, `NO_SOURCE` and `SKIPPED` did
   not run the suite here. For a cache hit, walk back to a comparable run with execution
   and report its SHA separately. It cannot prove execution on the original SHA.
4. **Bound the claim.** Match `tests[].taskPath` and `classes[].className`. A positive
   passed or failed count shows cases ran. Skips alone can reflect a JUnit assumption
   such as Node availability in `DashboardScriptTest`. Missing results, disabled XML,
   truncation or duplicate task records leave the requested result unproven.
   For a named method require case-level evidence (e.g. `failedOrRetried` outcomes
   or matching JUnit XML), or establish at that revision that it is the only case
   and the counts account for exactly one. V1 omits routine passing case names.
5. **Report** the run and attempt, SHA, job, build ID, task outcome, class counts and
   the strongest supported conclusion. Remove only your temporary download.
