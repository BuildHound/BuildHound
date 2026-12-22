# 112 — Simplify the CI setup, the Gradle build and duplicated code

Owner request: make the code and the CI setup simpler, keep GitHub and Dokploy, keep the
plugin + server product, and improve the Gradle project structure as it is. Two independent
read-only analyses (Gemini 4 Neon, Claude Opus 5.6) fed this plan; where they disagreed the
claim was checked against the code or against real runs.

Number 111 is taken by the open server-JDK-26 PR (#141).

## Constraints

No change to the payload schema, HTTP API, plugin DSL, plugin ids or published artifact shape.
No delivery security gate is weakened. `ci.yml` and the `buildhound-payload-*` artifact names
stay, because `review-environment.yml` looks both up by name.

## Scope

### CI

1. Delete `review-images.yml`. It repeats builds that `ci.yml` (server) and `dokploy-policy.yml`
   (site) already do without credentials.
   Accepted loss: those jobs build the merge ref, and the site only when its paths change, so an
   unlabeled PR no longer gets a build of its exact head commit. The protected review workflow
   still builds that commit before anything can deploy.
2. Fold `image-scan` into `server-image`, so the image is built once per run. The scan steps
   stay advisory through step-level `continue-on-error`.
3. Move the parked `overhead-budget` job to its own dispatch-only workflow. Dispatching it no
   longer starts the whole CI matrix.
4. One local composite action for the repeated Java + Gradle setup.
5. `functional-cc-off` runs only the test classes whose behaviour depends on
   `buildhound.testkit.cc`. The others already ran identically in `build`.
6. Dependabot: weekly and grouped; compose entry pointed at directories that hold a compose
   file; the composite action's directory included.
7. `.dockerignore`: exclude `samples/`, nested Gradle state and agent/editor directories.
8. Nightly benchmark: one cheap server health check before the 20-cell matrix. Every cell has
   been failing against a server that answers 404, at about 84 runner-minutes a night, while the
   run reports success.

### Delivery

9. Remove the PR #38 legacy proof exception from `deploy.yml`. Its own comment says to remove it
   after that rollout. This tightens the gate. The assertions on the live gates stay, and a
   legacy-shaped proof becomes a rejection test.

### Gradle

10. Convention plugins in an included build replace the toolchain / JVM 21 / `apiVersion` /
    detekt / JUnit blocks repeated in seven modules, and the root `subprojects {}` block. This is
    the step `docs/architecture.md` §3.5 deferred. The Gradle 8.14.4 floor must hold.
11. The server image stops copying the plugin's build scripts; `settings.gradle.kts` includes
    those modules only when present, as it already does for the addon and MCP modules.

### Code

12. Plugin: deliver test-result locations through a Flow-action parameter, the channel plans 046
    and 056 use, and delete `TestLocationSidecar` and the collector-service parameter.
13. Server: one helper for the four copies of the window-payload query, and one route helper for
    the repeated rollup routes. The helper enforces read scope and tenant.

## Changed while building and reviewing

- **`buildhound-report` tests run on JDK 21** instead of the toolchain's 26. The report is embedded
  in the plugin, so it shares the convention that tests on the oldest JDK consumers run.
- **The deploy gate got stricter than step 9 asked.** It accepts exactly one JSON array of pull
  requests, no longer hides a failed label lookup, and checks the deployment identifiers in the
  proof. `test_qualify_gate.py` runs the real shell against a stubbed `gh`.
- **The nightly health check** (step 8) requires HTTPS, status 200 and the ingest server's own JSON.
  The public site also answers 200 on `/health`. It does not check the ingest token.
- **`.dockerignore`** (step 7) also keeps `.env*` and `local.properties` out of every context.
- **Upgrade note:** `.gradle/buildhound/test-locations.jsonl` is no longer read or written, and an
  existing copy can be deleted.

## Out of scope, and why

- **Deduplicating `deploy-staging` / `deploy-production`, and the `deploy/dokploy` client.** Real
  duplication, but it is the recovery path and production currently answers 404. It cannot be
  verified without an approved live deploy.
- **Parallel TestKit forks and narrower OS legs.** Largest possible wall-time win, but it needs
  several CI runs to show it does not add flakiness.
- **Reconciler schedule.** GitHub starts it a handful of times a day, not every 15 minutes, so
  slowing it saves nothing and it is the security cleanup.
- **Tracked files with no consumer** (finished handoff documents, a 26 MB design PDF and other
  upstream leftovers in the `nowinandroid` sample). Left for the owner to confirm.
- **Splitting large files.** Moves code without removing any.
- **Enabling detekt on `buildhound-commons`,** where it currently has no sources. Separate change.

## Exit criteria

1. `./gradlew build` passes on Gradle 9.7 and on 8.14.4, and with `-Pbuildhound.toolchain=21`.
2. The Portal publication digest is unchanged by the Gradle step, or every difference is explained.
3. The server image builds and passes the CI smoke test; the `springboot-legacy` sample builds.
4. Every step of `dokploy-policy.yml` passes on Linux, and `actionlint` is clean.
5. A composite build and a configuration-cache hit still report `tests[]`, including when
   another `Test` task stored a cache entry in between (the old shared file lost them).
6. Code and security reviews by two models, each checking the findings only the other reported.
