"""Runs the real shell of deploy.yml's qualify job against a stubbed gh."""

import json
import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


WORKFLOW = Path(__file__).parents[3] / ".github/workflows/deploy.yml"
REPOSITORY = "BuildHound/BuildHound"
REGISTRY = "ghcr.io/buildhound"
MERGE_SHA = "c" * 40
HEAD_SHA = "a" * 40
RUN_ID = "123456"

# Association calls are numbered, so a test can answer each retry differently. A "<name>.exit" file
# makes the call fail after printing its output, as a dropped connection would.
GH_STUB = """#!/bin/bash
args="$*"
case "$args" in
  *"/commits/$GITHUB_SHA/pulls"*)
    n=$(($(cat "$STUB/calls" 2>/dev/null || echo 0) + 1)); echo "$n" > "$STUB/calls"
    name="pulls.$n"; [ -e "$STUB/$name" ] || name=pulls ;;
  *"/labels"*) name=labels ;;
  *"/events?"*) name=events ;;
  *"/statuses?"*) name=statuses ;;
  *"/workflows/review-environment.yml"*) name=workflow ;;
  "run download"*) cp "$STUB/proof" "${!#}/review.json"; exit ;;
  *"/actions/runs/"*) name=run ;;
  *) echo "unexpected gh call: $args" >&2; exit 64 ;;
esac
cat "$STUB/$name"
[ ! -e "$STUB/$name.exit" ]
"""


def pull(**changes):
    return {
        "number": 7,
        "merged_at": "2026-01-01T03:00:00Z",
        "merge_commit_sha": MERGE_SHA,
        "head": {"sha": HEAD_SHA, "ref": "feature", "repo": {"full_name": REPOSITORY}},
        "base": {"ref": "main", "repo": {"full_name": REPOSITORY}},
        **changes,
    }


QUALIFIED = (0, "deploy=true\n")
REJECTED = (0, "deploy=false\n")


class QualifyGateTest(unittest.TestCase):
    def setUp(self):
        match = re.search(
            r"      - id: pr\n.*?        run: \|\n(?P<script>.*?)\n  publish:\n",
            WORKFLOW.read_text(),
            re.DOTALL,
        )
        self.assertIsNotNone(match, "the qualify step moved or was renamed")
        self.script = textwrap.dedent(match.group("script"))

        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.stub = Path(temporary.name)
        for name, body in {"gh": GH_STUB, "sleep": "#!/bin/sh\n"}.items():
            (self.stub / name).write_text(body)
            (self.stub / name).chmod(0o755)

        digest = "sha256:" + "1" * 64
        self.answer("pulls", [pull()])
        self.answer("labels", "deploy-review\n")
        self.answer("events", [{
            "id": 99, "event": "labeled", "label": {"name": "deploy-review"},
            "created_at": "2026-01-01T01:00:00Z",
        }])
        self.answer("statuses", [{
            "id": 1, "context": "buildhound/review-deployed/pr-7", "state": "success",
            "updated_at": "2026-01-01T02:00:00Z", "creator": {"login": "github-actions[bot]"},
            "target_url": f"https://github.com/{REPOSITORY}/actions/runs/{RUN_ID}",
        }])
        self.answer("workflow", "55\n")
        self.answer("run", {
            "run_attempt": 1, "status": "completed", "conclusion": "success",
            "event": "pull_request_target", "workflow_id": 55,
            "repository": {"full_name": REPOSITORY}, "head_sha": HEAD_SHA,
            "head_branch": "feature", "created_at": "2026-01-01T01:30:00Z",
        })
        self.answer("proof", {
            "schema": 1, "repository": REPOSITORY, "pr": 7, "headSha": HEAD_SHA,
            "runId": RUN_ID, "runAttempt": 1, "attemptId": f"{RUN_ID}.1",
            "reviewRequestEventId": "99", "composeId": "c1", "deploymentId": "d1",
            "serverDigest": digest, "siteDigest": digest,
            "serverImage": f"{REGISTRY}/buildhound-server@{digest}",
            "siteImage": f"{REGISTRY}/buildhound-site@{digest}",
        })

    def answer(self, name, value, fails=False):
        text = value if isinstance(value, str) else json.dumps(value)
        (self.stub / name).write_text(text)
        if fails:
            (self.stub / f"{name}.exit").touch()

    def run_gate(self):
        output = self.stub / "output"
        output.write_text("")
        (self.stub / "calls").unlink(missing_ok=True)
        # -e without pipefail is what GitHub runs when a step sets no shell.
        result = subprocess.run(
            ["bash", "-e", "-c", self.script],
            env={
                **os.environ,
                "PATH": f"{self.stub}{os.pathsep}{os.environ['PATH']}",
                "STUB": str(self.stub),
                "GITHUB_OUTPUT": str(output),
                "GITHUB_REPOSITORY": REPOSITORY,
                "GITHUB_SHA": MERGE_SHA,
                "DEFAULT_BRANCH": "main",
                "IMAGE_REGISTRY_PREFIX": REGISTRY,
            },
            text=True, capture_output=True, check=False,
        )
        self.assertNotIn("unexpected gh call", result.stderr)
        self.log = result.stdout + result.stderr
        return result.returncode, output.read_text()

    def test_one_reviewed_pull_request_qualifies(self):
        self.assertEqual(self.run_gate(), QUALIFIED, self.log)

    def test_unrelated_pull_requests_are_ignored(self):
        self.answer("pulls", [pull(number=8, base={**pull()["base"], "ref": "other"}), pull()])
        self.assertEqual(self.run_gate(), QUALIFIED, self.log)

    def test_anything_but_one_qualifying_pull_request_is_rejected(self):
        one = json.dumps([pull()])
        fork = {**pull()["head"], "repo": {"full_name": "someone/fork"}}
        for name, answer in {
            "none": [],
            "two": [pull(), pull(number=8)],
            "fork": [pull(head=fork)],
            "unmerged": [pull(merged_at=None)],
            "other merge commit": [pull(merge_commit_sha="d" * 40)],
            "object": {"a": pull()},
            "empty": "",
            "truncated": one[:-1],
            "trailing garbage": one + "x",
            "empty document first": "[]" + one,
            "empty document last": one + "[]",
        }.items():
            with self.subTest(name):
                self.answer("pulls", answer)
                self.assertEqual(self.run_gate(), REJECTED, self.log)
                self.assertEqual((self.stub / "calls").read_text().strip(), "5")

    def test_association_lag_and_failed_calls_are_retried(self):
        self.answer("pulls.1", [])
        self.answer("pulls.2", "", fails=True)
        self.answer("pulls.3", "not json")
        self.assertEqual(self.run_gate(), QUALIFIED, self.log)
        self.assertEqual((self.stub / "calls").read_text().strip(), "4")

    def test_a_failed_call_never_qualifies(self):
        for name in ("pulls", "labels", "events", "statuses", "run"):
            with self.subTest(name):
                marker = self.stub / f"{name}.exit"
                marker.touch()
                code, output = self.run_gate()
                marker.unlink()
                if name == "pulls":  # retried, then a clean rejection
                    self.assertEqual((code, output), REJECTED, self.log)
                else:  # the job turns red instead of quietly skipping a release
                    self.assertNotEqual(code, 0, self.log)
                    self.assertEqual(output, "", self.log)

    def test_a_missing_label_is_rejected(self):
        self.answer("labels", "deploy-review-later\n")
        self.assertEqual(self.run_gate(), REJECTED, self.log)


if __name__ == "__main__":
    unittest.main()
