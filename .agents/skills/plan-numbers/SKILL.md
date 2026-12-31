---
name: plan-numbers
description: Find the next free plan and Flyway migration number, or recheck both for collisions after a rebase.
---

# Check plan and migration numbers

1. **Compare the current base and branch** before allocating, after rebasing and before
   pushing. From the repository root, record the fetched SHA and both file lists.

   ```sh
   git fetch origin main &&
   git rev-parse origin/main &&
   migrations=buildhound-server/src/main/resources/db/migration &&
   git ls-tree -r --name-only origin/main -- docs/plans "$migrations" &&
   git ls-files --cached --others --exclude-standard -- docs/plans "$migrations"
   ```

2. **Check the two sequences independently.** Follow [Numbering](../../../docs/plans/README.md#numbering).
   Compare numeric prefixes across active and implemented plans, then across Flyway
   migrations. Count a file shared by both lists once. Check same-path additions against
   the merge base. Report the next numbers and name both paths for every new collision.
3. **Resolve collisions on this branch.** Update references when renumbering new work.
   Leave applied migrations intact and flag conflicts for the maintainer. Repeat the
   comparison and report any remaining conflict with its paths and revision.
