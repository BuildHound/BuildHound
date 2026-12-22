#!/usr/bin/env python3
"""Classify local branches and worktrees. Fetches, then only reads."""

import json
import subprocess
import time
from pathlib import Path

GENERATED = {"build", ".gradle", ".kotlin", ".idea", ".DS_Store", "__pycache__", "node_modules", "worktrees"}


def git(*args, cwd=None, ok=False):
    result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True)
    if ok:
        return result.returncode == 0
    return result.stdout.strip() if result.returncode == 0 else ""


def pull_requests():
    fields = "number,state,headRefName,headRefOid,isCrossRepository"
    result = subprocess.run(
        ["gh", "pr", "list", "--state", "all", "--limit", "1000", "--json", fields],
        capture_output=True, text=True,
    )
    if result.returncode:
        raise SystemExit(f"gh failed, so merged work cannot be recognised:\n{result.stderr}")
    return [pr for pr in json.loads(result.stdout) if not pr["isCrossRepository"]]


def verdict(tip, name, prs):
    if git("merge-base", "--is-ancestor", tip, "origin/main", ok=True):
        return "FINISHED", "in main"
    for pr in prs:
        if pr["state"] == "MERGED" and (
            pr["headRefOid"] == tip or git("merge-base", "--is-ancestor", tip, pr["headRefOid"], ok=True)
        ):
            return "FINISHED", f"PR #{pr['number']} merged"
    cherry = git("cherry", "origin/main", tip).splitlines()
    if cherry and all(line.startswith("-") for line in cherry):
        return "FINISHED", "same patches in main"
    ahead = sum(line.startswith("+") for line in cherry)
    named = [pr for pr in prs if name and pr["headRefName"] == name]
    if any(pr["state"] == "OPEN" for pr in named):
        return "OPEN-PR", ", ".join(f"#{pr['number']}" for pr in named if pr["state"] == "OPEN")
    history = "".join(f"; PR #{pr['number']} {pr['state'].lower()}" for pr in named)
    return "UNFINISHED", f"{ahead} commit(s) not in main{history}"


def warnings(path):
    found = []
    # --no-optional-locks: a plain status rewrites the index of a worktree another agent may be using.
    status = git("--no-optional-locks", "status", "--porcelain", "--ignored", cwd=path).splitlines()
    changed = [line for line in status if not line.startswith("!!")]
    ignored = [
        line[3:] for line in status
        if line.startswith("!!") and not GENERATED & set(Path(line[3:].strip('"')).parts)
    ]
    if changed:
        found.append(f"dirty: {len(changed)} file(s)")
    if ignored:
        found.append("ignored files: " + ", ".join(ignored[:8]) + (" ..." if len(ignored) > 8 else ""))
    git_dir = Path(git("rev-parse", "--absolute-git-dir", cwd=path))
    edited = [Path(path, line[3:].strip('"')) for line in changed] + [git_dir / "logs/HEAD"]
    hours = (time.time() - max((f.stat().st_mtime for f in edited if f.exists()), default=0)) / 3600
    if hours < 24:
        found.append(f"active: {hours:.0f}h ago")
    return found


def main():
    if not git("fetch", "--quiet", "--prune", "origin", ok=True):
        raise SystemExit("git fetch failed, so origin/main may be stale")
    prs = pull_requests()
    worktrees, detached = {}, []
    blocks = git("worktree", "list", "--porcelain").split("\n\n")
    for index, block in enumerate(blocks):
        entry = dict(line.partition(" ")[::2] for line in block.splitlines())
        path = entry["worktree"]
        if "prunable" in entry:
            print(f"PRUNABLE    {path}")
            continue
        if "branch" in entry:
            worktrees[entry["branch"].removeprefix("refs/heads/")] = (path, index == 0)
        elif index:
            detached.append((path, entry["HEAD"]))

    def show(tip, name, path):
        state, why = verdict(tip, name, prs)
        print(f"{state:<11} {name or '(detached)'}  {tip[:9]}  {why}")
        if path:
            print(f"            worktree {path}")
            for warning in warnings(path):
                print(f"            ! {warning}")

    for line in git("for-each-ref", "refs/heads", "--format=%(objectname) %(refname:short)").splitlines():
        tip, name = line.split(" ", 1)
        path, is_main_checkout = worktrees.get(name, (None, False))
        if name == "main":
            continue
        if is_main_checkout:
            print(f"IN-USE      {name}  checked out in the main checkout")
            continue
        show(tip, name, path)
    for path, tip in detached:
        show(tip, None, path)
    known = {Path(path) for path, _ in worktrees.values()} | {Path(path) for path, _ in detached}
    for folder in sorted((Path(blocks[0].splitlines()[0].partition(" ")[2]) / ".claude/worktrees").glob("*/")):
        if folder not in known:
            print(f"LEFTOVER    {folder}  git no longer tracks this folder")
    print(f"stashes: {len(git('stash', 'list').splitlines())}")


if __name__ == "__main__":
    main()
