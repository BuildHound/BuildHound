#!/usr/bin/env python3
"""List broken relative links in tracked Markdown under docs/ and the root. --fix repairs moved files."""

import os
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import quote, unquote

LINK = re.compile(r"(\]\()([^)\s#]+)(#[^)\s]*)?(\))")


def main():
    root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip())
    tracked = [root / p for p in subprocess.check_output(["git", "ls-files", "-z"], cwd=root, text=True).split("\0") if p]
    by_name = {}
    for path in tracked:
        by_name.setdefault(path.name, []).append(path)
    broken = 0
    for source in tracked:
        relative = source.relative_to(root)
        if source.suffix != ".md" or not source.exists() or (len(relative.parts) > 1 and relative.parts[0] != "docs"):
            continue

        def repair(match):
            nonlocal broken
            target = unquote(match[2])
            if re.match(r"[a-z][a-z0-9+.-]*:|/", target, re.I) or (source.parent / target).exists():
                return match[0]
            tail = "/" + re.sub(r"^(\.\.?/)+", "", target)
            named = by_name.get(Path(target).name, [])
            candidates = [p for p in named if str(p).endswith(tail)] or named
            if len(candidates) > 1:
                candidates = [p for p in candidates if p == root / tail[1:]] or candidates
            if "--fix" in sys.argv and len(candidates) == 1:
                fixed = quote(Path(os.path.relpath(candidates[0], source.parent)).as_posix())
                print(f"fixed  {relative}: {match[2]} -> {fixed}")
                return f"{match[1]}{fixed}{match[3] or ''}{match[4]}"
            broken += 1
            print(f"BROKEN {relative}: {match[2]} ({len(candidates)} candidates)")
            return match[0]

        with source.open(encoding="utf-8", newline="") as file:
            before = file.read()
        after = LINK.sub(repair, before)
        if after != before:
            with source.open("w", encoding="utf-8", newline="") as file:
                file.write(after)
    print(f"{broken} broken link(s)")
    return 1 if broken else 0


if __name__ == "__main__":
    sys.exit(main())
