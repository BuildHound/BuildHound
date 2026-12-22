---
name: close-plan
description: Verifies plans in docs/plans against their exit criteria and moves finished ones to docs/plans/implemented with every link and index entry repaired. Use whenever the user asks which plans are implemented or still open, wants plans cleaned up, closed or moved, or a plan's PR has merged.
---

# Close a plan

A merged PR is not evidence that a plan is done. Plans here stayed open for good reason after merging: a budget missed, a live check nobody ran.

1. **Judge every exit criterion.** For each one, record `MET`, `NOT MET` or `UNRECORDED` with its evidence:
   - Code or test criteria: the file and test that prove it, on current main.
   - Live criteria (a CI run, a deployment, something the owner does): met only when a run or document records the observation. Checking GitHub yourself counts; record the run.

   A plan closes when all are `MET`. When a criterion was dropped on purpose, the plan must say so and why.

2. **Update the plan file**: its status, and the evidence for criteria that were unrecorded. Where the build differed from the plan, say how.

3. **Move and repair links.** The move breaks links in both directions; an earlier sweep left 267 broken.

   ```bash
   git mv docs/plans/NNN-title.md docs/plans/implemented/
   python3 .claude/skills/close-plan/scripts/check_links.py --fix
   ```

   `--fix` rewrites a link only when exactly one file can be meant. Repair whatever it still lists by hand.

4. **Reconcile the indexes** by searching for the plan's number and filename: `docs/plans/README.md` (its list of open plans is meant to be exhaustive), the root `README.md`, `docs/architecture.md`, and code comments that give its path. A plan that stays open keeps its entry, naming the criterion that holds it.

Done means the link check exits 0 and `docs/plans/README.md` lists exactly the numbered files left in `docs/plans/`. Report each plan with its verdict, and for those still open, who has to do what.
