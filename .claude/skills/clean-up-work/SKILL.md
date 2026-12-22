---
name: clean-up-work
description: Audits and removes finished local branches and git worktrees in this repo. Use whenever the user asks to clean up work, branches or worktrees, asks what is still unmerged or left over, or a PR has just merged and its branch and worktree remain, even if they only say "clean up".
---

# Clean up work

Pull requests here land by squash or rebase, so `git branch --merged` and `git branch -d` call finished branches unmerged. The audit script asks GitHub instead.

1. **Audit.** Run from any checkout; it fetches, then only reads:

   ```bash
   python3 .claude/skills/clean-up-work/scripts/audit.py
   ```

   Every branch and worktree gets one verdict: `FINISHED`, `OPEN-PR`, or `UNFINISHED`, plus warnings. `LEFTOVER` is the folder of a worktree git forgot; compare its files with main, since no commit holds them.

2. **Read the warnings.** They mark work that a verdict cannot see:
   - `dirty`: uncommitted edits. Show the diff to the user.
   - `ignored files`: `git worktree remove` deletes these without asking (`.env`, `local.properties`). Name them to the user.
   - `active`: touched in the last day. Another agent may be working there; leave it unless it is this session's own.

3. **Look inside each `UNFINISHED` branch** with `git log origin/main..BRANCH` and compare it with main. Compare it with the other local branches too: the same patches may live in a newer one. Say in one line whether the work was superseded, is worth a PR, or is unclear. The user decides; a backup branch is still their backup.

4. **Remove what is `FINISHED` and has no warning**, worktree before branch. A plain request to clean up covers these. Everything else needs a yes for that item.

   ```bash
   git worktree remove PATH
   git branch -D BRANCH    # -D because git cannot see a squash merge; the audit did
   git worktree prune
   ```

   If `git worktree remove` refuses, it found something the audit missed: look again rather than adding `--force`.

5. **Report** what was removed with each tip SHA (`git branch BRANCH SHA` restores it), what stays, and why. Rerun the audit; done means no unwarned `FINISHED` item is left.

Remote branches delete themselves on merge. Leave stashes alone and mention how many exist.
