"""Tests for tools/quint-scheduled-steps.sh, the steps of the scheduled Quint check (#1038),
and for tools/quint-file-findings.sh, which files its results as issues (FileFindingsTests).

Design: docs/design/quint-scheduled.md, "入力と種", "結果の分け方", "issue" and "性質（テスト）".

`inputs` reads SEED, SAMPLES_FACTOR and SHA, writes `sha=`, `seed=` and `factor=` to
$GITHUB_OUTPUT, and first copies itself to $RUNNER_TEMP/quint-scheduled-steps.sh.

`classify` reads STATUS (the exit code of the check, empty when the step wrote none),
SPECS_OUTCOME and FINDINGS_DIR, writes `findings=`, `warnings=` and `broken=` (each
`true` or `false`) to $GITHUB_OUTPUT and exits 0. With broken=true it writes
$FINDINGS_DIR/broken.json as {"reasons": [...]}, one code per row of the table that
applies, creating FINDINGS_DIR when it is missing; with broken=false there is no
broken.json. The codes (named here, since the design names none):

  previous-step-failed      STATUS is empty and SPECS_OUTCOME is skipped
  timed-out-or-killed       STATUS is empty and SPECS_OUTCOME is anything else
  not-started               FINDINGS_DIR has no `started`
  errors                    errors.jsonl has a line
  exit-without-findings     STATUS is not 0, and neither findings.jsonl nor errors.jsonl has a line
  findings-with-exit-0      STATUS is 0, and findings.jsonl or errors.jsonl has a line
  unreadable-line           a .jsonl has a line that is not JSON or lacks a field it needs

A valid row carries every field that tools/quint-check-specs.sh writes: findings
kind, list, line, file, args, stable_args, name, output; warnings the same and reason,
count; errors file, message.
"""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import itertools
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

try:
    import yaml
except ImportError:
    yaml = None

ROOT = Path(__file__).resolve().parents[2]
STEPS = ROOT / "tools" / "quint-scheduled-steps.sh"
WORKFLOWS = ROOT / ".github" / "workflows"
SCHEDULED = WORKFLOWS / "quint-scheduled.yml"
WORKERS = 4
CLEARED_ENV = ("SEED", "SAMPLES_FACTOR", "SHA", "STATUS", "SPECS_OUTCOME", "FINDINGS_DIR", "GITHUB_OUTPUT",
               "GITHUB_STEP_SUMMARY", "RUNNER_TEMP", "FINDINGS", "WARNINGS", "BROKEN")

FINDING = {"kind": "invariant", "list": "specs/one/ci-runs.txt", "line": 3, "file": "specs/one/spec.qnt",
           "args": ["--invariant", "safety", "--max-samples", "30", "--max-steps", "5", "--seed", "0x1038"],
           "stable_args": ["--invariant", "safety", "--max-steps", "5"], "name": None, "output": "finding-1.out"}
WARNING = dict(FINDING, kind="witness", name="wA", reason=None, count=0, output="warning-1.out")
ERROR = {"file": "specs/one/ci-runs.txt", "message": "line 3: quint run failed (exit 1)"}
ROWS = {"findings": FINDING, "warnings": WARNING, "errors": ERROR}
UNREADABLE = '{"kind": "invariant", '

# The axes of classify: STATUS x SPECS_OUTCOME x started x the three .jsonl files.
STATUSES = ("", "0", "1")
OUTCOMES = ("success", "skipped", "failure")
STARTED = (True, False)
JSONL = ("none", "present", "unreadable")


def require_steps(test):
    test.assertTrue(STEPS.is_file(), f"{STEPS.relative_to(ROOT)} does not exist yet")


def clean_env(**env):
    full = {k: v for k, v in os.environ.items() if k not in CLEARED_ENV}
    full.update(env)
    return full


def scheduled_verdict(findings, broken, warnings):
    """Expected exit code, true classification results, and missing outputs for R-17."""
    results = {"FINDINGS": findings, "BROKEN": broken}
    reasons = [key.lower() for key, value in results.items() if value == "true"]
    missing = [key for key, value in results.items() if value == ""]
    if reasons or missing:
        return 1, reasons, missing
    return 0, ["warnings" if warnings == "true" else "ok"], []


@unittest.skipUnless(yaml is not None, "requires PyYAML==6.0.2 (as installed by tools-tests.yml)")
class ScheduledWorkflowTests(unittest.TestCase):
    """R-14 and R-17 exercise quint-scheduled.yml and its final bash step."""

    def setUp(self):
        self.assertTrue(SCHEDULED.is_file(), f"{SCHEDULED.relative_to(ROOT)} does not exist yet")
        self.workflow = yaml.safe_load(SCHEDULED.read_text())

    def step(self, job, **fields):
        steps = self.workflow["jobs"][job]["steps"]
        matches = [step for step in steps if all(step.get(key) == value for key, value in fields.items())]
        self.assertEqual(len(matches), 1, f"Expected one step in {job} with {fields}")
        return matches[0]

    def assert_condition(self, job_or_step, expected):
        condition = job_or_step["if"].strip()
        if condition.startswith("${{") and condition.endswith("}}"):
            condition = condition[3:-2]
        self.assertEqual(" ".join(condition.split()), expected)

    def test_only_runs_on_the_weekly_schedule_or_manual_dispatch(self):
        # PyYAML SafeLoader uses YAML 1.1 and recognizes an unquoted `on` as True.
        triggers = self.workflow.get("on", self.workflow.get(True))
        self.assertEqual(set(triggers), {"schedule", "workflow_dispatch"})
        self.assertEqual(triggers["schedule"], [{"cron": "41 19 * * 6"}])
        inputs = triggers["workflow_dispatch"]["inputs"]
        self.assertEqual(set(inputs), {"seed", "samples_factor", "sha"})
        for key in ("seed", "sha"):
            with self.subTest(input=key):
                self.assertEqual(inputs[key]["type"], "string")
                self.assertEqual(inputs[key]["default"], "")
        factor = inputs["samples_factor"]
        self.assertEqual(factor["type"], "choice")
        self.assertEqual(factor["options"], ["1", "2", "3", "4", "5"])
        self.assertEqual(factor["default"], "3")
        for key, value in inputs.items():
            self.assertIs(value.get("required", False), False, key)

    def test_queues_runs_by_ref_without_cancelling_in_progress(self):
        self.assertEqual(self.workflow["concurrency"], {
            "group": "quint-scheduled-${{ github.ref }}",
            "cancel-in-progress": False,
        })
        self.assertIs(self.workflow["concurrency"]["cancel-in-progress"], False)

    def test_limits_permissions_and_guards_both_jobs_against_forks(self):
        self.assertEqual(self.workflow["permissions"], {})
        jobs = self.workflow["jobs"]
        self.assertEqual(set(jobs), {"check", "report"})
        repository_guard = "github.repository == 'j5ik2o/pekko-persistence-dynamodb'"
        self.assert_condition(jobs["check"], repository_guard)
        self.assert_condition(jobs["report"], f"always() && {repository_guard}")
        self.assertEqual(jobs["check"]["permissions"], {"contents": "read"})
        self.assertEqual(jobs["report"]["permissions"], {"contents": "read", "issues": "write"})
        self.assertIn(jobs["report"]["needs"], ("check", ["check"]))

    def test_uses_the_trigger_sha_without_persisting_checkout_credentials(self):
        for job in ("check", "report"):
            with self.subTest(job=job):
                checkout = self.step(job, uses="actions/checkout@v5")["with"]
                self.assertEqual(checkout["ref"], "${{ github.sha }}")
                self.assertIs(checkout["persist-credentials"], False)
                if job == "check":
                    self.assertEqual(checkout["fetch-depth"], 0)

    def test_passes_dispatch_inputs_as_environment_variables(self):
        inputs = self.step("check", name="Inputs")
        self.assertEqual(inputs["id"], "inputs")
        self.assertEqual(inputs["env"], {
            "SEED": "${{ inputs.seed || '' }}",
            "SAMPLES_FACTOR": "${{ inputs.samples_factor || '3' }}",
            "SHA": "${{ inputs.sha || '' }}",
        })
        for job, config in self.workflow["jobs"].items():
            for step in config["steps"]:
                with self.subTest(job=job, step=step.get("name", step.get("uses"))):
                    self.assertNotIn("${{", step.get("run", ""))

    def test_only_passes_the_token_to_fetch_and_filing_and_only_files_breakage_on_schedule(self):
        report_steps = self.workflow["jobs"]["report"]["steps"]
        reporters = [step for step in report_steps if step.get("run", "").strip() == "bash tools/quint-file-findings.sh"]
        self.assertEqual(len(reporters), 1, "Expected one step to run tools/quint-file-findings.sh")
        reporter = reporters[0]
        fetch = self.step("check", name="Fetch the Rust evaluator")
        self.assertEqual(reporter["env"]["BROKEN_EVENTS"], "schedule")
        self.assertNotIn("GH_TOKEN", self.workflow.get("env", {}))
        steps_with_token = []
        for job in self.workflow["jobs"].values():
            self.assertNotIn("GH_TOKEN", job.get("env", {}))
            steps_with_token.extend(step for step in job["steps"] if "GH_TOKEN" in step.get("env", {}))
        self.assertCountEqual(steps_with_token, [fetch, reporter])
        for step in (fetch, reporter):
            self.assertEqual(step["env"]["GH_TOKEN"], "${{ github.token }}")

    def test_fails_report_on_missing_artifact_when_findings_or_warnings_are_known(self):
        download = self.step("report", uses="actions/download-artifact@v4")
        reporter = self.step("report", name="File the findings as issues")
        steps = self.workflow["jobs"]["report"]["steps"]
        self.assertLess(steps.index(download), steps.index(reporter))
        self.assertNotIn("if", reporter, "Filing should use the default success() condition")
        self.assertEqual(reporter["env"]["FINDINGS"], "${{ needs.check.outputs.findings }}")
        self.assertEqual(reporter["env"]["WARNINGS"], "${{ needs.check.outputs.warnings }}")
        self.assertEqual(reporter["env"]["BROKEN"], "${{ needs.check.outputs.broken }}")
        self.assertEqual(download["with"]["path"], reporter["env"]["FINDINGS_DIR"])
        # GitHub ignores continue-on-error on success. On failure it must allow
        # filing only when neither output says there is a result to retrieve.
        condition = " ".join(str(download.get("continue-on-error", False)).split())
        self.assertEqual(
            condition,
            "${{ needs.check.outputs.findings != 'true' && needs.check.outputs.warnings != 'true' }}",
        )

    def test_leaves_time_to_classify_upload_and_fail_after_a_timed_out_check(self):
        jobs = self.workflow["jobs"]
        self.assertEqual(jobs["check"]["timeout-minutes"], 65)
        self.assertEqual(jobs["report"]["timeout-minutes"], 10)
        specs = self.step("check", id="specs")
        self.assertEqual(specs["timeout-minutes"], 55)
        classify = self.step("check", id="classify")
        upload = self.step("check", uses="actions/upload-artifact@v4")
        verdict = self.step("check", name="Fail on findings or broken")
        for step in (classify, upload, verdict):
            with self.subTest(step=step.get("name", step.get("uses"))):
                self.assert_condition(step, "always()")
        order = [jobs["check"]["steps"].index(step) for step in (specs, classify, upload, verdict)]
        self.assertEqual(order, sorted(order))
        self.assertIs(specs.get("continue-on-error", False), False)
        self.assertIs(verdict.get("continue-on-error", False), False)

    def test_copies_node_setup_npm_and_the_consecutive_evaluator_steps_from_ci(self):
        ci = yaml.safe_load((WORKFLOWS / "ci.yml").read_text())["jobs"]["quint"]["steps"]
        scheduled = self.workflow["jobs"]["check"]["steps"]

        def evaluator_steps(steps):
            first = next(i for i, step in enumerate(steps) if step.get("name") == "Rust evaluator version")
            last = next(i for i, step in enumerate(steps) if step.get("name") == "Check the Rust evaluator")
            return steps[first:last + 1]

        self.step("check", name="Rust evaluator version")
        self.step("check", name="Check the Rust evaluator")
        self.assertEqual(evaluator_steps(scheduled), evaluator_steps(ci))
        for key, value in (("uses", "actions/setup-node@v4"), ("name", "npm ci")):
            with self.subTest(step=value):
                self.assertEqual(self.step("check", **{key: value}), next(step for step in ci if step.get(key) == value))

    def test_verdict_exits_and_reports_reasons_for_all_18_classifications(self):
        step = self.step("check", name="Fail on findings or broken")
        for key in ("FINDINGS", "BROKEN", "WARNINGS"):
            self.assertEqual(step["env"][key], "${{ steps.classify.outputs." + key.lower() + " }}")
        self.assertNotIn("${{", step["run"])
        flags = ("true", "false", "")
        for findings, broken, warnings in itertools.product(flags, flags, ("true", "false")):
            with self.subTest(findings=findings, broken=broken, warnings=warnings):
                code, reasons, missing = scheduled_verdict(findings, broken, warnings)
                with tempfile.TemporaryDirectory() as temp:
                    summary = Path(temp) / "summary"
                    result = subprocess.run(
                        ["bash", "-e", "-c", step["run"]], cwd=temp, timeout=10, text=True,
                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                        env={"PATH": os.defpath, "FINDINGS": findings, "BROKEN": broken, "WARNINGS": warnings,
                             "GITHUB_STEP_SUMMARY": str(summary)},
                    )
                    self.assertEqual(result.returncode, code, result.stdout)
                    self.assertTrue(summary.is_file(), f"No job summary\n{result.stdout}")
                    for destination, content in (("log", result.stdout), ("summary", summary.read_text())):
                        with self.subTest(destination=destination):
                            self.assert_verdict_reasons(content, reasons, missing)

    def assert_verdict_reasons(self, content, reasons, missing):
        # Allow prose, annotations, and Result lines. A missing output's label
        # does not itself report a finding or a broken check.
        verdict = content.lower().replace("`", "")
        absence = r"(?:missing|empty|absent|unset|unavailable|not (?:set|reported|available))"
        flags = [key.lower() for key in missing]
        if len(flags) == 2:
            separator = r"(?:\s*,\s*|\s+and\s+|\s*/\s*)"
            pair = rf"(?:findings{separator}broken|broken{separator}findings)"
            if re.search(self.missing_output_pattern(absence, pair), verdict):
                flags = []
        for flag in flags:
            mention = self.missing_output_pattern(absence, flag)
            self.assertRegex(verdict, mention)
            verdict = re.sub(mention, "", verdict)
        words = {
            "findings": r"\b(?:findings?|violations?|counterexamples?)\b",
            "broken": r"\b(?:broken|breakage)\b",
            "warnings": r"\b(?:warnings?|warned)\b",
            "ok": r"\b(?:ok|clean|pass(?:ed)?|success(?:ful)?|no (?:issues|findings|violations))\b",
        }
        for reason in reasons:
            positive = words[reason]
            if reason != "ok":
                positive = rf"(?<!no )(?<!not ){positive}(?!\s*(?:[:=]\s*)?false\b)"
            self.assertRegex(verdict, positive)

    def missing_output_pattern(self, absence, flag):
        return (rf"\b{absence}(?: (?:classify|classification|outputs?|for|the))*[ :]+{flag}\b"
                rf"|\b{flag}(?: (?:outputs?|are|were|is|was))*[ :=<]+{absence}\b"
                rf"|\bno\s+{flag}\s+outputs?\b")


def read_output(path):
    values = {}
    if path.exists():
        for line in path.read_text().splitlines():
            key, _, value = line.partition("=")
            values.setdefault(key, []).append(value)
    return values


def write_findings_dir(directory, started, files):
    """files maps findings/warnings/errors to none, present (one valid row) or
    unreadable (one valid row and one line that is not JSON)."""
    directory.mkdir(parents=True, exist_ok=True)
    if started:
        (directory / "started").write_text("format=1\nseed=0x1038\nfactor=3\n")
    for name, state in files.items():
        if state == "none":
            continue
        lines = [json.dumps(ROWS[name])] + ([UNREADABLE] if state == "unreadable" else [])
        (directory / f"{name}.jsonl").write_text("\n".join(lines) + "\n")
        if name != "errors":
            (directory / ROWS[name]["output"]).write_text("[violation] Found an issue\n")


def expected_classify(status, outcome, started, findings, warnings, errors):
    """The classify table of 結果の分け方, row by row: (findings, warnings, broken reasons)."""
    reasons = set()
    if status == "":
        reasons.add("previous-step-failed" if outcome == "skipped" else "timed-out-or-killed")
    if not started:
        reasons.add("not-started")
    if errors != "none":
        reasons.add("errors")
    if status not in ("", "0") and findings == "none" and errors == "none":
        reasons.add("exit-without-findings")
    if status == "0" and (findings != "none" or errors != "none"):
        reasons.add("findings-with-exit-0")
    if "unreadable" in (findings, warnings, errors):
        reasons.add("unreadable-line")
    return findings != "none", warnings != "none", reasons


def run_classify(directory, status, outcome):
    """Runs classify on directory; returns (exit, output, GITHUB_OUTPUT values, broken.json or None)."""
    github_output = directory.parent / f"{directory.name}.github-output"
    github_output.unlink(missing_ok=True)
    result = subprocess.run(["bash", str(STEPS), "classify"], cwd=directory.parent, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True,
                            env=clean_env(STATUS=status, SPECS_OUTCOME=outcome, FINDINGS_DIR=str(directory),
                                          GITHUB_OUTPUT=str(github_output),
                                          GITHUB_STEP_SUMMARY=str(directory.parent / f"{directory.name}.step-summary")))
    broken = directory / "broken.json"
    return (result.returncode, result.stdout, read_output(github_output),
            json.loads(broken.read_text()) if broken.exists() else None)


def classify_combinations():
    return list(itertools.product(STATUSES, OUTCOMES, STARTED, JSONL, JSONL, JSONL))


class ClassifyTests(unittest.TestCase):
    """R-5: classify over every combination of the table."""

    def assert_classified(self, result, expected, context):
        exit_code, output, values, broken = result
        findings, warnings, reasons = expected
        self.assertEqual(exit_code, 0, f"{context}\n{output}")
        self.assertEqual(values.get("findings"), ["true" if findings else "false"], context)
        self.assertEqual(values.get("warnings"), ["true" if warnings else "false"], context)
        self.assertEqual(values.get("broken"), ["true" if reasons else "false"], context)
        if reasons:
            self.assertIsNotNone(broken, f"{context}: broken=true needs broken.json")
            self.assertEqual(sorted(broken.get("reasons", [])), sorted(reasons), context)
        else:
            self.assertIsNone(broken, f"{context}: broken=false must not leave broken.json")

    def test_classifies_every_combination(self):
        require_steps(self)
        combos = classify_combinations()
        with tempfile.TemporaryDirectory() as temp:
            def run(indexed):
                i, (status, outcome, started, f, w, e) = indexed
                directory = Path(temp) / f"c{i}"
                write_findings_dir(directory, started, {"findings": f, "warnings": w, "errors": e})
                return run_classify(directory, status, outcome)
            with ThreadPoolExecutor(max_workers=WORKERS) as pool:
                results = list(pool.map(run, enumerate(combos)))
        self.assertEqual(len(combos), 486)
        for combo, result in zip(combos, results):
            status, outcome, started, f, w, e = combo
            with self.subTest(status=status, outcome=outcome, started=started, findings=f, warnings=w, errors=e):
                self.assert_classified(result, expected_classify(*combo), f"combination {combo}")

    def test_creates_the_findings_directory_when_an_earlier_step_failed(self):
        require_steps(self)
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp) / "quint-findings"
            for status, outcome in (("", "skipped"), ("", "success")):
                with self.subTest(status=status, outcome=outcome):
                    result = run_classify(directory, status, outcome)
                    expected = (False, False, {"previous-step-failed" if outcome == "skipped" else "timed-out-or-killed",
                                               "not-started"})
                    self.assert_classified(result, expected, f"no {directory.name}")
                    (directory / "broken.json").unlink()

    def test_counts_a_row_without_its_fields_as_unreadable(self):
        require_steps(self)
        with tempfile.TemporaryDirectory() as temp:
            for name in ("findings", "warnings", "errors"):
                with self.subTest(file=name):
                    directory = Path(temp) / name
                    write_findings_dir(directory, True, {})
                    (directory / f"{name}.jsonl").write_text("{}\n")
                    status = "0" if name == "warnings" else "1"
                    _, _, values, broken = run_classify(directory, status, "success")
                    self.assertEqual(values.get("broken"), ["true"])
                    self.assertIn("unreadable-line", (broken or {}).get("reasons", []))


class InputsTests(unittest.TestCase):
    """R-5: inputs over SEED (empty, valid, malformed) x SAMPLES_FACTOR (empty, 3, malformed)
    x SHA (empty, an ancestor of HEAD, malformed, a commit that is not an ancestor)."""

    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.origin = Path(cls.temp.name) / "origin"
        git = cls.git_in(cls.origin)
        cls.origin.mkdir()
        git("init", "-q", "-b", "main")
        for name in ("first", "second"):
            (cls.origin / f"{name}.txt").write_text(name)
            git("add", ".")
            git("commit", "-q", "-m", name)
        cls.ancestor = git("rev-parse", "HEAD~1")
        cls.head = git("rev-parse", "HEAD")
        git("checkout", "-q", "-b", "side", cls.ancestor)
        (cls.origin / "side.txt").write_text("side")
        git("add", ".")
        git("commit", "-q", "-m", "side")
        cls.not_ancestor = git("rev-parse", "HEAD")
        git("checkout", "-q", "main")

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    @staticmethod
    def git_in(directory):
        env = clean_env(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1", GIT_AUTHOR_NAME="t",
                        GIT_AUTHOR_EMAIL="t@example.invalid", GIT_COMMITTER_NAME="t",
                        GIT_COMMITTER_EMAIL="t@example.invalid")

        def git(*args):
            return subprocess.run(["git", "-c", "commit.gpgsign=false", *args], cwd=directory, env=env,
                                  check=True, capture_output=True, text=True).stdout.strip()
        return git

    def run_inputs(self, index, seed, factor, sha):
        work = Path(self.temp.name) / f"w{index}"
        subprocess.run(["git", "clone", "-q", str(self.origin), str(work / "repo")], check=True,
                       capture_output=True, env=clean_env(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1"))
        (work / "runner").mkdir()
        output = work / "github-output"
        result = subprocess.run(["bash", str(STEPS), "inputs"], cwd=work / "repo", stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True,
                                env=clean_env(SEED=seed, SAMPLES_FACTOR=factor, SHA=sha, GITHUB_OUTPUT=str(output),
                                              GITHUB_STEP_SUMMARY=str(work / "step-summary"),
                                              RUNNER_TEMP=str(work / "runner"), GIT_CONFIG_GLOBAL=os.devnull,
                                              GIT_CONFIG_NOSYSTEM="1"))
        head = self.git_in(work / "repo")("rev-parse", "HEAD")
        copy = work / "runner" / "quint-scheduled-steps.sh"
        return result.returncode, result.stdout, read_output(output), head, copy.read_bytes() if copy.exists() else None

    def test_checks_every_combination_of_the_inputs(self):
        require_steps(self)
        seeds = {"empty": "", "valid": "0x1038", "malformed": "abc"}
        factors = {"empty": "", "valid": "3", "malformed": "6"}
        shas = {"empty": "", "ancestor": self.ancestor, "malformed": self.ancestor[:12], "not-ancestor": self.not_ancestor}
        combos = list(itertools.product(seeds, factors, shas))
        self.assertEqual(len(combos), 36)
        with ThreadPoolExecutor(max_workers=WORKERS) as pool:
            results = list(pool.map(lambda ic: self.run_inputs(ic[0], seeds[ic[1][0]], factors[ic[1][1]], shas[ic[1][2]]),
                                    enumerate(combos)))
        script = STEPS.read_bytes()
        for (seed, factor, sha), (exit_code, output, values, head, copy) in zip(combos, results):
            with self.subTest(seed=seed, factor=factor, sha=sha):
                ok = seed in ("empty", "valid") and factor == "valid" and sha in ("empty", "ancestor")
                if not ok:
                    self.assertEqual(exit_code, 1, output)
                    self.assertIn("::error::", output)
                    continue
                self.assertEqual(exit_code, 0, output)
                expected_sha = self.ancestor if sha == "ancestor" else self.head
                self.assertEqual(head, expected_sha, "HEAD must be the SHA that was asked for")
                self.assertEqual(values.get("sha"), [expected_sha])
                self.assertEqual(values.get("factor"), ["3"])
                self.assertEqual(len(values.get("seed", [])), 1, values)
                if seed == "valid":
                    self.assertEqual(values["seed"], ["0x1038"])
                else:
                    self.assertRegex(values["seed"][0], r"^0x[0-9a-f]{1,16}$")
                self.assertEqual(copy, script, "inputs must copy itself to $RUNNER_TEMP")

    def test_accepts_every_factor_from_1_to_5(self):
        require_steps(self)
        for i, factor in enumerate("12345"):
            with self.subTest(factor=factor):
                exit_code, output, values, _, _ = self.run_inputs(100 + i, "0x7", factor, "")
                self.assertEqual(exit_code, 0, output)
                self.assertEqual(values.get("factor"), [factor])


FILE_FINDINGS = ROOT / "tools" / "quint-file-findings.sh"
LABELS = {"finding": "quint-scheduled", "warning": "quint-scheduled-warning", "broken": "quint-scheduled-broken"}
MARKER = re.compile(r"<!-- quint-scheduled key=([0-9a-f]{16}) -->")
BODY_LIMIT = 65_536
# The color and description of each label, the same on every run.
LABEL_SETTINGS = {"quint-scheduled": ("d73a4a", "Quint scheduled check found a violation"),
                  "quint-scheduled-warning": ("fbca04", "Quint scheduled check warning"),
                  "quint-scheduled-broken": ("5319e7", "Quint scheduled check could not run")}
FILING_ENV = ("EVENT", "REF", "RUN_URL", "SHA", "SEED", "FACTOR", "CHECK_RESULT", "BROKEN_EVENTS", "GH_TOKEN",
              "GITHUB_TOKEN", "GH_REPO", "GH_HOST", "GH_CONFIG_DIR")
FAILING_COMMANDS = ("label create", "issue list", "api", "issue create", "issue comment")

# A stateful gh for quint-file-findings.sh. It keeps labels and issues in gh-state.json next to
# itself, records every call in gh-calls.jsonl, and fails every call of a command listed in the
# state's "fail" (the first two words, or "api" for any gh api). It serves gh label create,
# gh issue list (only with --json; --jq runs jq -r), gh issue create and gh issue comment, with
# the bodies only through --body-file, as the design asks. Anything else fails, as gh would
# when the API fails.
FAKE_GH = r'''#!/usr/bin/env python3
import json, os, subprocess, sys

HERE = os.path.dirname(os.path.realpath(__file__))
STATE = os.path.join(HERE, "gh-state.json")
CALLS = os.path.join(HERE, "gh-calls.jsonl")
args = sys.argv[1:]
with open(CALLS, "a") as f:
    f.write(json.dumps(args) + "\n")
with open(STATE) as f:
    state = json.load(f)
command = "api" if args[:1] == ["api"] else " ".join(args[:2])


def die(message, code=1):
    print(f"fake gh: {message}", file=sys.stderr)
    sys.exit(code)


def save():
    with open(STATE, "w") as f:
        json.dump(state, f)


def parse(rest, values, flags):
    opts, positional, i = {}, [], 0
    while i < len(rest):
        arg = rest[i]
        key, value = (arg.split("=", 1) if arg.startswith("--") and "=" in arg else (arg, None))
        if key in values:
            if value is None:
                i += 1
                if i >= len(rest):
                    die(f"{key} needs a value", 2)
                value = rest[i]
            opts.setdefault(values[key], []).append(value)
        elif key in flags:
            opts[flags[key]] = True
        elif arg.startswith("-"):
            die(f"unsupported option {arg} for gh {command}", 2)
        else:
            positional.append(arg)
        i += 1
    return opts, positional


def labels_of(opts):
    return [name for value in opts.get("label", []) for name in value.split(",") if name]


def body_of(opts):
    if "body" in opts:
        die("pass the body with --body-file", 2)
    if "body_file" not in opts:
        die("--body-file is required", 2)
    path = opts["body_file"][-1]
    if path == "-":
        return sys.stdin.read()
    with open(path) as f:
        return f.read()


def url(number):
    return f"https://github.com/owner/repo/issues/{number}"


if command in state.get("fail", []):
    die(f"gh {command} failed")
REPO = {"--repo": "repo", "-R": "repo"}
BODY = {"--body-file": "body_file", "-F": "body_file", "--body": "body", "-b": "body"}
if command == "label create":
    opts, names = parse(args[2:], {**REPO, "--color": "color", "-c": "color", "--description": "description",
                                   "-d": "description"}, {"--force": "force", "-f": "force"})
    if len(names) != 1:
        die("label create takes one name", 2)
    if names[0] in state["labels"] and not opts.get("force"):
        die(f"label {names[0]} already exists")
    if names[0] not in state["labels"]:
        state["labels"].append(names[0])
    save()
elif command == "issue list":
    opts, rest = parse(args[2:], {**REPO, "--label": "label", "-l": "label", "--state": "state", "-s": "state",
                                  "--limit": "limit", "-L": "limit", "--json": "json", "--jq": "jq", "-q": "jq"}, {})
    if rest or "json" not in opts:
        die("the fake lists issues only with --json", 2)
    wanted = labels_of(opts)
    which = opts.get("state", ["open"])[-1]
    limit = int(opts.get("limit", ["30"])[-1])
    issues = [i for i in sorted(state["issues"], key=lambda i: -i["number"])
              if all(name in i["labels"] for name in wanted) and (which == "all" or i["state"] == which.upper())]

    def field(issue, name):
        if name == "labels":
            return [{"name": n} for n in issue["labels"]]
        if name == "comments":
            return [{"body": c} for c in issue["comments"]]
        if name == "url":
            return url(issue["number"])
        if name in ("number", "state", "title", "body", "closedAt", "createdAt"):
            return issue[name]
        die(f"unsupported field {name}", 2)
    text = json.dumps([{name: field(i, name) for name in opts["json"][-1].split(",")} for i in issues[:limit]])
    if "jq" in opts:
        result = subprocess.run(["jq", "-r", opts["jq"][-1]], input=text, capture_output=True, text=True)
        sys.stdout.write(result.stdout)
        sys.stderr.write(result.stderr)
        sys.exit(result.returncode)
    print(text)
elif command == "issue create":
    opts, rest = parse(args[2:], {**REPO, **BODY, "--title": "title", "-t": "title", "--label": "label",
                                  "-l": "label"}, {})
    if rest or "title" not in opts:
        die("issue create needs --title", 2)
    for name in labels_of(opts):
        if name not in state["labels"]:
            die(f"could not add label: '{name}' not found")
    number = state["next"]
    state["next"] += 1
    state["issues"].append({"number": number, "state": "OPEN", "title": opts["title"][-1], "body": body_of(opts),
                            "labels": labels_of(opts), "closedAt": None, "createdAt": "2026-11-29T00:00:00Z",
                            "comments": [], "created": True})
    save()
    print(url(number))
elif command == "issue comment":
    opts, rest = parse(args[2:], {**REPO, **BODY}, {})
    if len(rest) != 1:
        die("issue comment takes one issue", 2)
    ref = rest[0].rstrip("/").rsplit("/", 1)[-1].lstrip("#")
    issue = next((i for i in state["issues"] if str(i["number"]) == ref), None)
    if issue is None:
        die(f"no issue {rest[0]}")
    issue["comments"].append(body_of(opts))
    save()
    print(url(issue["number"]) + "#issuecomment-1")
else:
    die(f"the fake does not serve gh {' '.join(args[:2])}")
'''


def require_file_findings(test):
    test.assertTrue(FILE_FINDINGS.is_file(), f"{FILE_FINDINGS.relative_to(ROOT)} does not exist yet")


def fake_token():
    """A made-up token, put together at run time."""
    return "-".join(["fake", "gh", "Zq24Zq", "token"])


def fake_sha(word):
    return hashlib.sha1(word.encode()).hexdigest()


def counterexample(tag, lines=80, width=0, ticks=4):
    """An output of a violating quint run in the order of quint 0.32.0: the trace (unique lines, one
    with a run of ticks backticks) comes before [violation]."""
    trace = [f"cex-{tag}-{i:03d}" + ("x" * width) for i in range(1, lines + 1)]
    trace[4] += " " + "`" * ticks
    return "\n".join(["An example execution:", *trace, "[violation] Found an issue (1ms at 10 traces/second).",
                      "Use --seed=0x1 --backend=rust to reproduce.", "error: Invariant violated"]) + "\n"


INVARIANT_ROW = dict(FINDING)
TEST_ROW = {"kind": "test", "list": "specs/one/ci-runs.txt", "line": 0, "file": "specs/one/spec_test.qnt",
            "args": ["--main", "spec_test", "--seed", "0x1038", "--max-samples", "30000"],
            "stable_args": ["--main", "spec_test"], "name": "tFails", "output": "finding-2.out"}
WITNESS_ROW = dict(WARNING)
CONTROL_ROW = dict(FINDING, kind="control", name=None, reason="no-violation", count=None, output="warning-2.out")
# kind: (the label's kind, the rows of findings.jsonl, the rows of warnings.jsonl, whether check was broken)
FILED_KINDS = {"invariant": ("finding", [INVARIANT_ROW], [], False), "test": ("finding", [TEST_ROW], [], False),
               "witness": ("warning", [], [WITNESS_ROW], False), "control": ("warning", [], [CONTROL_ROW], False),
               "broken": ("broken", [], [], True)}


def issue(number, key, kind, state="OPEN", closed_at=None, comments=()):
    return {"number": number, "state": state, "title": f"issue {number}", "labels": [LABELS[kind]],
            "body": f"Earlier issue.\n\n<!-- quint-scheduled key={key} -->\n", "closedAt": closed_at,
            "createdAt": "2026-11-01T00:00:00Z", "comments": list(comments)}


def option_values(call, *names):
    values = []
    for i, arg in enumerate(call):
        for name in names:
            if arg == name and i + 1 < len(call):
                values.append(call[i + 1])
            elif arg.startswith(name + "="):
                values.append(arg.split("=", 1)[1])
    return values


def run_file_findings(work, findings=(), warnings=(), broken="false", reasons=None, artifact=True, issues=(),
                      fail=(), event="schedule", ref="refs/heads/main", seed="0x1038", factor="3",
                      check_result="failure", outputs=None, token=None):
    """Runs tools/quint-file-findings.sh in work with the fake gh; returns (exit, output, state, calls).
    A row given as a string is written to its .jsonl as it is, with no output file. With artifact=False there is no FINDINGS_DIR and the outputs of check are empty, as when check
    stopped as a whole."""
    work.mkdir(parents=True)
    bin_dir = work / "bin"
    bin_dir.mkdir()
    gh = bin_dir / "gh"
    gh.write_text(FAKE_GH)
    gh.chmod(0o755)
    (bin_dir / "gh-state.json").write_text(json.dumps({"next": 100, "labels": [], "fail": list(fail),
                                                       "issues": [dict(i) for i in issues]}))
    directory = work / "quint-findings"
    if artifact:
        directory.mkdir()
        (directory / "started").write_text(f"format=1\nseed={seed}\nfactor={factor}\n")
        for name, rows in (("findings", findings), ("warnings", warnings)):
            if rows:
                (directory / f"{name}.jsonl").write_text(
                    "".join((r if isinstance(r, str) else json.dumps(r)) + "\n" for r in rows))
        for row in (r for r in (*findings, *warnings) if not isinstance(r, str)):
            text = (outputs or {}).get(row["output"]) or counterexample(row["output"].split(".")[0])
            (directory / row["output"]).write_text(text)
        if reasons is not None:
            (directory / "broken.json").write_text(json.dumps({"reasons": reasons}))
        if "errors" in (reasons or []):
            (directory / "errors.jsonl").write_text(json.dumps(ERROR) + "\n")
    flag = (lambda rows: ("true" if rows else "false") if artifact else "")
    env = {k: v for k, v in clean_env().items() if k not in FILING_ENV}
    env.update(PATH=f"{bin_dir}{os.pathsep}{os.environ['PATH']}", EVENT=event, REF=ref,
               RUN_URL="https://github.com/owner/repo/actions/runs/1038", SHA=fake_sha("checked"), SEED=seed,
               FACTOR=factor, CHECK_RESULT=check_result, FINDINGS=flag(findings), WARNINGS=flag(warnings),
               BROKEN=broken, BROKEN_EVENTS="schedule", GH_TOKEN=token or fake_token(),
               FINDINGS_DIR=str(directory), GITHUB_STEP_SUMMARY=str(work / "step-summary"))
    result = subprocess.run(["bash", str(FILE_FINDINGS)], cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, env=env)
    state = json.loads((bin_dir / "gh-state.json").read_text())
    calls_file = bin_dir / "gh-calls.jsonl"
    calls = [json.loads(line) for line in calls_file.read_text().splitlines()] if calls_file.exists() else []
    return result.returncode, result.stdout, state, calls


def created(state):
    return [i for i in state["issues"] if i.get("created")]


def keys_in(text):
    return MARKER.findall(text)


def filing_args(kind, **overrides):
    _, findings, warnings, broken = FILED_KINDS[kind]
    args = dict(findings=findings, warnings=warnings)
    if broken:
        args.update(broken="true", reasons=["errors"])
    args.update(overrides)
    return args


class FileFindingsTests(unittest.TestCase):
    """R-13: tools/quint-file-findings.sh files findings, warnings and a broken check as issues.

    It reads EVENT, REF, RUN_URL, SHA, SEED, FACTOR, CHECK_RESULT, FINDINGS, WARNINGS, BROKEN
    (the outputs of check, empty when check stopped as a whole), BROKEN_EVENTS, GH_TOKEN, and
    FINDINGS_DIR (named here: the directory of the artifact quint-findings, missing when there is
    no artifact). It exits 0 unless gh fails or an output holds the token. A row of findings.jsonl
    or warnings.jsonl that is not JSON is skipped with one `::warning::` line; the other rows and
    the broken check are still filed. Each label is created with --force and its fixed --color
    and --description (LABEL_SETTINGS). Each issue's body
    carries `<!-- quint-scheduled key=<key> -->`, where <key> is the first 16 hex digits of the
    sha256 of the key array of the design printed by jq -c (with or without its newline; the
    design does not say).

    A counterexample is shown from the start of its output file, as pr-summary shows it: quint
    0.32.0 prints the trace before [violation], so the design's "from [violation]" would leave
    the trace out. The body holds up to 50,000 characters of it, a comment its first 60 lines;
    a comment as a whole, its header, fences and notice included, stays within BODY_LIMIT too,
    and when it is cut it closes its fence and points to the artifact quint-findings.
    """

    def run_all(self, runs):
        with tempfile.TemporaryDirectory() as temp:
            with ThreadPoolExecutor(max_workers=WORKERS) as pool:
                return list(pool.map(lambda ir: run_file_findings(Path(temp) / f"r{ir[0]}", **ir[1]),
                                     enumerate(runs)))

    def assert_lists_every_issue(self, calls, label, context):
        creates = [c for c in calls if c[:2] == ["label", "create"] and label in c]
        self.assertTrue(creates, f"{context}: gh label create {label}")
        self.assertTrue(all("--force" in c or "-f" in c for c in creates), f"{context}: label create --force")
        lists = [c for c in calls if c[:2] == ["issue", "list"]]
        self.assertTrue(any(label in option_values(c, "--label", "-l") for c in lists), f"{context}: list {label}")
        for call in lists:
            self.assertEqual(option_values(call, "--state", "-s"), ["all"], f"{context}: {call}")
            self.assertEqual(option_values(call, "--limit", "-L"), ["1000"], f"{context}: {call}")

    def test_files_each_kind_by_the_state_of_its_key(self):
        require_file_findings(self)
        first = self.run_all([filing_args(kind) for kind in FILED_KINDS])
        keys = {}
        for kind, (exit_code, output, state, calls) in zip(FILED_KINDS, first):
            label = LABELS[FILED_KINDS[kind][0]]
            with self.subTest(kind=kind, state="no issue"):
                self.assertEqual(exit_code, 0, output)
                made = created(state)
                self.assertEqual(len(made), 1, f"{kind}: one new issue\n{output}")
                self.assertEqual(made[0]["labels"], [label])
                self.assertEqual(len(keys_in(made[0]["body"])), 1, made[0]["body"])
                keys[kind] = keys_in(made[0]["body"])[0]
                self.assert_lists_every_issue(calls, label, kind)
        if len(keys) != len(FILED_KINDS):
            return
        other = "0" * 16
        states = {
            "open": lambda k, key: [issue(4, key, k), issue(9, other, k)],
            "closed": lambda k, key: [issue(3, key, k, "CLOSED", "2026-11-25T00:00:00Z"),
                                      issue(5, key, k, "CLOSED", "2026-11-20T00:00:00Z"), issue(9, other, k)],
            "two open": lambda k, key: [issue(4, key, k), issue(7, key, k), issue(9, other, k)],
        }
        combos = [(kind, name) for kind in FILED_KINDS for name in states]
        results = self.run_all([filing_args(kind, issues=states[name](FILED_KINDS[kind][0], keys[kind]))
                                for kind, name in combos])
        for (kind, name), (exit_code, output, state, calls) in zip(combos, results):
            with self.subTest(kind=kind, state=name):
                self.assertEqual(exit_code, 0, output)
                comments = {i["number"]: i["comments"] for i in state["issues"] if not i.get("created")}
                made = created(state)
                self.assertEqual(comments[9], [], "an issue of another key gets no comment")
                if name == "closed":
                    self.assertEqual(len(made), 1, f"a closed issue alone gives a new issue\n{output}")
                    self.assertEqual(keys_in(made[0]["body"]), [keys[kind]])
                    self.assertRegex(made[0]["body"], r"#3\b", "the new issue names the latest closed issue")
                    self.assertEqual((comments[3], comments[5]), ([], []))
                    continue
                self.assertEqual(made, [], f"an open issue of the key gets a comment, not a new issue\n{output}")
                self.assertEqual(len(comments[4]), 1, f"one comment on #4\n{output}")
                if name == "two open":
                    self.assertEqual(comments[7], [], "the comment goes to the smaller number")
                    self.assertIn("::warning::", output)
                if kind in ("invariant", "test"):
                    tag = FILED_KINDS[kind][1][0]["output"].split(".")[0]
                    self.assertIn(f"cex-{tag}-001", comments[4][0], "the comment shows the counterexample")
                    self.assertIn(f"cex-{tag}-059", comments[4][0])
                    self.assertNotIn(f"cex-{tag}-061", comments[4][0], "at most 60 lines in a comment")

    def test_files_one_item_per_key_in_one_run(self):
        require_file_findings(self)
        again = dict(INVARIANT_ROW, line=9, args=["--invariant", "safety", "--max-samples", "30", "--max-steps", "5",
                                                  "--seed", "0x1039"], output="finding-3.out")
        witness_again = dict(WITNESS_ROW, line=9, output="warning-3.out")
        [(exit_code, output, state, _)] = self.run_all([dict(findings=[INVARIANT_ROW, again],
                                                             warnings=[WITNESS_ROW, witness_again])])
        self.assertEqual(exit_code, 0, output)
        made = created(state)
        self.assertEqual(sorted(i["labels"][0] for i in made), [LABELS["finding"], LABELS["warning"]], output)
        self.assertEqual([c for i in made for c in i["comments"]], [], "one item per key: no extra comment")

    def test_derives_the_key_from_kind_file_stable_args_name_reason_and_ref_only(self):
        require_file_findings(self)
        reseeded = ["--invariant", "safety", "--max-samples", "90", "--max-steps", "5", "--seed", "0xabc"]
        variants = {
            "invariant": dict(findings=[INVARIANT_ROW]),
            "invariant, other seed and factor": dict(findings=[dict(INVARIANT_ROW, args=reseeded)], seed="0xabc",
                                                     factor="1"),
            "invariant, other ref": dict(findings=[INVARIANT_ROW], ref="refs/heads/ppd-1038-broken-spec"),
            "invariant, other file": dict(findings=[dict(INVARIANT_ROW, file="specs/one/other.qnt")]),
            "invariant, same name in another directory": dict(findings=[dict(INVARIANT_ROW, file="specs/two/spec.qnt",
                                                                             list="specs/two/ci-runs.txt")]),
            "invariant, other stable args": dict(findings=[dict(INVARIANT_ROW, stable_args=[
                "--invariant", "safety", "--max-steps", "6"])]),
            "invariant, other name": dict(findings=[dict(INVARIANT_ROW, name="safety")]),
            "test": dict(findings=[TEST_ROW]),
            "test, other seed": dict(findings=[dict(TEST_ROW, args=["--main", "spec_test", "--seed", "0xabc",
                                                                    "--max-samples", "10000"])], seed="0xabc"),
            "test, other name": dict(findings=[dict(TEST_ROW, name="tOther")]),
            "witness": dict(warnings=[WITNESS_ROW]),
            "witness, other seed": dict(warnings=[dict(WITNESS_ROW, args=reseeded)], seed="0xabc", factor="1"),
            "witness, other name": dict(warnings=[dict(WITNESS_ROW, name="wB")]),
            "control": dict(warnings=[CONTROL_ROW]),
            "control, other reason": dict(warnings=[dict(CONTROL_ROW, reason="initial-state-only")]),
            "broken": dict(broken="true", reasons=["errors"]),
            "broken, other seed": dict(broken="true", reasons=["timed-out-or-killed"], seed="0xabc", factor="1"),
            "broken, other ref": dict(broken="true", reasons=["errors"], ref="refs/heads/ppd-1038-broken-spec"),
        }
        results = dict(zip(variants, self.run_all(list(variants.values()))))
        keys = {}
        for name, (exit_code, output, state, _) in results.items():
            with self.subTest(variant=name):
                self.assertEqual(exit_code, 0, output)
                made = created(state)
                self.assertEqual(len(made), 1, output)
                self.assertEqual(len(keys_in(made[0]["body"])), 1, made[0]["body"])
                keys[name] = keys_in(made[0]["body"])[0]
        if len(keys) != len(variants):
            return
        for same in ("invariant, other seed and factor", "test, other seed", "witness, other seed",
                     "broken, other seed"):
            self.assertEqual(keys[same], keys[same.split(",")[0]], f"{same}: the seed and factor do not change the key")
        distinct = [name for name in variants if name not in ("invariant, other seed and factor", "test, other seed",
                                                              "witness, other seed", "broken, other seed")]
        self.assertEqual(len({keys[name] for name in distinct}), len(distinct),
                         {name: keys[name] for name in distinct})
        ref = "refs/heads/main"
        arrays = {
            "invariant": ["invariant", INVARIANT_ROW["file"], INVARIANT_ROW["stable_args"], None, ref],
            "test": ["test", TEST_ROW["file"], TEST_ROW["name"], ref],
            "witness": ["witness", WITNESS_ROW["file"], WITNESS_ROW["stable_args"], WITNESS_ROW["name"], ref],
            "control": ["control", CONTROL_ROW["file"], CONTROL_ROW["stable_args"], CONTROL_ROW["reason"], ref],
            "broken": ["broken", ref],
        }
        for name, array in arrays.items():
            compact = json.dumps(array, separators=(",", ":"))
            accepted = {hashlib.sha256(text.encode()).hexdigest()[:16] for text in (compact, compact + "\n")}
            self.assertIn(keys[name], accepted, f"{name}: the key of {compact}")

    def test_stops_without_filing_when_gh_fails(self):
        require_file_findings(self)
        everything = dict(findings=[INVARIANT_ROW], warnings=[WITNESS_ROW], broken="true", reasons=["errors"])
        [(exit_code, output, state, _)] = self.run_all([everything])
        self.assertEqual(exit_code, 0, output)
        self.assertEqual(len(created(state)), 3, output)
        existing = [dict(i, created=False, number=10 + n) for n, i in enumerate(created(state))]
        combos = [(command, issues) for command in FAILING_COMMANDS for issues in ("none", "open")]
        results = self.run_all([dict(everything, fail=[command], issues=existing if issues == "open" else [])
                                for command, issues in combos])
        for (command, issues), (exit_code, output, state, calls) in zip(combos, results):
            with self.subTest(failing=command, issues=issues):
                called = [c for c in calls if (c[:1] == ["api"] if command == "api" else c[:2] == command.split())]
                must_call = command in ("label create", "issue list") or (
                    command == "issue create" and issues == "none" or command == "issue comment" and issues == "open")
                if must_call:
                    self.assertTrue(called, f"gh {command} must be called here\n{output}")
                if not called:
                    continue
                self.assertNotEqual(exit_code, 0, f"gh {command} failed, and the script went on\n{output}")
                if command in ("label create", "issue list", "api"):
                    self.assertEqual(created(state), [], f"nothing is filed when gh {command} fails\n{output}")
                    self.assertEqual([c for i in state["issues"] for c in i["comments"]], [], output)

    def test_files_a_broken_check_only_for_a_scheduled_run(self):
        require_file_findings(self)
        combos = list(itertools.product(("schedule", "workflow_dispatch", "push"), ("true", "", "false"),
                                        (True, False)))
        self.assertEqual(len(combos), 18)
        results = self.run_all([dict(event=event, broken=broken, artifact=artifact, check_result="cancelled",
                                     reasons=(["timed-out-or-killed"] if artifact and broken != "false" else None))
                                for event, broken, artifact in combos])
        for (event, broken, artifact), (exit_code, output, state, _) in zip(combos, results):
            with self.subTest(event=event, broken=broken, artifact=artifact):
                self.assertEqual(exit_code, 0, output)
                made = created(state)
                if event != "schedule" or broken == "false":
                    self.assertEqual(made, [], output)
                    continue
                self.assertEqual(len(made), 1, output)
                self.assertEqual(made[0]["labels"], [LABELS["broken"]])
                reason = "timed-out-or-killed" if artifact else "cancelled"
                self.assertIn(reason, made[0]["body"], "the issue gives the reason")

    def test_files_findings_and_warnings_for_every_event(self):
        require_file_findings(self)
        events = ("schedule", "workflow_dispatch", "push")
        results = self.run_all([dict(event=event, findings=[INVARIANT_ROW], warnings=[WITNESS_ROW])
                                for event in events])
        for event, (exit_code, output, state, _) in zip(events, results):
            with self.subTest(event=event):
                self.assertEqual(exit_code, 0, output)
                self.assertEqual(sorted(i["labels"][0] for i in created(state)),
                                 [LABELS["finding"], LABELS["warning"]], output)

    def test_files_quint_reports_with_and_without_the_downloaded_artifact(self):
        require_file_findings(self)
        cases = (
            ("downloaded finding", dict(findings=[INVARIANT_ROW]), [LABELS["finding"]]),
            ("downloaded warning", dict(warnings=[WITNESS_ROW]), [LABELS["warning"]]),
            ("scheduled check stopped before classification",
             dict(artifact=False, broken="", check_result="cancelled"), [LABELS["broken"]]),
            ("manual check stopped before classification",
             dict(artifact=False, broken="", check_result="cancelled", event="workflow_dispatch"), []),
        )
        results = self.run_all([args for _, args, _ in cases])
        for (case, _, labels), (exit_code, output, state, _) in zip(cases, results):
            with self.subTest(case=case):
                self.assertEqual(exit_code, 0, output)
                self.assertEqual([issue["labels"][0] for issue in created(state)], labels, output)

    def assert_fenced(self, text, tag, context):
        """The shown lines of the counterexample sit inside one fence longer than every run of
        backticks in them."""
        lines = text.splitlines()
        shown = [i for i, line in enumerate(lines) if f"cex-{tag}-" in line]
        self.assertTrue(shown, f"{context}: the counterexample is not shown")
        opening = next((lines[i] for i in range(shown[0] - 1, -1, -1) if re.match(r"^`{3,}", lines[i])), None)
        self.assertIsNotNone(opening, f"{context}: no fence before the counterexample")
        fence = re.match(r"^`+", opening).group(0)
        longest = max((len(run) for line in lines[shown[0]:shown[-1] + 1] for run in re.findall(r"`+", line)), default=0)
        self.assertGreater(len(fence), longest, f"{context}: the fence {fence} is not longer than the backticks inside")
        self.assertTrue(any(line == fence for line in lines[shown[-1] + 1:]), f"{context}: the fence is not closed")

    def test_keeps_the_body_under_the_limit_in_a_long_enough_fence(self):
        require_file_findings(self)
        big = {INVARIANT_ROW["output"]: counterexample("big", lines=800, width=400, ticks=7)}
        [(exit_code, output, state, _)] = self.run_all([dict(findings=[INVARIANT_ROW], outputs=big)])
        self.assertEqual(exit_code, 0, output)
        made = created(state)
        self.assertEqual(len(made), 1, output)
        body = made[0]["body"]
        self.assertLessEqual(len(body), BODY_LIMIT)
        self.assertIn("cex-big-001", body)
        self.assertIn("quint-findings", body, "the body says that the rest is in the artifact")
        self.assert_fenced(body, "big", "the issue body")
        existing = [dict(made[0], created=False, number=10)]
        [(exit_code, output, state, _)] = self.run_all([dict(findings=[INVARIANT_ROW], outputs=big, issues=existing)])
        self.assertEqual(exit_code, 0, output)
        comments = [c for i in state["issues"] for c in i["comments"]]
        self.assertEqual(len(comments), 1, f"one comment on the open issue\n{output}")
        comment = comments[0]
        self.assertLessEqual(len(comment), BODY_LIMIT)
        self.assert_fenced(comment, "big", "the comment")

    def test_fails_without_posting_an_output_that_holds_the_token(self):
        require_file_findings(self)
        token = fake_token()
        leaked = {INVARIANT_ROW["output"]: counterexample("leak").replace("cex-leak-003", f"cex-leak-003 {token}")}
        [(exit_code, output, state, calls)] = self.run_all([dict(findings=[INVARIANT_ROW], outputs=leaked,
                                                                 token=token)])
        self.assertNotEqual(exit_code, 0, output)
        posted = [i["body"] for i in state["issues"]] + [c for i in state["issues"] for c in i["comments"]]
        self.assertFalse(any(token in text for text in posted), "the token was posted")
        self.assertFalse(any(token in arg for call in calls for arg in call), "the token was passed to gh")

    def test_skips_an_unreadable_row_and_files_every_other_row_and_the_broken_check(self):
        require_file_findings(self)
        valid = dict(findings=[INVARIANT_ROW, TEST_ROW], warnings=[WITNESS_ROW, CONTROL_ROW])
        [(exit_code, output, state, _)] = self.run_all([dict(valid, broken="true", reasons=["unreadable-line"])])
        self.assertEqual(exit_code, 0, output)
        made = created(state)
        self.assertEqual(len(made), 5, output)
        existing = [dict(i, created=False, number=10 + n) for n, i in enumerate(made)]
        positions = {"first": 0, "middle": 1, "last": 2}
        combos = list(itertools.product(positions, ("findings", "warnings"), ("true", "false"), ("none", "open")))
        self.assertEqual(len(combos), 24)

        def args(position, where, broken, issues):
            rows = {name: list(value) for name, value in valid.items()}
            rows[where].insert(positions[position], UNREADABLE)
            return dict(rows, broken=broken, reasons=["unreadable-line"] if broken == "true" else None,
                        issues=existing if issues == "open" else [])

        results = self.run_all([args(*combo) for combo in combos])
        for (position, where, broken, issues), (exit_code, output, state, _) in zip(combos, results):
            with self.subTest(position=position, file=where, broken=broken, issues=issues):
                self.assertEqual(exit_code, 0, f"an unreadable row alone does not fail the script\n{output}")
                warnings = [line for line in output.splitlines() if line.startswith("::warning::")]
                self.assertEqual(len(warnings), 1, f"one ::warning:: line for the unreadable row\n{output}")
                filed = [LABELS["finding"]] * 2 + [LABELS["warning"]] * 2 + [LABELS["broken"]] * (broken == "true")
                if issues == "none":
                    self.assertEqual(sorted(i["labels"][0] for i in created(state)), sorted(filed),
                                     f"every readable row and the broken check are filed, nothing else\n{output}")
                    self.assertEqual([c for i in state["issues"] for c in i["comments"]], [], output)
                    if broken == "true":
                        [broken_issue] = [i for i in created(state) if i["labels"] == [LABELS["broken"]]]
                        self.assertIn("unreadable-line", broken_issue["body"])
                    continue
                self.assertEqual(created(state), [], f"each readable row has an open issue\n{output}")
                comments = sorted(i["labels"][0] for i in state["issues"] for _ in i["comments"])
                self.assertEqual(comments, sorted(filed), f"one comment per readable row and the broken check\n{output}")

    def test_still_fails_when_gh_fails_after_an_unreadable_row(self):
        require_file_findings(self)
        runs = {"findings": dict(findings=[UNREADABLE, INVARIANT_ROW]),
                "warnings": dict(warnings=[UNREADABLE, WITNESS_ROW])}
        results = self.run_all([dict(rows, fail=["issue create"], broken="true", reasons=["unreadable-line"])
                                for rows in runs.values()])
        for where, (exit_code, output, state, calls) in zip(runs, results):
            with self.subTest(file=where):
                self.assertTrue([c for c in calls if c[:2] == ["issue", "create"]],
                                f"the readable row after the unreadable one is filed\n{output}")
                self.assertNotEqual(exit_code, 0, f"gh issue create failed, and the script went on\n{output}")

    def test_keeps_a_repeat_comment_with_long_lines_under_the_limit(self):
        require_file_findings(self)
        kinds = ("invariant", "test", "witness", "control")
        combos = list(itertools.product(kinds, (5_000, 10_000)))

        def args(kind, width, issues=()):
            _, findings, warnings, _ = FILED_KINDS[kind]
            output_name = (findings or warnings)[0]["output"]
            return filing_args(kind, outputs={output_name: counterexample("long", width=width, ticks=7)},
                               issues=list(issues))

        first = self.run_all([args(kind, width) for kind, width in combos])
        existing = {}
        for combo, (exit_code, output, state, _) in zip(combos, first):
            with self.subTest(kind=combo[0], width=combo[1], run="first"):
                self.assertEqual(exit_code, 0, output)
                made = created(state)
                self.assertEqual(len(made), 1, output)
                self.assertLessEqual(len(made[0]["body"]), BODY_LIMIT)
                existing[combo] = [dict(made[0], created=False, number=10)]
        combos = [combo for combo in combos if combo in existing]
        again = self.run_all([args(kind, width, existing[(kind, width)]) for kind, width in combos])
        for (kind, width), (exit_code, output, state, _) in zip(combos, again):
            with self.subTest(kind=kind, width=width, run="repeat"):
                self.assertEqual(exit_code, 0, output)
                comments = [c for i in state["issues"] for c in i["comments"]]
                self.assertEqual(len(comments), 1, f"one comment on the open issue\n{output}")
                comment = comments[0]
                self.assertLessEqual(len(comment), BODY_LIMIT, "the whole comment stays within the limit")
                self.assertIn("cex-long-001", comment, "the comment shows the start of the counterexample")
                self.assert_fenced(comment, "long", "the comment")
                self.assertTrue(any("quint-findings" in line and "cex-" not in line for line in comment.splitlines()),
                                f"the comment points to the artifact quint-findings\n{comment[-2000:]}")

    def test_creates_each_label_with_its_fixed_color_and_description(self):
        require_file_findings(self)
        everything = dict(findings=[INVARIANT_ROW, TEST_ROW], warnings=[WITNESS_ROW, CONTROL_ROW], broken="true",
                          reasons=["errors"])
        [(exit_code, output, state, first_calls)] = self.run_all([everything])
        self.assertEqual(exit_code, 0, output)
        existing = [dict(i, created=False, number=10 + n) for n, i in enumerate(created(state))]
        [(exit_code, output, _, repeat_calls)] = self.run_all([dict(everything, issues=existing)])
        self.assertEqual(exit_code, 0, output)
        for run, calls in (("no issue", first_calls), ("open", repeat_calls)):
            creates = [c for c in calls if c[:2] == ["label", "create"]]
            for call in creates:
                self.assertTrue(set(call[2:]) & set(LABEL_SETTINGS), f"{run}: {call} creates another label")
            for name, (color, description) in LABEL_SETTINGS.items():
                with self.subTest(run=run, label=name):
                    mine = [c for c in creates if name in c[2:]]
                    self.assertTrue(mine, f"gh label create {name}")
                    for call in mine:
                        self.assertTrue("--force" in call or "-f" in call, call)
                        self.assertEqual(option_values(call, "--color", "-c"), [color], call)
                        self.assertEqual(option_values(call, "--description", "-d"), [description], call)


if __name__ == "__main__":
    unittest.main()
