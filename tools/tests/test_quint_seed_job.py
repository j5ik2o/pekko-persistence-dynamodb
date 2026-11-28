"""Tests for the quint_seed job of .github/workflows/ci.yml (#1038).

Design: docs/design/quint-scheduled.md, "PR の段" and "性質（テスト）".

`tools/quint-scheduled-steps.sh pr-summary` appends the job summary of the second seed to
$GITHUB_STEP_SUMMARY and exits 0. It runs in the checkout of the test merge (the summary
names `git rev-parse HEAD`) and reads:

  FINDINGS_DIR                 the files of tools/quint-check-specs.sh and broken.json of classify
  FINDINGS, WARNINGS, BROKEN   the outputs of classify (empty when classify did not run)
  QUINT_SEED, QUINT_SAMPLES_FACTOR, QUINT_SEED_ENFORCE   the env of the job
  PR_NUMBER                    the number of the pull request

The summary holds (the names and forms below are fixed here, since the design gives the
content but not the words):

  - `not required yet`, only when QUINT_SEED_ENFORCE is 'false'
  - `Result: <r>`, once, where <r> is ok, warning, finding, broken or finding,broken as the
    Verdict table rows 2 to 7 say (broken when an output of classify is empty)
  - every reason of broken.json when BROKEN is true
  - `seed <QUINT_SEED>, samples factor <QUINT_SAMPLES_FACTOR>`
  - the SHA of the test merge
  - `Re-run jobs` and `Re-run all jobs`
  - `pull/<PR_NUMBER>/merge` and `QUINT_SEED=<seed> QUINT_SAMPLES_FACTOR=<factor> bash tools/quint-check-specs.sh`
  - `Use --seed=` (the sentence on the seed of one trace), only when FINDINGS is true
  - for each finding, the first 60 lines of its output, in a fence longer than the longest
    run of backticks in them
  - at most 900,000 bytes; beyond that, a note that the rest is in the artifact
"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_quint_scheduled import (STEPS, WORKERS, classify_combinations, clean_env, require_steps,  # noqa: E402
                                  run_classify, write_findings_dir)

SEED = "0x1038"
FACTOR = "1"
PR_NUMBER = "1038"
SUMMARY_LIMIT = 900_000
CEX_LINES = 80
SHOWN_LINES = 60


def counterexample(tag, lines=CEX_LINES, width=0):
    """An output of quint run whose lines are unique, with a run of four backticks in it."""
    body = [f"cex-{tag}-{i:03d}" + ("x" * width) for i in range(1, lines + 1)]
    body[4] += " ````"
    return "\n".join(body) + "\n"


def make_checkout(path):
    env = clean_env(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1", GIT_AUTHOR_NAME="t",
                    GIT_AUTHOR_EMAIL="t@example.invalid", GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")

    def git(*args):
        return subprocess.run(["git", "-c", "commit.gpgsign=false", *args], cwd=path, env=env, check=True,
                              capture_output=True, text=True).stdout.strip()
    path.mkdir(parents=True)
    git("init", "-q", "-b", "merge")
    (path / "README").write_text("test merge\n")
    git("add", ".")
    git("commit", "-q", "-m", "test merge")
    return git("rev-parse", "HEAD")


def run_pr_summary(checkout, directory, enforce, findings, warnings, broken):
    summary = directory.parent / f"{directory.name}.{enforce}.summary"
    summary.unlink(missing_ok=True)
    result = subprocess.run(["bash", str(STEPS), "pr-summary"], cwd=checkout, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True,
                            env=clean_env(FINDINGS_DIR=str(directory), FINDINGS=findings, WARNINGS=warnings,
                                          BROKEN=broken, QUINT_SEED=SEED, QUINT_SAMPLES_FACTOR=FACTOR,
                                          QUINT_SEED_ENFORCE=enforce, PR_NUMBER=PR_NUMBER,
                                          GITHUB_STEP_SUMMARY=str(summary)))
    return result.returncode, result.stdout, summary.read_bytes() if summary.exists() else b""


def expected_result(findings, warnings, broken):
    if "" in (findings, warnings, broken):
        return "broken"
    if findings == "true" and broken == "true":
        return "finding,broken"
    if findings == "true":
        return "finding"
    if broken == "true":
        return "broken"
    if warnings == "true":
        return "warning"
    return "ok"


class PrSummaryTests(unittest.TestCase):
    """R-6: the summary of the second seed for the pull request."""

    def assert_fenced(self, text, shown, context):
        """The shown lines of one output sit inside one fence that is longer than every run of
        backticks in them."""
        lines = text.splitlines()
        first = next(i for i, line in enumerate(lines) if shown[0] in line)
        last = next(i for i, line in enumerate(lines) if shown[-1] in line)
        opening = next((lines[i] for i in range(first - 1, -1, -1) if re.match(r"^`{3,}", lines[i])), None)
        self.assertIsNotNone(opening, f"{context}: no fence before the counterexample")
        fence = re.match(r"^`+", opening).group(0)
        longest = max(len(run) for line in lines[first:last + 1] for run in re.findall(r"`+", line))
        self.assertGreater(len(fence), longest, f"{context}: the fence {fence} is not longer than the backticks inside")
        self.assertTrue(any(line == fence for line in lines[last + 1:]), f"{context}: the fence {fence} is not closed")

    def test_summarizes_every_combination_of_the_classify_files(self):
        require_steps(self)
        combos = classify_combinations()
        with tempfile.TemporaryDirectory() as temp:
            checkout = Path(temp) / "checkout"
            sha = make_checkout(checkout)

            def run(indexed):
                i, (status, outcome, started, f, w, e) = indexed
                directory = Path(temp) / f"c{i}"
                write_findings_dir(directory, started, {"findings": f, "warnings": w, "errors": e})
                if f != "none":
                    (directory / "finding-1.out").write_text(counterexample(f"c{i}"))
                exit_code, output, values, broken = run_classify(directory, status, outcome)
                outputs = [values.get(k, [""])[-1] for k in ("findings", "warnings", "broken")]
                runs = []
                for enforce in ("false", "true"):
                    runs.append((enforce, run_pr_summary(checkout, directory, enforce, *outputs)))
                return outputs, broken, runs
            with ThreadPoolExecutor(max_workers=WORKERS) as pool:
                results = list(pool.map(run, enumerate(combos)))
        for i, (combo, (outputs, broken, runs)) in enumerate(zip(combos, results)):
            status, outcome, started, f, w, e = combo
            for enforce, (exit_code, output, raw) in runs:
                with self.subTest(status=status, outcome=outcome, started=started, findings=f, warnings=w, errors=e,
                                  enforce=enforce):
                    context = f"combination {combo}, QUINT_SEED_ENFORCE={enforce}, classify {outputs}"
                    self.assertEqual(exit_code, 0, f"{context}\n{output}")
                    self.assertLessEqual(len(raw), SUMMARY_LIMIT, context)
                    text = raw.decode()
                    self.assertEqual("not required yet" in text, enforce == "false", context)
                    self.assertEqual(re.findall(r"Result: `?([a-z,]+)`?", text), [expected_result(*outputs)], context)
                    self.assertIn(f"seed {SEED}, samples factor {FACTOR}", text, context)
                    self.assertIn(sha, text, f"{context}: the SHA of the test merge")
                    self.assertIn("Re-run jobs", text, context)
                    self.assertIn("Re-run all jobs", text, context)
                    self.assertIn(f"pull/{PR_NUMBER}/merge", text, context)
                    self.assertIn(f"QUINT_SEED={SEED} QUINT_SAMPLES_FACTOR={FACTOR} bash tools/quint-check-specs.sh",
                                  text, context)
                    self.assertEqual("Use --seed=" in text, outputs[0] == "true", context)
                    if outputs[2] == "true" and broken:
                        for reason in broken.get("reasons", []):
                            self.assertIn(reason, text, f"{context}: the reasons of broken.json")
                    if f != "none":
                        shown = [f"cex-c{i}-{n:03d}" for n in range(1, SHOWN_LINES + 1)]
                        for line in shown:
                            self.assertIn(line, text, f"{context}: the first {SHOWN_LINES} lines of the counterexample")
                        self.assertNotIn(f"cex-c{i}-{SHOWN_LINES + 1:03d}", text, context)
                        self.assert_fenced(text, shown, context)

    def test_says_broken_when_an_output_of_classify_is_missing(self):
        require_steps(self)
        with tempfile.TemporaryDirectory() as temp:
            checkout = Path(temp) / "checkout"
            make_checkout(checkout)
            for i, outputs in enumerate((("", "", ""), ("false", "", "false"), ("false", "false", ""))):
                with self.subTest(classify=outputs):
                    directory = Path(temp) / f"d{i}"
                    write_findings_dir(directory, True, {})
                    exit_code, output, raw = run_pr_summary(checkout, directory, "false", *outputs)
                    self.assertEqual(exit_code, 0, output)
                    self.assertEqual(re.findall(r"Result: `?([a-z,]+)`?", raw.decode()), ["broken"])

    def test_keeps_the_summary_under_the_limit(self):
        require_steps(self)
        with tempfile.TemporaryDirectory() as temp:
            checkout = Path(temp) / "checkout"
            make_checkout(checkout)
            directory = Path(temp) / "quint-findings"
            write_findings_dir(directory, True, {})
            rows = []
            for n in range(300):
                row = {"kind": "invariant", "list": "specs/one/ci-runs.txt", "line": n + 1, "file": "specs/one/spec.qnt",
                       "args": ["--seed", SEED], "stable_args": [], "name": None, "output": f"finding-{n}.out"}
                rows.append(json.dumps(row))
                (directory / row["output"]).write_text(counterexample(f"n{n}", width=400))
            (directory / "findings.jsonl").write_text("\n".join(rows) + "\n")
            exit_code, output, raw = run_pr_summary(checkout, directory, "false", "true", "false", "false")
        self.assertEqual(exit_code, 0, output)
        self.assertLessEqual(len(raw), SUMMARY_LIMIT)
        text = raw.decode()
        self.assertIn("cex-n0-001", text, "the first counterexample must be shown")
        self.assertIn("artifact", text.lower(), "the summary must say that the rest is in the artifact")


if __name__ == "__main__":
    unittest.main()
