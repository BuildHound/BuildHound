# BuildHound CI and deployment evidence

For provisioning, protection rules, backup selection and rollback see the
[operator guide](../deploy/dokploy/README.md). Use the workflows at the revision
that ran. Keep logs and reports free of credentials, request bodies and environment dumps.

## CI telemetry and credential slots

A green check can coexist with a skipped or rejected upload. Identify the producer,
destination and credential scope before diagnosing a missing row.

| Path | Configuration source | Evidence |
|---|---|---|
| Root `build` → production | [CI](../.github/workflows/ci.yml) maps the repository's `BUILDHOUND_PROD_SERVER_URL` variable and `BUILDHOUND_PROD_INGEST_TOKEN` secret to `BUILDHOUND_DOGFOOD_*` | Match the current payload's `buildId` to the row. Look for `[buildhound] payload uploaded`, `server rejected` or `upload failed` in the build step. A spool entry still needs delivery. |
| CI artifacts → staging | `publish-staging` uses the repository's `BUILDHOUND_STAGING_SERVER_URL` and `BUILDHOUND_STAGING_INGEST_TOKEN` | After both producers succeed, inspect [buildhound-publish](../buildhound-ci-assets/bin/buildhound-publish) per file for published, duplicate, skipped or dropped. Check both the root and Spring Boot payloads. |
| CI artifacts → review | [Review environment](../.github/workflows/review-environment.yml) uses the review bootstrap credential | Bounded polling can miss CI. A successful review smoke uses its own build and cannot prove that the PR payloads arrived. |
| Sample benchmark → production | The [nightly](../.github/workflows/nightly-benchmark.yml) maps the production ingest pair to `BUILDHOUND_SAMPLE_*` | Check each [profiler log and seed](recipes/benchmark-and-experiments.md#troubleshooting-a-missing-series). |
| Release probe → staging or production | [Deploy](../.github/workflows/deploy.yml) uses `BUILDHOUND_INGEST_TOKEN` and `BUILDHOUND_READ_TOKEN` from the corresponding GitHub Environment | [verify-release.sh](../deploy/dokploy/verify-release.sh) writes and reads back a fresh build. These credentials are independent of CI publication. |

The root cannot include itself. CI publishes the candidate plugin to Maven local first,
then injects it via [the dogfood init script](../.github/buildhound-dogfood.init.gradle.kts)
in `beforeSettings`. Keep Maven local scoped to that script and verify the publication
comes from this checkout when changing runner or cache policy. The Spring Boot sample uses
`includeBuild` and its own local demo configuration. Its CI artifact can be replayed
without a direct production upload.

On main pushes and same-repository PRs the root URL needs an ingest secret. Fork PRs
get no production URL and skip staging replay. A same-repository PR can change the
workflow and build scripts before review. Keep both repository credentials ingest-only
([accepted scope](plans/implemented/094-multi-env-build-data-publication.md#5-risks)).
Use the dedicated dogfood namespace so nested TestKit builds never inherit a plugin URL
through `ConfigOverrides`. [Activate newly minted credentials](self-hosting.md#3-token-provisioning)
within six hours. Repository configuration alone cannot establish their server-side scope.

## Reading a red review check

Group [review runs](../.github/workflows/review-environment.yml) by PR, head SHA,
event and attempt. Read the oldest failure first. One failed deployment can be followed
by two independent guard failures.

| First failing step | What to check |
|---|---|
| Deploy and verify trusted review manifest | Identify the failing API operation if recorded. An HTTP 502 near [the client's 30-second limit](../deploy/dokploy/lib/api.sh) is a gateway response. Distinguish it from a client timeout. For a 404 on an API call after an upgrade, check whether the tRPC route moved. A working home page or version warning alone cannot diagnose the call. |
| Retire after close or unlabel | The guard reads current PR state. If the PR is open again with `deploy-review`, retirement must stop. |
| Deploy again at the same SHA | [The client](../deploy/dokploy/lib/review.sh) rejects replacement of an active owned review at the same SHA. Request a new commit on the open PR. A retired anchor can reactivate at that SHA. Flipping the label races cleanup and resets the proof cutoff. |

The protected workflow uses the trusted default-branch checkout for manifests and scripts.
The separate `review-source/` checkout of the exact same-repository PR head, with Git credential
persistence disabled, supplies image build contexts. Registry login follows the builds.
The optional `review` Environment variable `BUILDHOUND_REVIEW_TOKEN` is masked in the first
step via job-level env. An empty value selects a generated per-run credential. Changing the
variable affects future deployments. Existing reviews need retirement or replacement.

**Routing.** [review-stack.yaml](../deploy/dokploy/review-stack.yaml) leaves network creation
to Dokploy. The client renders again with the assigned `appName`. After deployment,
`_review_require_materialized_stack` requires that single isolated network on all services,
`traefik.swarm.network` set to its name on both site and server, and no
`traefik.docker.network`. Check site and dashboard HTTPS, the dashboard link, robots header and
authenticated write/read in the workflow before accepting the review status.

**Cleanup.** The close/unlabel and failed-attempt jobs and the
[scheduled job](../.github/workflows/reconcile-reviews.yml) run the same
[reconciler](../deploy/dokploy/reconcile-reviews.sh) under `review-cleanup`.
It retires owned reviews outside the open labelled set or past TTL. It does not deploy
missing reviews. The optional [host collector](../deploy/dokploy/host-gc.sh) separately
handles unused networks and aged retired anchors. Check installation and dry-run evidence
separately. A successful reconciliation proves neither installation nor final deletion.

## Recovering a merge that cannot be promoted

[Deploy](../.github/workflows/deploy.yml) runs on pushes to main without a paths filter.
Even a documentation-only change can qualify when [ordinary CI](../.github/workflows/ci.yml)
skips it. If `qualify` fails about 15 seconds into a main run, check for missing
review proof first. Use the job evidence to distinguish a failure from a normal skip.

1. Match the merge SHA to exactly one merged same-repository PR into the default branch
   with `deploy-review` still present. Exhausted association retries or a missing label
   yield `deploy=false`. Check for lookup errors or a delayed association before concluding
   the proof failed.
2. On the **PR head**, find the newest `buildhound/review-deployed/pr-<number>` status.
   It must be a successful Actions bot status at or after the last label addition or
   reopening. Its linked `pull_request_target` run must be the successful review workflow
   for that head and branch, created strictly after that event. Check `review-attestation`
   for matching `review.json` event ID, run, attempt, PR, SHA and image digests.
3. Secure that proof while the PR is open. The workflow rechecks open state, head and
   label before mutation. If the PR merged without valid proof and no qualifying run
   can finish, a post-merge rerun cannot recreate it. Recover through a new qualifying PR
   with fresh proof before merge. A transient lookup failure with existing valid proof
   calls for rechecking the lookup. Dispatch requires already published, attested images.

## Release and redeploy checks

A qualifying merge rebuilds the images. A dispatch verifies the published images for the
requested SHA. Both paths use trusted deployment tooling and a separate candidate checkout
for release manifests, migration history and volume guard. Staging verifies the release
first. Production uses the same image digests and waits for owner approval in Actions.
Before each release or redeploy, [verify database placement](#database-placement).
For each target check [the release probe](../deploy/dokploy/verify-release.sh), including
site checks when enabled, dashboard health, the expected robots header (staging
`noindex, nofollow`, production `all`) and authenticated write/read by build ID.

- The site has its own Compose stack in the release Compose's environment on the same
  manager. [validate-stack.sh](../deploy/dokploy/validate-stack.sh) checks Traefik names
  across both dashboard stacks, both site roles and the review template. Also check the
  configured hosts and middleware references. Distinct names alone cannot prove routing.
- For an established release use the protected redeploy path. Preserve the full title
  generated by [release_title](../deploy/dokploy/lib/release.sh) for an unchanged release,
  including release ID, migration ID, ordered history hash and source commit. A generic
  `Manual deployment` superseding release history breaks predecessor checks.
  [dokploy.sh](../deploy/dokploy/dokploy.sh) restricts automatic staging bootstrap to the
  first manual anchor. Stop on unknown lineage.
- Verify [backup selection](../deploy/dokploy/select-backup.sh) against the current release
  in each environment. Require a fresh, versioned final `.dump.age` with completion metadata.
  A running sidecar, a partial upload or a host-level backup cannot supply that evidence.
  Keep the production backup file mounts at `0o400` as in `stack.yaml` so libpq accepts
  the password file. Staging uses its own environment-scoped configuration.

### Database placement

No workflow runs [the placement preflight](../deploy/dokploy/verify-db-node.sh) on
the live Swarm. [Policy tests](../deploy/dokploy/test/test_db_node_preflight.py)
use a mock node list. Check placement **before saving a change and before every
deployment** as required by the [operator guide](../deploy/dokploy/README.md#long-lived-stack).
For automatic staging, do this before merging a PR labelled `deploy-review`.

[Deploy](../.github/workflows/deploy.yml) leaves both database settings to Dokploy.
In [the release client](../deploy/dokploy/dokploy.sh), `render_release_stack` replaces
only five placeholders — the server, backup and PostgreSQL images, release ID and
application role. The [production](../deploy/dokploy/stack.yaml) and
[staging](../deploy/dokploy/staging-stack.yaml) stacks pass these constraints to
Dokploy as literal text for both `db` and `backup`.

```yaml
- node.labels.role == ${BUILDHOUND_DB_ROLE:-db}
- node.id == ${BUILDHOUND_DB_NODE_ID}
```

Dokploy stores environment values at three layers: the project, the environment and the
Compose itself. How it combines them is not verified from this repository: check the
documentation of the installed Dokploy version first. Until then, define both variables in
the Compose's own Environment only, and confirm that neither is defined at the project or
environment layer. `compose_update_body` sends no environment values.
After the update, `require_exact_release_compose_state` checks that all three layers
are unchanged. Incorrect placement settings also survive this check.

**The owner, or an operator they name, confirms each environment separately.** Keep node identities and command output private.

1. In the `dashboard` Compose's own Environment, verify `BUILDHOUND_DB_ROLE` is
   `db-prod` for [production](plans/120-production-database-node.md) or
   `db-staging` for [staging](plans/121-staging-database-node.md) on dedicated nodes.
   Verify `BUILDHOUND_DB_NODE_ID` is the Swarm ID of the node holding that environment's
   current volume. Keep both settings scoped to this Compose, and confirm that neither
   variable is defined at the project or environment layer.
2. On a Swarm manager, export those same two values. Replace `<role>` in
   `docker node ls --filter 'node.label=role=<role>' --format '{{.ID}} {{.Hostname}}'`.
   Match the intended node and require `deploy/dokploy/verify-db-node.sh` to print
   `database placement validated: role=<role> on <id>` for that Ready/Active node.
3. For each of `db` and `backup`, use `docker service ps <service>` to verify the
   running task is there. Check both resolved constraints with
   `docker service inspect --format '{{json .Spec.TaskTemplate.Placement.Constraints}}' <service>`.
   A hand-edited service or stack can look correct until the next release replaces it.
4. For an established stack, confirm the latest deployment succeeded and carries the full
   [release title](../deploy/dokploy/lib/release.sh) `id|migration|historyHash|sourceCommit`.
   Stop if it says `Manual deployment` or the expected release cannot be established.

**What the next release can do after a move**

| Case | Stored placement | Result |
|---|---|---|
| A | Correct role and node ID | The constraints match the running services. Both stay on the intended node. |
| B | Role absent or `db`, new ID on a dedicated node without that label | No node matches both constraints. A stop-first update can leave the database down with its replacement pending. Release verification fails until placement is corrected. |
| C | Role absent or `db`, old ID still the effective value | If the old node still matches and retains the marked volume, the database can serve stale data and take new writes there. The volume guard, backup selection and write/read probe can all pass. Once that volume is gone, the guard rejects an empty volume with initialization disabled. |
| D | Correct role, wrong ID | Without the label the wrong node cannot run the tasks, as in B. If it also has the label, Swarm can place both services there. The release client does not verify the node's identity against the intended volume. |

Only the role has a default. A node ID that is not set fails the preflight. No workflow
runs the preflight, and what a release does in that state is not verified here: treat a
missing ID as a stop and set it before deploying. Never assume it selects the previous node. In case C, a green run cannot prove data continuity.
Compare known pre-move data with the live dashboard and verify a new encrypted backup
after the move. Never point back to the old volume without bringing its data up to date.

## Proving a shell suite finished

Use the interpreter in [Dokploy policy](../.github/workflows/dokploy-policy.yml).
Require exit zero **and** the suite's final success line. With nounset and redirected
diagnostics, an aborted function in an OR list can otherwise look successful.
Read the last assertion and final print in each script. For example, `api-test.sh`
ends with `Dokploy API transport validated`, `release-client-test.sh` includes the
assertion count and `verify-release-test.sh` ends with `release URL validation verified`.
When a function signature changes, check all callers and validate required arguments.
