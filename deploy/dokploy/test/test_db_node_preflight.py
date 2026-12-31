import os
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
CHECK = ROOT / "deploy" / "dokploy" / "verify-db-node.sh"


class DbNodePreflightTest(unittest.TestCase):
    def run_check(
        self, node_output: str, node_id: str = "node-1", role: str = ""
    ) -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as directory:
            docker = Path(directory) / "docker"
            docker.write_text(
                "#!/bin/sh\n"
                "[ \"$#\" -eq 6 ] && "
                "[ \"$1\" = node ] && [ \"$2\" = ls ] && "
                "[ \"$3\" = --filter ] && [ \"$4\" = \"node.label=role=$MOCK_ROLE\" ] && "
                "[ \"$5\" = --format ] && "
                "[ \"$6\" = '{{.ID}}|{{.Status}}|{{.Availability}}' ] || exit 64\n"
                "printf '%s' \"$MOCK_NODE_OUTPUT\"\n"
            )
            docker.chmod(0o755)
            environment = os.environ.copy()
            environment["PATH"] = f"{directory}:{environment['PATH']}"
            environment["MOCK_NODE_OUTPUT"] = node_output
            environment["MOCK_ROLE"] = role or "db"
            environment["BUILDHOUND_DB_NODE_ID"] = node_id
            environment.pop("BUILDHOUND_DB_ROLE", None)
            if role:
                environment["BUILDHOUND_DB_ROLE"] = role
            return subprocess.run(
                ["sh", str(CHECK)],
                env=environment,
                check=False,
                capture_output=True,
                text=True,
            )

    def test_accepts_the_configured_ready_active_node(self) -> None:
        result = self.run_check("node-1|Ready|Active\n")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("role=db on node-1", result.stdout)

    def test_accepts_one_of_several_nodes_with_the_configured_role(self) -> None:
        result = self.run_check(
            "node-1|Ready|Active\nnode-2|Down|Active\n", role="db-prod"
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("role=db-prod on node-1", result.stdout)

    def test_accepts_the_staging_database_server(self) -> None:
        result = self.run_check("node-1|Ready|Active\n", role="db-staging")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("role=db-staging on node-1", result.stdout)

    def test_rejects_a_node_without_the_label(self) -> None:
        for output in ("", "node-2|Ready|Active\n", "node-10|Ready|Active\n"):
            with self.subTest(output=output):
                result = self.run_check(output)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("node-1 is not a Swarm node labelled role=db", result.stderr)

    def test_rejects_the_role_of_an_application_node(self) -> None:
        for role in ("prod", "staging", "review"):
            with self.subTest(role=role):
                result = self.run_check("node-1|Ready|Active\n", role=role)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("must be db, db-prod or db-staging", result.stderr)

    def test_rejects_an_ineligible_node(self) -> None:
        for output in ("node-1|Down|Active\n", "node-1|Ready|Drain\n"):
            with self.subTest(output=output):
                result = self.run_check(output + "node-2|Ready|Active\n")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("expected Ready/Active", result.stderr)


if __name__ == "__main__":
    unittest.main()
