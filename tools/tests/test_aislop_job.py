"""Tests for the required aislop job of ci.yml: it runs `npm run check:aislop` on the commit that the changes job
selected, for every pull request. The verdict of PR CI Required on this job is tested in test_pr_ci_required.py."""
from pathlib import Path
import re
import unittest

try:
    import yaml
    HAVE_PYYAML = True
except ImportError:
    HAVE_PYYAML = False

PYYAML_REASON = (
    "requires PyYAML; see tools/README.md — install with "
    "`python3 -m venv target/docs-venv && target/docs-venv/bin/pip install -r docs/requirements.txt` "
    "(docs/requirements.txt pins PyYAML==6.0.2)"
)

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github" / "workflows"
CI = WORKFLOWS / "ci.yml"
BOOTSTRAP = ROOT / "scripts" / "aislop-check-bootstrap.mjs"
CHECKOUT = "actions/checkout@v5"
DOWNLOAD = "actions/download-artifact@v4"
VERIFY = "Check out the verified test merge"
SETUP_NODE = "actions/setup-node@v4"
VERIFY_BOOTSTRAP = "j5ik2o/ci/actions/aislop-bootstrap-verify@aislop-check-v12"
INSTALL = "npm ci"
CHECK = "Check aislop"
STEP_ORDER = [CHECKOUT, DOWNLOAD, VERIFY, SETUP_NODE, VERIFY_BOOTSTRAP, INSTALL, CHECK]
# Any other job key can skip the job (if), hide its failure (continue-on-error) or change its name (strategy).
JOB_KEYS = {"name", "needs", "runs-on", "timeout-minutes", "permissions", "steps"}
CANONICAL_TESTS = re.compile(r"test:aislop|aislop-check-bootstrap\.mjs\s+test\b")


def label(step):
    return step.get("name") or step.get("uses") or step.get("run")


def bootstrap_milliseconds(name):
    found = re.search(rf"^export const {name} = ([0-9_]+);", BOOTSTRAP.read_text(encoding="utf-8"), re.M)
    if not found:
        raise AssertionError(f"{BOOTSTRAP.name} does not export {name} as a number")
    return int(found.group(1))


@unittest.skipUnless(HAVE_PYYAML, PYYAML_REASON)
class AislopJobTests(unittest.TestCase):
    def setUp(self):
        self.ci = yaml.safe_load(CI.read_text())
        self.job = self.ci["jobs"].get("aislop")
        self.assertIsNotNone(self.job, "ci.yml has no aislop job yet")
        self.steps = self.job.get("steps") or []

    def step(self, name, job="aislop"):
        found = [s for s in self.ci["jobs"][job]["steps"] if label(s) == name]
        self.assertEqual(len(found), 1, f"the {job} job must have one step {name!r}")
        return found[0]

    def test_has_no_key_that_can_skip_soften_or_rename_the_job(self):
        self.assertEqual(set(self.job) - JOB_KEYS, set())
        self.assertEqual(self.job.get("name", "aislop"), "aislop")

    def test_runs_after_changes_on_ubuntu_with_read_access_only(self):
        needs = self.job.get("needs")
        self.assertEqual([needs] if isinstance(needs, str) else needs, ["changes"])
        self.assertEqual(self.job.get("runs-on"), "ubuntu-latest")
        self.assertEqual(self.job.get("permissions"), {"contents": "read"})

    def test_cuts_the_job_off_only_after_the_bootstrap_has_given_up(self):
        limit = self.job.get("timeout-minutes")
        self.assertIs(type(limit), int, f"timeout-minutes must be a whole number of minutes, not {limit!r}")
        bootstrap = bootstrap_milliseconds("RUN_TIMEOUT_MS") + bootstrap_milliseconds("TREE_KILL_GRACE_MS")
        self.assertGreater(limit * 60_000, bootstrap,
                           "the job would be cancelled before the bootstrap reports its own timeout")
        self.assertLess(limit, 360, "360 minutes is the limit that GitHub sets without timeout-minutes")

    def test_runs_exactly_the_designed_steps_in_order(self):
        self.assertEqual([label(s) for s in self.steps], STEP_ORDER)

    def test_checks_out_the_commit_of_the_changes_job_without_keeping_credentials(self):
        checkout = self.step(CHECKOUT)
        self.assertEqual(checkout, {"uses": CHECKOUT, "with": {
            "ref": "${{ needs.changes.outputs.checkout_ref }}",
            "fetch-depth": 0,
            "persist-credentials": False,
        }})
        # 0 == False in Python, so the comparison above accepts persist-credentials: 0.
        self.assertIs(checkout["with"]["persist-credentials"], False)

    def test_checks_out_the_test_merge_as_the_lint_job_does(self):
        for name in (DOWNLOAD, VERIFY):
            with self.subTest(step=name):
                self.assertEqual(self.step(name), self.step(name, job="lint"))

    def test_sets_up_node_as_the_quint_job_does(self):
        # Both jobs install the same package.json.
        self.assertEqual(self.step(SETUP_NODE), self.step(SETUP_NODE, job="quint"))

    def test_verifies_the_bootstrap_copy_and_pin_before_installing_dependencies(self):
        # The external verify action (j5ik2o/ci#52) must run right after setup-node
        # and before npm ci, with no keys (such as if or continue-on-error) that can
        # skip or soften it.
        self.assertEqual(self.step(VERIFY_BOOTSTRAP), {"uses": VERIFY_BOOTSTRAP})

    def test_installs_the_locked_dependencies_and_fails_when_that_fails(self):
        install = self.step(INSTALL)
        self.assertEqual(set(install) - {"name", "run", "id", "timeout-minutes"}, set())
        self.assertRegex(install.get("run", "").strip(), r"\Anpm ci(?: --[a-z][a-z0-9-]*(?:=[\w.-]+)?)*\Z")

    def test_runs_the_check_script_and_fails_when_it_fails(self):
        self.assertEqual(self.step(CHECK), {"name": CHECK, "run": "npm run check:aislop"})

    def test_runs_for_every_pull_request(self):
        # PyYAML reads the key `on` as the boolean True (YAML 1.1).
        triggers = self.ci[True]
        self.assertIn("pull_request", triggers)
        self.assertEqual(set(triggers["pull_request"] or {}) & {"paths", "paths-ignore"}, set())

    def test_no_workflow_runs_the_tests_of_the_canonical_checker(self):
        runs = [(path.name, job_id, step["run"])
                for path in sorted(WORKFLOWS.glob("*.y*ml"))
                for job_id, job in yaml.safe_load(path.read_text())["jobs"].items()
                for step in job.get("steps", []) if "run" in step]
        self.assertTrue(runs)
        for workflow, job_id, run in runs:
            with self.subTest(workflow=workflow, job=job_id):
                self.assertIsNone(CANONICAL_TESTS.search(run), run)


if __name__ == "__main__":
    unittest.main()
