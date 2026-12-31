# BuildHound

BuildHound is an Apache-2.0 Gradle telemetry project. The `dev.buildhound` settings plugin
produces a standalone HTML report and can upload to the multi-tenant Ktor server.

## Required workflow

1. **Plan each feature before writing implementation code.** Check the [spec and locked decisions](docs/build-telemetry-spec.md),
   [roadmap and exit criteria](docs/build-telemetry-roadmap.md) or feature request. Follow
   [the plan format](docs/plans/README.md) and commit `docs/plans/NNN-short-title.md` on its
   own first. Use [plan-numbers](.agents/skills/plan-numbers/SKILL.md) before allocating
   plan or Flyway numbers and after rebasing. If a fresh session will implement an approved
   plan, give it the plan path and a kickoff prompt. The `plan-scaffolder` agent is optional.
   Put any extra context in the plan.
   Record deviations and their reasons in the plan in the same PR.
2. **Implement under the [architecture rules](docs/architecture.md).**
   - The plugin must never fail a build. Warn and degrade on failure. All plugin code must
     be configuration-cache compatible so users can reuse their build configuration.
     Keep this repository's configuration cache enabled and fix violations. Use public Gradle APIs in core.
     Quarantine internals in `buildhound-internal-adapters`. Each `internalAdapters` toggle
     grants consent for that feature in that build, even on a reused daemon (§2 rules 2–4).
   - Evolve the shared schema additively. Add golden files and keep existing goldens intact.
   - Supply secrets through environment providers only. Keep them out of source, DSL literals,
     logs, images and payloads. Respect local upload consent and the privacy rules in spec §3.7.
   - Map sensitive Actions `vars.*` at job level and mask them in the first step. The runner logs step-level `env` values before scripts can mask them.
   - For any site, dashboard or report UI, read [DESIGN-V2](docs/brand/DESIGN-V2.md) first.
     Use its tokens, assets, status semantics, typography, components and responsive rules.
     Reconcile intentional divergences there before coding. Runtime adoption needs a separate
     plan and regression tests. Use `docs/brand/v2/` as static fixtures only. Older brand
     directions are historical references. Keep the report
     self-contained and `ReportAssetsTest` intact (see [rendering rules](docs/architecture.md#52-html-rendering-and-tests)).
3. **Verify and review.** Run the [development checks](docs/development.md) for the area
   you touched and the [staged-text scan](docs/development.md#before-committing-text) before every commit.
   Serialize Gradle invocations in each worktree, including reviewer runs. Overlapping builds
   share `build/test-results` and can delete each other's in-progress results. Check earlier
   background tasks with the task runner or `pgrep -fl gradlew` before starting another build.
   Run the independent reviews below. Fix findings or record explicit acceptance in the PR
   before merge. Update [architecture and its decision log](docs/architecture.md#7-decision-log)
   in the same PR when practice improves, a decision changes or a review overturns an assumption.
4. **Follow through.** After each push to an open PR, watch Actions through completion,
   including advisory jobs and steps. The owner approves production.
   - Deploy and redeploy through the protected workflows only. The Dokploy UI writes `Manual deployment`, which blocks the next automatic release.
   - No workflow checks [live database placement](docs/delivery.md#database-placement). Before merging a PR labelled `deploy-review` or dispatching Deploy, ask the owner to confirm those checks for the target environment. Connect to the Swarm or to Dokploy yourself only when the owner asks.
   - After deployment verify the target URL and its [smoke checklist](docs/delivery.md#release-and-redeploy-checks).
   - Use the global `close-plan` skill when available. Close a merged plan only on evidence for every [exit criterion](docs/plans/README.md#open-plans).

## Independent reviews

Use two separate fresh contexts after implementation. Give each the change, exact base and
head, committed plan and relevant rules, without the implementation conversation. Reviewers
report findings. The implementer fixes them. Named Claude agents are optional ways to supply
the expertise below. Other harnesses can use independent sessions or reviewers with the same brief.

In Claude Code, never set `CLAUDE_CODE_SUBAGENT_MODEL` in the environment or settings.
It overrides each agent's model choice. Use `isolation: worktree` only for read-only
agents because it branches from the default branch. Agents landing feature work need
a checkout of the feature branch.

1. **Code and architecture.** Check correctness, test coverage, simplicity, the plan including
   deviations, and architecture §§2–5. Route every affected area of a mixed change.

   | Change | Expertise | Optional Claude agent |
   |---|---|---|
   | Kotlin, Gradle scripts, commons, plugin, server | Kotlin, Gradle, KMP and server architecture | `kotlin-gradle-reviewer` |
   | Dockerfiles, Compose, workflows, CI assets, deployment scripts | Infrastructure and delivery | `infra-reviewer` |
   | HTML report, especially templates rendering build data | Flag risky templating and consider an additional frontend pass | `frontend-reviewer` |

2. **Dedicated security and privacy.** Every feature needs both in a single independent pass.
   Always run it for plugin, commons and server changes. Check injection, token handling,
   dependency risk, image hardening, authorization, rate limits and secrets in logs or layers.
   Trace new data against the spec, pseudonymization, path and PII removal, environment
   exposure, scrubber coverage, retention and local opt-in. For Dockerfile, Compose or CI
   changes add an infrastructure security review of layers, traces, credential scope and
   supply chain (e.g. `security-reviewer-infra`). Never substitute a generic security
   reviewer for the dedicated pass. It must cover Ktor application security and
   BuildHound's privacy requirements in spec §3.7, which generic reviewers miss.

## Where knowledge goes

- Write BuildHound facts in this repo in the change that taught them. For rationale and risks,
  consult [the research](docs/build-telemetry-research.md), especially §6.
- Put shared Dokploy facts and reusable solutions in the owner's infrastructure repository
  and home-machine facts in the owner's machine notes. Keep both out of this public repo.
  If you cannot reach the destination, report the fact and its destination privately.
- Turn repeatable procedures into [project skills](.agents/skills/). Give each a relative
  directory symlink from `.claude/skills/<name>` to `../../.agents/skills/<name>`.
  Keep agent memory for personal context only.
- If a BuildHound file cannot be changed now, open an issue when authorized and link it in the report.

## Conventions and references

- Use **BuildHound** in prose and class names, `buildhound` in IDs, modules and DSL,
  `dev.buildhound` for the Maven group and package prefix and `BUILDHOUND_` for environment variables.
- Keep dependency versions in `gradle/libs.versions.toml` and shared conventions in
  `buildhound-build-logic`. For additions use the latest release verified from
  [Maven Central](https://repo.maven.apache.org/maven2/) (artifact `maven-metadata.xml`) or the
  [Gradle Plugin Portal](https://plugins.gradle.org/). Check upstream releases for wrapper
  and base-image upgrades too.
- Write imperative commits with a useful scope when appropriate (`plan:`, `plugin:`,
  `server:`, `commons:`, `docs:`).
- For modules and JVM targets see [architecture §1](docs/architecture.md#1-system-overview).
  For toolchains, TestKit and build commands see [development](docs/development.md).
  Before changing a vendored dashboard bundle, run the [bundle review](docs/development.md#reviewing-a-vendored-dashboard-bundle).
- Before a deploy, redeploy, database move, credential or workflow change, or when a review
  check is red, Deploy skips or fails, or CI telemetry is missing, read [delivery](docs/delivery.md).
  For real Android plugin detection see [the sample harness](samples/README.md#validate-plugin-detection).
