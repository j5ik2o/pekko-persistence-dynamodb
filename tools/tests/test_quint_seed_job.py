"""Tests for the quint_seed job of .github/workflows/ci.yml (#1038).

Design: docs/design/quint-scheduled.md, "PR の段" and "性質（テスト）".

The shape of the job (R-7 to R-11, R-16) follows the tables of "段の並びと `if`",
"対象外のときに数秒で成功で終える形" and the Verdict table of "必須にしない間の振る舞い",
with two decisions taken after the design (remaining decisions 1 and 2):

  - every copied step (checkout to Check the Rust evaluator) has its own timeout-minutes,
    a whole number of at least 1, and the limits of every step that has one (the nine, the
    check step and any later step) add up to no more than the job's timeout-minutes, so the
    steps cannot run the job into its own time limit. The minutes themselves are not fixed
  - the copied cache step is actions/cache/restore@v4: the job never saves the cache

Names that the design does not give, fixed here:

  - Validate writes RUN_QUINT_SEED=<true|false> to $GITHUB_ENV once when it succeeds, prints
    `::error::` when it fails, and writes a line to $GITHUB_STEP_SUMMARY when it ends the job
    early (rows 4 and 5; row 5 names specs/)
  - Verdict reads SPECS_OUTCOME and the outputs of classify as FINDINGS, WARNINGS and BROKEN,
    the names that pr-summary reads, prints `::notice title=quint-seed verdict::<result>` once
    and names the result in $GITHUB_STEP_SUMMARY
  - classify and pr-summary run `tools/quint-scheduled-steps.sh` of the checkout; pr-summary
    reads PR_NUMBER from github.event.pull_request.number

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
import hashlib
import itertools
import re
import subprocess
import sys
import tempfile
import unittest

from pr_ci_text_edit import TEXT_EDIT, normalized

try:
    import yaml
    HAVE_PYYAML = True
except ImportError:
    HAVE_PYYAML = False

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_quint_scheduled import (ROOT, STEPS, WORKERS, classify_combinations, clean_env,  # noqa: E402
                                  require_steps, run_classify, write_findings_dir)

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


PYYAML_REASON = (
    "requires PyYAML; see tools/README.md — install with "
    "`python3 -m venv target/docs-venv && target/docs-venv/bin/pip install -r docs/requirements.txt` "
    "(docs/requirements.txt pins PyYAML==6.0.2)"
)
CI = ROOT / ".github" / "workflows" / "ci.yml"

SOFTEN = "${{ env.QUINT_SEED_ENFORCE != 'true' }}"
RUN_GATE = "env.RUN_QUINT_SEED == 'true'"
AFTER_IF = "${{ !cancelled() && env.RUN_QUINT_SEED == 'true' }}"
FINDINGS_PATH = "${{ runner.temp }}/quint-findings"
VALIDATE = "Validate the quint-seed selection"
SPECS_STEP = "Check the Quint specs with the second seed"
CLASSIFY = "Classify"
PR_SUMMARY = "Summarize for the pull request"
UPLOAD = "actions/upload-artifact@v4"
VERDICT = "Verdict of the second seed"
CACHE_RESTORE = "actions/cache/restore@v4"
# The steps of the quint job that the quint_seed job copies, in order, and the id each copy
# carries; the quint job has only evaluator and evaluator_cache.
COPIED = ("actions/checkout@v5", "actions/download-artifact@v4", "Check out the verified test merge",
          "actions/setup-node@v4", "npm ci", "Rust evaluator version", CACHE_RESTORE, "Fetch the Rust evaluator",
          "Check the Rust evaluator")
COPIED_IDS = ("checkout", "bundle", "test_merge", "setup_node", "npm_ci", "evaluator", "evaluator_cache",
              "fetch_evaluator", "check_evaluator")
NOT_COPIED = ("Point out code that the specs describe", "Check the Quint specs")
STEP_ORDER = (VALIDATE, *COPIED, SPECS_STEP, CLASSIFY, PR_SUMMARY, UPLOAD, VERDICT)
SOFTENED = (*COPIED, SPECS_STEP, CLASSIFY, PR_SUMMARY, UPLOAD)
SPECS_IF = """
  env.RUN_QUINT_SEED == 'true' &&
  steps.checkout.outcome == 'success' &&
  contains(fromJSON('["success", "skipped"]'), steps.bundle.outcome) &&
  steps.test_merge.outcome == 'success' &&
  steps.setup_node.outcome == 'success' &&
  steps.npm_ci.outcome == 'success' &&
  steps.evaluator.outcome == 'success' &&
  steps.evaluator_cache.outcome == 'success' &&
  contains(fromJSON('["success", "skipped"]'), steps.fetch_evaluator.outcome) &&
  steps.check_evaluator.outcome == 'success'
"""
JOB_ENV = {"QUINT_SEED": "0x1038", "QUINT_SAMPLES_FACTOR": "1", "QUINT_SEED_ENFORCE": "false"}
SPECS_TIMEOUT = 20
STEP_CLEARED_ENV = ("RUN_QUINT_SEED", "CHANGES_RESULT", "QUINT_SEED_SELECTED", "CHECKOUT_REF", "TEST_MERGE",
                    "GITHUB_ENV", "GITHUB_EVENT_NAME", "SPECS_OUTCOME", "QUINT_SEED", "QUINT_SAMPLES_FACTOR",
                    "QUINT_SEED_ENFORCE", "QUINT_FINDINGS")


def whole_minutes(limit):
    return isinstance(limit, int) and not isinstance(limit, bool) and limit >= 1


def label(step):
    return step.get("name") or step.get("uses")


def squeeze(text):
    return " ".join(str(text).split())


def step_env(**values):
    full = {k: v for k, v in clean_env().items() if k not in STEP_CLEARED_ENV}
    full.update(values)
    return full


def read_env_file(path):
    """Every value of a $GITHUB_ENV or $GITHUB_OUTPUT file, in order, including name<<DELIMITER values."""
    values = {}
    if not path.exists():
        return values
    lines = iter(path.read_text().splitlines())
    for line in lines:
        if "<<" in line and "=" not in line.split("<<", 1)[0]:
            name, delimiter = line.split("<<", 1)
            body = []
            for body_line in lines:
                if body_line == delimiter:
                    break
                body.append(body_line)
            values.setdefault(name, []).append("\n".join(body))
        elif "=" in line:
            name, value = line.split("=", 1)
            values.setdefault(name, []).append(value)
    return values


def fake_sha(word):
    return hashlib.sha1(word.encode()).hexdigest()


@unittest.skipUnless(HAVE_PYYAML, PYYAML_REASON)
class QuintSeedJobCase(unittest.TestCase):
    """Loads ci.yml; every test of the job fails while ci.yml has no quint_seed job."""

    def setUp(self):
        self.ci = yaml.safe_load(CI.read_text())
        self.job = self.ci["jobs"].get("quint_seed")
        self.assertIsNotNone(self.job, "ci.yml has no quint_seed job yet")
        self.steps = self.job.get("steps") or []

    def step(self, name):
        found = [s for s in self.steps if label(s) == name]
        self.assertEqual(len(found), 1, f"the quint_seed job must have one step {name!r}")
        return found[0]

    def run_step(self, name, env, cwd=None):
        """Runs the run: of a step as GitHub runs it (bash -e); returns (exit, output, env file,
        summary text, GITHUB_OUTPUT values)."""
        with tempfile.TemporaryDirectory() as temp:
            files = {k: Path(temp) / k.lower() for k in ("GITHUB_ENV", "GITHUB_STEP_SUMMARY", "GITHUB_OUTPUT")}
            result = subprocess.run(["bash", "-e", "-c", self.step(name)["run"]], cwd=cwd or temp,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                    env=step_env(**{k: str(v) for k, v in files.items()}, RUNNER_TEMP=temp, **env))
            summary = files["GITHUB_STEP_SUMMARY"]
            return (result.returncode, result.stdout, read_env_file(files["GITHUB_ENV"]),
                    summary.read_text() if summary.exists() else "", read_env_file(files["GITHUB_OUTPUT"]))


class QuintSeedJobShapeTests(QuintSeedJobCase):
    """R-7: the job, its env and the order of its steps."""

    def test_runs_after_changes_except_cancellation_and_text_edits_with_read_access_only(self):
        needs = self.job.get("needs")
        self.assertEqual([needs] if isinstance(needs, str) else needs, ["changes"])
        self.assertEqual(self.job.get("name"), "quint-seed")
        self.assertEqual(normalized(self.job["if"]), "${{ !cancelled() && !(" + TEXT_EDIT + ") }}")
        self.assertEqual(self.job.get("permissions"), {"contents": "read"})
        limit = self.job.get("timeout-minutes")
        self.assertTrue(whole_minutes(limit), f"the job's timeout-minutes must be a whole number of at least 1, "
                                              f"not {limit!r}")
        self.assertEqual(self.job.get("runs-on"), self.ci["jobs"]["quint"]["runs-on"])

    def test_fixes_the_seed_the_factor_and_the_trial_in_exactly_three_env_values(self):
        env = self.job.get("env") or {}
        self.assertEqual(env, JOB_ENV)
        for key, value in env.items():
            self.assertNotIn("runner.", str(value), f"the job env {key} cannot use the runner context")

    def test_puts_the_steps_in_the_designed_order(self):
        self.assertEqual([label(s) for s in self.steps], list(STEP_ORDER))
        first = self.steps[0]
        self.assertNotIn("if", first, f"{VALIDATE} must run without a condition")
        self.assertNotIn("continue-on-error", first)


class QuintSeedValidateTests(QuintSeedJobCase):
    """R-8: Validate the quint-seed selection over CHANGES_RESULT x event x the quint_seed output
    x CHECKOUT_REF x the test merge (4 x 3 x 3 x 3 x 3 = 324)."""

    CHANGES = ("success", "failure", "cancelled", "skipped")
    EVENTS = ("pull_request", "push", "workflow_dispatch")
    SELECTED = ("true", "false", "")
    CHECKOUT_REFS = ("valid", "empty", "malformed")
    TEST_MERGES = ("valid", "missing", "malformed")

    @staticmethod
    def expected(changes, event, selected, checkout_ref, test_merge):
        """The table of 対象外のときに数秒で成功で終える形, read from the top: (passes, RUN_QUINT_SEED, row)."""
        if changes != "success":
            return False, None, 1
        if selected not in ("true", "false"):
            return False, None, 2
        if checkout_ref != "valid":
            return False, None, 3
        if event != "pull_request":
            return True, "false", 4
        if selected == "false":
            return True, "false", 5
        if test_merge != "valid":
            return False, None, 6
        return True, "true", 7

    def test_reads_the_four_values_of_the_changes_job(self):
        self.assertEqual(self.step(VALIDATE).get("env"), {
            "CHANGES_RESULT": "${{ needs.changes.result }}",
            "QUINT_SEED_SELECTED": "${{ needs.changes.outputs.quint_seed }}",
            "CHECKOUT_REF": "${{ needs.changes.outputs.checkout_ref }}",
            "TEST_MERGE": "${{ needs.changes.outputs.test_merge }}",
        })

    def test_decides_every_combination_as_the_table_says(self):
        self.step(VALIDATE)
        sha = fake_sha("checkout")
        refs = {"valid": sha, "empty": "", "malformed": sha[:39]}
        merge = " ".join(fake_sha(w) for w in ("merge", "base", "head"))
        merges = {"valid": merge, "missing": "", "malformed": merge.rsplit(" ", 1)[0]}
        combos = list(itertools.product(self.CHANGES, self.EVENTS, self.SELECTED, self.CHECKOUT_REFS,
                                        self.TEST_MERGES))
        self.assertEqual(len(combos), 324)

        def run(combo):
            changes, event, selected, checkout_ref, test_merge = combo
            return self.run_step(VALIDATE, dict(JOB_ENV, CHANGES_RESULT=changes, GITHUB_EVENT_NAME=event,
                                                QUINT_SEED_SELECTED=selected, CHECKOUT_REF=refs[checkout_ref],
                                                TEST_MERGE=merges[test_merge]))
        with ThreadPoolExecutor(max_workers=WORKERS) as pool:
            results = list(pool.map(run, combos))
        for combo, (exit_code, output, env, summary, _) in zip(combos, results):
            passes, run_value, row = self.expected(*combo)
            with self.subTest(changes=combo[0], event=combo[1], quint_seed=combo[2], checkout_ref=combo[3],
                              test_merge=combo[4], row=row):
                context = f"combination {combo}, row {row}\n{output}"
                if not passes:
                    self.assertNotEqual(exit_code, 0, context)
                    self.assertIn("::error::", output, context)
                    self.assertNotIn("true", env.get("RUN_QUINT_SEED", []), context)
                    continue
                self.assertEqual(exit_code, 0, context)
                self.assertEqual(env.get("RUN_QUINT_SEED"), [run_value], context)
                if row in (4, 5):
                    self.assertTrue(summary.strip(), f"{context}: row {row} says in the summary why it ends early")
                if row == 5:
                    self.assertIn("specs/", summary, context)


class QuintSeedCopiedStepsTests(QuintSeedJobCase):
    """R-9: the copied steps, the check and the steps that continue on error."""

    def copies(self):
        quint = [s for s in self.ci["jobs"]["quint"]["steps"] if s.get("name") not in NOT_COPIED]
        self.assertEqual(len(quint), 9, "the quint job without the two steps that are not copied")
        copies = [s for s in self.steps if label(s) in COPIED]
        self.assertEqual([label(s) for s in copies], list(COPIED))
        return quint, copies

    def test_copies_the_quint_steps_and_adds_only_the_gate_the_soft_failure_the_ids_and_the_limits(self):
        quint, copies = self.copies()
        for original, copy, step_id in zip(quint, copies, COPIED_IDS):
            name = label(copy)
            with self.subTest(step=name):
                copy = dict(copy)
                if "if" in original:
                    self.assertEqual(copy.get("if"), f"{original['if']} && {RUN_GATE}", name)
                    copy["if"] = original["if"]
                else:
                    self.assertEqual(copy.pop("if", None), RUN_GATE, name)
                self.assertEqual(copy.pop("continue-on-error", None), SOFTEN, name)
                if "id" in original:
                    self.assertEqual(original["id"], step_id, f"{name}: the quint job's own id")
                else:
                    self.assertEqual(copy.pop("id", None), step_id, name)
                limit = copy.pop("timeout-minutes", None)
                self.assertTrue(whole_minutes(limit),
                                f"{name}: timeout-minutes must be a whole number of at least 1, not {limit!r}")
                if original.get("uses") == "actions/cache@v4":
                    self.assertEqual(copy.get("uses"), CACHE_RESTORE, name)
                    copy["uses"] = original["uses"]
                self.assertEqual(copy, original, f"{name} differs from the quint job beyond the designed changes")

    def test_limits_the_steps_to_no_more_than_the_job_together(self):
        _, copies = self.copies()
        for s in (*copies, self.step(SPECS_STEP)):
            self.assertIn("timeout-minutes", s, f"{label(s)} has no timeout-minutes")
        limits = [(label(s), s["timeout-minutes"]) for s in self.steps if "timeout-minutes" in s]
        for name, limit in limits:
            self.assertTrue(whole_minutes(limit),
                            f"{name}: timeout-minutes must be a whole number of at least 1, not {limit!r}")
        job = self.job.get("timeout-minutes")
        self.assertTrue(whole_minutes(job), f"the job's timeout-minutes must be a whole number of at least 1, "
                                            f"not {job!r}")
        total = sum(limit for _, limit in limits)
        self.assertLessEqual(total, job, f"the steps may take {total} minutes together ({limits}); the job's "
                                         f"{job} would cut them off before classify, the artifact and Verdict")

    def test_restores_the_evaluator_cache_and_never_saves_it(self):
        self.assertEqual(self.step(CACHE_RESTORE).get("id"), "evaluator_cache")
        for s in self.steps:
            uses = s.get("uses") or ""
            self.assertFalse(uses.startswith("actions/cache@") or uses.startswith("actions/cache/save@"),
                             f"{label(s)} saves the cache")

    def test_check_step_records_the_exit_code_and_always_succeeds(self):
        specs = self.step(SPECS_STEP)
        self.assertEqual(specs.get("id"), "specs")
        self.assertEqual(specs.get("timeout-minutes"), SPECS_TIMEOUT)
        self.assertEqual(specs.get("continue-on-error"), SOFTEN)
        env = specs.get("env") or {}
        self.assertEqual(env.get("QUINT_FINDINGS"), FINDINGS_PATH)
        for key in ("QUINT_SEED", "QUINT_SAMPLES_FACTOR", "QUINT_SEED_ENFORCE"):
            self.assertNotIn(key, env, f"{key} comes from the job env")
        self.assertTrue(specs["run"].lstrip().startswith("set +e"), "the check step starts with set +e")
        for status in (0, 1, 3):
            with self.subTest(status=status), tempfile.TemporaryDirectory() as temp:
                (Path(temp) / "tools").mkdir()
                (Path(temp) / "tools" / "quint-check-specs.sh").write_text(f"exit {status}\n")
                exit_code, output, _, _, values = self.run_step(SPECS_STEP, dict(JOB_ENV), cwd=temp)
                self.assertEqual(exit_code, 0, output)
                self.assertEqual(values.get("status"), [str(status)], output)

    def test_check_step_runs_only_after_every_preparation_step(self):
        condition = squeeze(self.step(SPECS_STEP).get("if"))
        self.assertEqual(condition, squeeze(SPECS_IF))
        success = set(re.findall(r"steps\.(\w+)\.outcome == 'success'", condition))
        skipped = set(re.findall(r"contains\(fromJSON\('\[\"success\", \"skipped\"\]'\), steps\.(\w+)\.outcome\)",
                                 condition))
        self.assertEqual(success | skipped, set(COPIED_IDS))
        self.assertEqual(skipped, {"bundle", "fetch_evaluator"})

    def test_softens_exactly_the_thirteen_steps(self):
        softened = [label(s) for s in self.steps if "continue-on-error" in s]
        self.assertEqual(softened, list(SOFTENED))
        for s in self.steps:
            if "continue-on-error" in s:
                self.assertEqual(s["continue-on-error"], SOFTEN, label(s))

    def test_embeds_no_expression_in_a_run(self):
        for s in self.steps:
            self.assertNotIn("${{", s.get("run", ""), f"{label(s)} must pass values through env:")


class QuintSeedVerdictTests(QuintSeedJobCase):
    """R-10: Verdict of the second seed over QUINT_SEED_ENFORCE x SPECS_OUTCOME x the outputs of
    classify (2 x 3 x 6 = 36)."""

    ENFORCE = ("false", "true")
    OUTCOMES = ("success", "failure", "skipped")
    CLASSIFIED = {"ok": ("false", "false", "false"), "warning only": ("false", "true", "false"),
                  "finding": ("true", "false", "false"), "broken": ("false", "false", "true"),
                  "finding and broken": ("true", "false", "true"), "no output": ("", "", "")}

    @staticmethod
    def expected(enforce, outcome, findings, warnings, broken):
        """The Verdict table, read from the top: (result, exit code)."""
        if outcome == "skipped":
            result = "not-checked"
        elif "" in (findings, warnings, broken):
            result = "broken"
        elif findings == "true" and broken == "true":
            result = "finding,broken"
        elif findings == "true":
            result = "finding"
        elif broken == "true":
            result = "broken"
        elif warnings == "true":
            result = "warning"
        else:
            result = "ok"
        fails = enforce == "true" and result in ("not-checked", "broken", "finding", "finding,broken")
        return result, 1 if fails else 0

    def test_reads_the_check_outcome_and_the_outputs_of_classify(self):
        verdict = self.step(VERDICT)
        self.assertNotIn("continue-on-error", verdict)
        env = verdict.get("env") or {}
        self.assertEqual({k: env.get(k) for k in ("SPECS_OUTCOME", "FINDINGS", "WARNINGS", "BROKEN")}, {
            "SPECS_OUTCOME": "${{ steps.specs.outcome }}",
            "FINDINGS": "${{ steps.classify.outputs.findings }}",
            "WARNINGS": "${{ steps.classify.outputs.warnings }}",
            "BROKEN": "${{ steps.classify.outputs.broken }}",
        })

    def test_decides_every_combination_as_the_table_says(self):
        self.step(VERDICT)
        combos = list(itertools.product(self.ENFORCE, self.OUTCOMES, self.CLASSIFIED))
        self.assertEqual(len(combos), 36)

        def run(combo):
            enforce, outcome, classified = combo
            findings, warnings, broken = self.CLASSIFIED[classified]
            return self.run_step(VERDICT, dict(JOB_ENV, QUINT_SEED_ENFORCE=enforce, SPECS_OUTCOME=outcome,
                                               FINDINGS=findings, WARNINGS=warnings, BROKEN=broken))
        with ThreadPoolExecutor(max_workers=WORKERS) as pool:
            results = list(pool.map(run, combos))
        for (enforce, outcome, classified), (exit_code, output, _, summary, _) in zip(combos, results):
            result, code = self.expected(enforce, outcome, *self.CLASSIFIED[classified])
            with self.subTest(enforce=enforce, outcome=outcome, classify=classified):
                context = f"QUINT_SEED_ENFORCE={enforce}, SPECS_OUTCOME={outcome}, classify {classified}\n{output}"
                notices = re.findall(r"^::notice title=quint-seed verdict::(.*)$", output, re.M)
                self.assertEqual(notices, [result], context)
                self.assertEqual(exit_code, code, context)
                self.assertIn(result, summary, f"{context}: the summary names the result")


class QuintSeedTrialTests(QuintSeedJobCase):
    """R-11: one step holds the token, no step writes issues, and the job is not required yet."""

    def test_gives_the_token_to_the_evaluator_fetch_only(self):
        holders = [label(s) for s in self.steps if "GH_TOKEN" in (s.get("env") or {})]
        self.assertEqual(holders, ["Fetch the Rust evaluator"])
        self.assertNotIn("GH_TOKEN", self.job.get("env") or {})
        for s in self.steps:
            self.assertIsNone(re.search(r"\bgh\s+(issue|label)\b", s.get("run", "")), f"{label(s)} writes issues")

    def test_is_not_required_during_the_trial(self):
        needs = self.ci["jobs"]["required"]["needs"]
        self.assertNotIn("quint_seed", [needs] if isinstance(needs, str) else needs)


class QuintSeedAfterStepsTests(QuintSeedJobCase):
    """R-16: the steps after the check run unless the run was cancelled, and share one directory."""

    def test_runs_the_steps_after_the_check_unless_cancelled(self):
        for name in (CLASSIFY, PR_SUMMARY, UPLOAD, VERDICT):
            with self.subTest(step=name):
                self.assertEqual(self.step(name).get("if"), AFTER_IF)

    def test_keeps_the_findings_in_the_runner_temp_directory_and_the_artifact(self):
        classify = self.step(CLASSIFY)
        self.assertEqual(classify.get("id"), "classify")
        self.assertEqual(classify.get("env"), {"STATUS": "${{ steps.specs.outputs.status }}",
                                               "SPECS_OUTCOME": "${{ steps.specs.outcome }}",
                                               "FINDINGS_DIR": FINDINGS_PATH})
        self.assertRegex(classify.get("run", ""), r"tools/quint-scheduled-steps\.sh\"?\s+classify\b")
        summary = self.step(PR_SUMMARY)
        self.assertEqual(summary.get("env"), {"FINDINGS_DIR": FINDINGS_PATH,
                                              "FINDINGS": "${{ steps.classify.outputs.findings }}",
                                              "WARNINGS": "${{ steps.classify.outputs.warnings }}",
                                              "BROKEN": "${{ steps.classify.outputs.broken }}",
                                              "PR_NUMBER": "${{ github.event.pull_request.number }}"})
        self.assertRegex(summary.get("run", ""), r"tools/quint-scheduled-steps\.sh\"?\s+pr-summary\b")
        upload = self.step(UPLOAD).get("with") or {}
        self.assertEqual(upload.get("name"), "quint-seed-findings")
        self.assertEqual(upload.get("path"), FINDINGS_PATH)
        self.assertEqual(upload.get("retention-days"), 7)


if __name__ == "__main__":
    unittest.main()
