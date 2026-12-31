---
name: buildhound-deploy-triage
description: Diagnose a red review-environment check, a Deploy run that skipped or failed (qualify, staging, production), or CI telemetry missing from a BuildHound server.
---

# Triage BuildHound delivery

1. **Identify the run.** Use supplied evidence or authorized read-only Actions access.
   List the relevant workflow, substituting `review-environment.yml`, `ci.yml` or
   `nightly-benchmark.yml` for `deploy.yml` as needed.

   ```sh
   gh run list --repo BuildHound/BuildHound --workflow deploy.yml --limit 10 \
     --json databaseId,headSha,event,conclusion,createdAt,attempt
   ```

   Replace both placeholders with the selected run's `databaseId` and attempt.
   Inspect failed logs privately only when needed. Report sanitized evidence only.

   ```sh
   gh run view '<run-id>' --repo BuildHound/BuildHound --attempt '<attempt>' --json jobs \
     --jq '.jobs[] | {name, conclusion, failed: [.steps[] | select(.conclusion == "failure") | .name]}'
   gh run view '<run-id>' --repo BuildHound/BuildHound --attempt '<attempt>' --log-failed
   ```

   Match the workflow revision, event, environment and first failed or skipped step.
   For a PR include its number, head and merge SHA if merged. Follow the relevant branch
   below. If evidence is unavailable, name the missing run or step and leave its outcome unknown.
2. **Red review check.** [Read the attempts oldest first](../../../docs/delivery.md#reading-a-red-review-check).
   Identify the first actionable error and distinguish any later guard failures.
3. **Skipped or failed Deploy.** [Check qualification](../../../docs/delivery.md#recovering-a-merge-that-cannot-be-promoted)
   and, if it passed, [locate the release gate](../../../docs/delivery.md#release-and-redeploy-checks).
   Record the last verified step and any pending approval.
4. **Missing telemetry.** [Trace one build ID by destination](../../../docs/delivery.md#ci-telemetry-and-credential-slots).
   For benchmarks [check the cell and seed](../../../docs/recipes/benchmark-and-experiments.md#troubleshooting-a-missing-series).
   State which uploads and stored rows the evidence confirms.
5. **Report the cause and next action.** Include the run, decisive evidence, uncertainty,
   safe recovery and who owns it. Leave PRs, deployments, credentials and approvals unchanged.
