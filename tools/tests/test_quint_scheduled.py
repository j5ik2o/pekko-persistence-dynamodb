"""Tests for tools/quint-scheduled-steps.sh, the steps of the scheduled Quint check (#1038).

Design: docs/design/quint-scheduled.md, "入力と種", "結果の分け方" and "性質（テスト）".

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
import itertools
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
STEPS = ROOT / "tools" / "quint-scheduled-steps.sh"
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


if __name__ == "__main__":
    unittest.main()
