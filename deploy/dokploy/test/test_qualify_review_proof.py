import json
import re
import shutil
import subprocess
import unittest
from pathlib import Path


ROOT = Path(__file__).parents[3]
WORKFLOW = ROOT / ".github/workflows/deploy.yml"


class QualifyReviewProofTest(unittest.TestCase):
    def setUp(self):
        self.jq = shutil.which("jq")
        self.assertIsNotNone(self.jq, "jq is required to validate the workflow filter")
        workflow = WORKFLOW.read_text()
        match = re.search(
            r"# review-proof-validator:start\n"
            r"\s*jq -e -s .*?\n"
            r"\s*--arg review_request_event_id \"\$review_request_event_id\" '"
            r"(?P<filter>.*?)\n\s*' \"\$proof_file\" >/dev/null\n"
            r"\s*# review-proof-validator:end",
            workflow,
            re.DOTALL,
        )
        self.assertIsNotNone(match, "review proof validator markers or jq command changed")
        self.filter = match.group("filter")
        self.registry = "ghcr.io/buildhound"
        self.repository = "BuildHound/BuildHound"
        self.pr = 38
        self.sha = "a" * 40
        self.run_id = "123456"
        self.run_attempt = 2
        self.event_id = "987654"

    def proof(self):
        image_digest = "sha256:" + "1" * 64
        site_digest = "sha256:" + "2" * 64
        return {
            "schema": 1,
            "repository": self.repository,
            "pr": self.pr,
            "headSha": self.sha,
            "runId": self.run_id,
            "runAttempt": self.run_attempt,
            "attemptId": f"{self.run_id}.{self.run_attempt}",
            "reviewRequestEventId": self.event_id,
            "composeId": "compose_1",
            "deploymentId": "deployment_1",
            "serverDigest": image_digest,
            "siteDigest": site_digest,
            "serverImage": f"{self.registry}/buildhound-server@{image_digest}",
            "siteImage": f"{self.registry}/buildhound-site@{site_digest}",
        }

    def validate(self, *proofs):
        command = [
            self.jq, "-e", "-s",
            "--arg", "registry", self.registry,
            "--arg", "repository", self.repository,
            "--argjson", "pr", str(self.pr),
            "--arg", "sha", self.sha,
            "--arg", "run_id", self.run_id,
            "--argjson", "run_attempt", str(self.run_attempt),
            "--arg", "review_request_event_id", self.event_id,
            self.filter,
        ]
        return subprocess.run(
            command,
            input="".join(json.dumps(proof) + "\n" for proof in proofs),
            text=True,
            capture_output=True,
            check=False,
        )

    def test_embedded_validator_accepts_a_valid_proof(self):
        result = self.validate(self.proof())
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_embedded_validator_rejects_a_missing_or_duplicate_proof(self):
        for proofs in ((), (self.proof(), self.proof())):
            with self.subTest(count=len(proofs)):
                self.assertNotEqual(self.validate(*proofs).returncode, 0)

    def test_embedded_validator_rejects_any_mismatched_field(self):
        tampered = {
            "schema": 2,
            "repository": "someone/else",
            "pr": self.pr + 1,
            "headSha": "b" * 40,
            "runId": "1",
            "runAttempt": self.run_attempt + 1,
            "attemptId": f"{self.run_id}.9",
            "reviewRequestEventId": "1",
            "serverDigest": "sha256:" + "f" * 64,
            "siteDigest": "sha256:" + "f" * 64,
            "serverImage": f"{self.registry}/other@sha256:" + "1" * 64,
            "siteImage": f"{self.registry}/other@sha256:" + "2" * 64,
            "composeId": None,
            "deploymentId": [],
            "unknown": "extra",
        }
        for field, value in tampered.items():
            with self.subTest(field=field):
                self.assertNotEqual(self.validate({**self.proof(), field: value}).returncode, 0)

    def test_embedded_validator_rejects_malformed_deployment_identifiers(self):
        for field in ("composeId", "deploymentId"):
            for value in ("", "a/b", "a b", "id\n", "x" * 129):
                with self.subTest(field=field, value=value):
                    self.assertNotEqual(self.validate({**self.proof(), field: value}).returncode, 0)

    def test_embedded_validator_rejects_a_malformed_digest_that_matches_its_image(self):
        for image in ("server", "site"):
            for digest in ("latest", "sha256:" + "1" * 63, "sha256:" + "1" * 64 + "\n"):
                with self.subTest(image=image, digest=digest):
                    proof = {
                        **self.proof(),
                        f"{image}Digest": digest,
                        f"{image}Image": f"{self.registry}/buildhound-{image}@{digest}",
                    }
                    self.assertNotEqual(self.validate(proof).returncode, 0)

    def test_embedded_validator_rejects_the_retired_legacy_shape(self):
        # PR #38's proof predates these fields. Its one-off exception is gone (plan 112).
        legacy = self.proof()
        for field in ("reviewRequestEventId", "runAttempt", "serverDigest", "siteDigest"):
            del legacy[field]
        self.assertNotEqual(self.validate(legacy).returncode, 0)


if __name__ == "__main__":
    unittest.main()
