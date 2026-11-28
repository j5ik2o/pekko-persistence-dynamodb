"""Tests for tools/quint-check-specs.sh with a fake quint.

The fake reads `// fake: ...` lines of the spec it is given:
  // fake: typecheck-fail
  // fake: module <name>                     (default: the file name)
  // fake: runs <name> ...                   (the `run` definitions of the module)
  // fake: passing <n>                       (default: the number of runs)
  // fake: test-fail [<name> ...]         (with names, those tests fail in the form of
                                           quint 0.32.0: `1) <name> failed after ...`,
                                           `N failed` and `error: Tests failed`; without
                                           names, quint exits 1 with no list of failures)
  // fake: run <init> <ok|violation|error> [max=<n>] [state1=no] [joined] [violated=<name>]
                                          [witness=<name>:<n>,...]
A violating run prints `  ❌ <name>` after [violation] when violated= is given, as
quint 0.32.0 does with --invariants, and prints the Witnesses block as quint does.
The run behaviour is chosen by the --init argument (default: init). Every call is
logged to $FAKE_QUINT_LOG as one JSON array of arguments."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import itertools
import json
import os
from pathlib import Path
import random
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "quint-check-specs.sh"
NO_SEED_FIXTURE = ROOT / "tools" / "tests" / "data" / "quint_check_specs_no_seed.json"

FAKE_QUINT = r'''#!/usr/bin/env python3
import json, os, re, sys

sys.stdout.reconfigure(encoding="utf-8")
args = sys.argv[1:]
with open(os.environ["FAKE_QUINT_LOG"], "a") as log:
    log.write(json.dumps(args) + "\n")
if args == ["--version"]:
    print(os.environ.get("FAKE_QUINT_VERSION", "0.32.0"))
    sys.exit(0)
command, spec = args[0], next(a for a in args[1:] if a.endswith(".qnt"))
directives = [line.split("// fake:", 1)[1].split() for line in open(spec) if "// fake:" in line]
def directive(name):
    return next((d[1:] for d in directives if d[0] == name), None)
base = os.path.basename(spec)[:-4]
runs = directive("runs") or []

def value(flag, default=None):
    for i, a in enumerate(args):
        if a == flag:
            return args[i + 1]
        if a.startswith(flag + "="):
            return a.split("=", 1)[1]
    return default

if command == "typecheck":
    sys.exit(1 if directive("typecheck-fail") is not None else 0)
if command == "parse":
    module = (directive("module") or [base])[0]
    ir = {"modules": [{"name": module, "declarations":
          [{"qualifier": "run", "name": r} for r in runs] + [{"qualifier": "val", "name": "helper"}]}]}
    open(value("--out"), "w").write(json.dumps(ir))
    sys.exit(0)
if command == "test":
    failed = directive("test-fail")
    passing = int((directive("passing") or [len(runs) - len(failed or [])])[0])
    print(f"  {base}")
    for r in runs:
        if failed and r in failed:
            print(f"    {failed.index(r) + 1}) {r} failed after 1 test(s)")
        else:
            print(f"    ok {r} passed 1 test(s)")
    print(f"  {passing} passing (1ms)")
    if failed:
        print(f"  {len(failed)} failed")
        print("")
        for i, r in enumerate(failed, 1):
            print(f"  {i}) {r}:")
            print("       Error [QNT508]: Expect condition does not hold true")
            print(f"    Use --seed={value('--seed')} --match={r} to repeat.")
        print("error: Tests failed")
    sys.exit(1 if failed is not None else 0)
if command == "run":
    sys.stdin.read()   # a quint that reads stdin must not eat the rest of ci-runs.txt
    init = value("--init", "init")
    plan = next((d[1:] for d in directives if d[0] == "run" and d[1] == init), ["init", "ok"])
    outcome, options = plan[1], dict(o.split("=", 1) if "=" in o else (o, "yes") for o in plan[2:])
    verbose = value("--verbosity") == "2"
    witnesses = dict(w.split(":") for w in options.get("witness", "").split(",") if w)
    listed = []
    for i, a in enumerate(args):
        if a == "--witnesses":
            listed = []
            for b in args[i + 1:]:
                if b.startswith("--"):
                    break
                listed.append(b)
    def print_witnesses():
        if listed:
            print("Witnesses:")
            for w in listed:
                if w in witnesses:
                    print(f"{w} was witnessed in {witnesses[w]} trace(s) out of 10 explored (10.00%)")
    if outcome == "error":
        print("error: [QNT404] Name 'x' not found")
        sys.exit(1)
    if verbose:
        print("An example execution:")
        print("[State 0]")
        if options.get("state1", "yes") == "yes":
            print("[State 1]")
    if outcome == "violation":
        print("[violation] Found an issue (1ms at 10 traces/second).")
        if "violated" in options:
            print(f"  \u274c {options['violated']}")
        print_witnesses()
        print("Use --seed=0x1 --backend=rust to reproduce.")
        print("error: Invariant violated")
        sys.exit(1)
    prefix = "Running... 57 samples/s" if "joined" in options else ""
    print(f"{prefix}[ok] No violation found (1ms at 10 traces/second).")
    if verbose and "max" in options and options["max"] != "none":
        print(f"Trace length statistics: max={options['max']}, min=1, average=1.00")
    print_witnesses()
    print("Use --seed=0x1 --backend=rust to reproduce.")
    sys.exit(0)
sys.exit(2)
'''

SPEC = "module spec {}\n// fake: run init ok max=5 witness=wA:4\n"
TEST = "module spec_test {}\n// fake: runs aTest bTest\n"
RUNS = "# comment\n\npass spec.qnt --invariant safety --max-samples 10 --max-steps 5 --seed 0x7 --witnesses wA\n"


class QuintCheckSpecsTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        (self.root / "package-lock.json").write_text(json.dumps(
            {"packages": {"node_modules/@informalsystems/quint": {"version": "0.32.0"}}}))
        self.quint = self.root / "fake-quint"
        self.quint.write_text(FAKE_QUINT)
        self.quint.chmod(0o755)
        self.log = self.root / "quint-calls"
        self.dir = self.root / "specs" / "one"
        self.write("spec.qnt", SPEC)
        self.write("spec_test.qnt", TEST)
        self.write("ci-runs.txt", RUNS)

    def write(self, name, text, directory=None):
        path = (directory or self.dir) / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        return path

    def check(self, **env):
        result = subprocess.run(["bash", str(SCRIPT)], cwd=self.root, capture_output=True, text=True,
                                env=dict(os.environ, QUINT=str(self.quint), QUINT_SPECS_DIR="specs",
                                         FAKE_QUINT_LOG=str(self.log), **env))
        return result, result.stdout + result.stderr

    def calls(self, command):
        if not self.log.exists():
            return []
        return [c for c in map(json.loads, self.log.read_text().splitlines()) if c[0] == command]

    def assert_fails(self, message, **env):
        result, out = self.check(**env)
        self.assertEqual(result.returncode, 1, out)
        self.assertIn(message, out)
        return out

    def test_passes_and_runs_every_step_with_the_fixed_seed(self):
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)
        self.assertIn("Every Quint spec passed.", out)
        self.assertEqual(sorted(c[1] for c in self.calls("typecheck")), ["specs/one/spec.qnt", "specs/one/spec_test.qnt"])
        self.assertEqual(self.calls("test"), [["test", "specs/one/spec_test.qnt", "--main", "spec_test",
                                               "--seed", "0x7", "--max-samples", "10000"]])
        run = self.calls("run")
        self.assertEqual(len(run), 1)
        self.assertEqual(run[0][:2], ["run", "specs/one/spec.qnt"])
        self.assertEqual(run[0][-1], "--verbosity=2")
        self.assertIn("wA was witnessed in 4 trace(s)", out)

    def test_runs_every_line_when_quint_reads_stdin(self):
        self.write("ci-runs.txt", RUNS + RUNS.splitlines()[-1].replace("--seed 0x7", "--seed 0x8") + "\n")
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)
        self.assertEqual(len(self.calls("run")), 2)

    def test_reads_the_flag_equals_value_form(self):
        self.write("ci-runs.txt", "pass spec.qnt --invariant=safety --max-samples=10 --max-steps=5 --seed=0x7\n")
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)

    def test_accepts_ok_joined_to_a_progress_bar(self):
        self.write("spec.qnt", SPEC.replace("max=5", "max=5 joined"))
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)

    def test_fails_on_another_quint_version(self):
        out = self.assert_fails("quint 0.31.0 is not the 0.32.0 that package-lock.json pins", FAKE_QUINT_VERSION="0.31.0")
        self.assertEqual(self.calls("typecheck"), [])

    def test_fails_without_any_spec(self):
        for path in self.dir.iterdir():
            path.unlink()
        self.assert_fails("::error::No Quint spec matched specs/*/*.qnt")

    def test_fails_on_a_spec_outside_specs_dir_file(self):
        for place in (self.root / "specs" / "top.qnt", self.root / "specs" / "one" / "deep" / "x.qnt"):
            with self.subTest(place=str(place)):
                place.parent.mkdir(parents=True, exist_ok=True)
                place.write_text(SPEC)
                self.assert_fails("a spec must be at specs/<dir>/<file>.qnt, with no name")
                place.unlink()

    def test_fails_on_a_typecheck_error_and_checks_the_other_directories(self):
        self.write("spec.qnt", SPEC + "// fake: typecheck-fail\n")
        other = self.root / "specs" / "two"
        self.write("spec.qnt", SPEC, other)
        self.write("spec_test.qnt", TEST, other)
        self.write("ci-runs.txt", RUNS, other)
        out = self.assert_fails("::error file=specs/one/spec.qnt::quint typecheck failed")
        self.assertIn("::error file=specs/one::quint check failed", out)
        self.assertNotIn("::error file=specs/two::", out)
        self.assertIn("specs/two/spec.qnt", [c[1] for c in self.calls("run")])

    def test_fails_without_a_test_file(self):
        (self.dir / "spec_test.qnt").unlink()
        self.assert_fails("specs/one has no *_test.qnt")

    def test_fails_on_a_run_that_quint_test_skips(self):
        self.write("spec_test.qnt", TEST.replace("bTest", "rejectedStaysAtHead"))
        self.assert_fails("do not end in Test: rejectedStaysAtHead")

    def test_fails_on_a_test_file_without_runs(self):
        self.write("spec_test.qnt", "module spec_test {}\n")
        self.assert_fails("module spec_test defines no run")

    def test_fails_when_quint_test_passes_fewer_tests_than_runs(self):
        self.write("spec_test.qnt", TEST + "// fake: passing 1\n")
        self.assert_fails("quint test passed 1 test(s) but module spec_test defines 2 run(s)")

    def test_fails_when_quint_test_fails(self):
        self.write("spec_test.qnt", TEST + "// fake: test-fail\n")
        self.assert_fails("::error file=specs/one/spec_test.qnt::quint test failed")

    def test_fails_when_no_module_is_named_after_the_test_file(self):
        self.write("spec_test.qnt", TEST + "// fake: module other\n")
        self.assert_fails("no module is named spec_test")

    def test_fails_without_ci_runs(self):
        (self.dir / "ci-runs.txt").unlink()
        self.assert_fails("specs/one/ci-runs.txt is missing")

    def test_fails_on_a_spec_that_no_line_runs(self):
        self.write("other.qnt", SPEC)
        self.assert_fails("specs/one/ci-runs.txt runs no quint run of other.qnt")

    def test_fails_on_lines_that_check_less_than_they_seem(self):
        line = "pass spec.qnt --invariant safety --max-samples 10 --max-steps 5 --seed 0x7"
        cases = {
            line.replace(" --seed 0x7", ""): "line 1: --seed is required",
            line.replace(" --max-samples 10", ""): "line 1: --max-samples is required",
            line.replace(" --max-steps 5", ""): "line 1: --max-steps is required",
            line.replace(" --invariant safety", ""): "line 1: --invariant or --invariants is required",
            line.replace("--invariant safety", "--invariant"): "line 1: --invariant or --invariants is required",
            line.replace("--invariant safety", "--invariant="): "line 1: --invariant or --invariants is required",
            line.replace("--seed 0x7", "--seed").replace("--invariant safety --", "--invariant safety --seed --"):
                "line 1: --seed is required",
            line.replace("--invariant safety", "--invariant true"): "line 1: the invariant 'true' checks nothing",
            line.replace("--invariant safety", "--invariants a true"): "line 1: the invariant 'true' checks nothing",
            line.replace("--max-samples 10", "--max-samples 1"): "line 1: --max-samples must be 2 or more, not '1'",
            line.replace("--max-samples 10", "--max-samples=1"): "line 1: --max-samples must be 2 or more, not '1'",
            line.replace("--max-steps 5", "--max-steps 0"): "line 1: --max-steps must be 1 or more, not '0'",
            line + " --verbosity 3": "line 1: do not set --verbosity",
            line.replace("pass ", "fail "): "line 1: the first word must be pass or violation",
            line.replace("spec.qnt", "../one/spec.qnt"): "line 1: ../one/spec.qnt is not a .qnt file of specs/one",
            line.replace("spec.qnt", "missing.qnt"): "line 1: missing.qnt is not a .qnt file of specs/one",
            "pass": "line 1: expected '<pass|violation> <file> <args>'",
        }
        for text, message in cases.items():
            with self.subTest(line=text):
                self.write("ci-runs.txt", text + "\n")
                self.assert_fails(message)

    def test_does_not_expand_the_arguments_of_a_line(self):
        (self.root / "wA-file").write_text("")
        self.write("ci-runs.txt", "pass spec.qnt --invariant safety --max-samples 10 --max-steps 5 --seed 0x7 "
                                  "--hide w* $(touch pwned)\n")
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)
        self.assertIn("w*", self.calls("run")[0])
        self.assertIn("$(touch", self.calls("run")[0])
        self.assertFalse((self.root / "pwned").exists())

    def test_fails_when_a_pass_line_finds_a_violation(self):
        self.write("spec.qnt", SPEC.replace("run init ok", "run init violation"))
        self.assert_fails("line 3: quint run failed (exit 1)")

    def test_fails_when_no_trace_takes_a_step(self):
        self.write("spec.qnt", SPEC.replace("max=5", "max=1"))
        self.assert_fails("line 3: no trace took a step (max trace length 1)")

    def test_fails_without_trace_length_statistics(self):
        self.write("spec.qnt", SPEC.replace("max=5", "max=none"))
        self.assert_fails("line 3: quint run printed no trace length statistics")

    def test_counts_a_witness_that_is_an_expression(self):
        self.write("spec.qnt", SPEC.replace("witness=wA:4", "witness=not(wA):3"))
        self.write("ci-runs.txt", RUNS.replace("--witnesses wA", "--witnesses not(wA)"))
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)
        self.write("spec.qnt", SPEC.replace("witness=wA:4", "witness=not(wA):0"))
        self.assert_fails("line 3: witness not(wA) was seen in")

    def test_fails_on_a_spec_with_a_name_that_starts_with_a_dot(self):
        for place in (self.dir / ".draft.qnt", self.root / "specs" / ".hidden" / "x.qnt"):
            with self.subTest(place=str(place)):
                place.parent.mkdir(parents=True, exist_ok=True)
                place.write_text(SPEC)
                self.assert_fails("with no name that starts with a dot")
                place.unlink()

    def test_fails_on_a_witness_that_no_trace_sees(self):
        for witness in ("witness=wA:0", "witness=wB:3"):
            with self.subTest(witness=witness):
                self.write("spec.qnt", SPEC.replace("witness=wA:4", witness))
                self.assert_fails("line 3: witness wA was seen in")

    def test_accepts_a_violation_line_whose_counterexample_takes_a_step(self):
        self.write("spec.qnt", SPEC + "// fake: run initBad violation\n")
        self.write("ci-runs.txt", RUNS + "violation spec.qnt --init initBad --invariant noLoss "
                                         "--max-samples 10 --max-steps 5 --seed 0x7\n")
        result, out = self.check()
        self.assertEqual(result.returncode, 0, out)

    def test_fails_on_a_violation_line_that_finds_no_violation(self):
        self.write("ci-runs.txt", RUNS + "violation spec.qnt --invariant noLoss --max-samples 10 --max-steps 5 --seed 0x7\n")
        self.assert_fails("line 4: quint run found no violation, but the line expects one")

    def test_fails_on_a_violation_line_that_fails_for_another_reason(self):
        self.write("spec.qnt", SPEC + "// fake: run initBad error\n")
        self.write("ci-runs.txt", RUNS + "violation spec.qnt --init initBad --invariant noLoss "
                                         "--max-samples 10 --max-steps 5 --seed 0x7\n")
        self.assert_fails("line 4: quint run failed without an invariant violation")

    def test_fails_on_a_violation_in_the_initial_state(self):
        self.write("spec.qnt", SPEC + "// fake: run initBad violation state1=no\n")
        self.write("ci-runs.txt", RUNS + "violation spec.qnt --init initBad --invariant noLoss "
                                         "--max-samples 10 --max-steps 5 --seed 0x7\n")
        self.assert_fails("line 4: the counterexample takes no step")



# --- The scheduled check (#1038): QUINT_SEED, QUINT_SAMPLES_FACTOR, QUINT_FINDINGS ---
#
# Design: docs/design/quint-scheduled.md, "スクリプトの変更", "結果の分け方" and "性質（テスト）".
# Each check below builds its own temporary root with one specs/one directory, so the
# combinations can run in parallel.

LIST = "specs/one/ci-runs.txt"
SPEC_FILE = "specs/one/spec.qnt"
TEST_FILE = "specs/one/spec_test.qnt"
LINE_ARGS = ["--invariant", "safety", "--max-samples", "10", "--max-steps", "5", "--seed", "0x7", "--witnesses", "wA"]
STABLE_ARGS = ["--invariant", "safety", "--max-steps", "5", "--witnesses", "wA"]
CLEARED_ENV = ("QUINT_SEED", "QUINT_SAMPLES_FACTOR", "QUINT_FINDINGS", "GITHUB_STEP_SUMMARY", "GITHUB_OUTPUT")
WORKERS = 4

# The axes of the 192 combinations (2 x 6 x 2 x 4 x 2).
LINE_KINDS = ("pass", "violation")
RUN_PLANS = {                       # run result -> the fake's plan for `quint run`
    "ok": "ok max=5",
    "violation": "violation",
    "error": "error",
    "max=1": "ok max=1",
    "state1=no": "violation state1=no",
    "max=none": "ok max=none",
}
WITNESS_COUNTS = (0, 4)
TEST_PLANS = {                      # quint test -> the lines added to the test file
    "pass": "",
    "named-fail": "// fake: test-fail bTest cTest\n",
    "count-mismatch": "// fake: passing 2\n",
    "unnamed-fail": "// fake: test-fail\n",
}
SEEDED = {"QUINT_SEED": "0x1038", "QUINT_SAMPLES_FACTOR": "3"}


def combination_files(kind, run, witnesses, test):
    return {
        "spec.qnt": f"module spec {{}}\n// fake: run init {RUN_PLANS[run]} witness=wA:{witnesses}\n",
        "spec_test.qnt": "module spec_test {}\n// fake: runs aTest bTest cTest\n" + TEST_PLANS[test],
        "ci-runs.txt": f"{kind} spec.qnt {' '.join(LINE_ARGS)}\n",
    }


def run_script(files, env=None, script=SCRIPT, findings=False):
    """Runs the check in a new root that holds specs/one/<files>. Returns a dict with
    the exit code, the output (stdout and stderr in order), the quint calls and, with
    findings=True, the rows that the check wrote to $QUINT_FINDINGS."""
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        (root / "package-lock.json").write_text(json.dumps(
            {"packages": {"node_modules/@informalsystems/quint": {"version": "0.32.0"}}}))
        quint = root / "fake-quint"
        quint.write_text(FAKE_QUINT)
        quint.chmod(0o755)
        for name, text in files.items():
            path = root / "specs" / "one" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
        full = {k: v for k, v in os.environ.items() if k not in CLEARED_ENV}
        # LC_ALL=C fixes the order of the globs, which the output of R-2 shows.
        full.update(LC_ALL="C", QUINT=str(quint), QUINT_SPECS_DIR="specs", FAKE_QUINT_LOG=str(root / "quint-calls"),
                    GITHUB_STEP_SUMMARY=str(root / "step-summary"), GITHUB_OUTPUT=str(root / "github-output"))
        if findings:
            full["QUINT_FINDINGS"] = str(root / "findings")
        full.update(env or {})
        result = subprocess.run(["bash", str(script)], cwd=root, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, env=full)
        log = root / "quint-calls"
        calls = [json.loads(c) for c in log.read_text().splitlines()] if log.exists() else []
        out = {"exit": result.returncode, "output": result.stdout.replace(temp, "<root>"), "calls": calls}
        if findings:
            directory = root / "findings"
            out["started"] = (directory / "started").read_text() if (directory / "started").is_file() else None
            for name in ("findings", "warnings", "errors"):
                path = directory / f"{name}.jsonl"
                out[name] = [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []
            out["outputs"] = {str(r.get("output")): (directory / str(r.get("output"))).is_file()
                              for r in out["findings"] + out["warnings"]}
        return out


def run_all(jobs):
    """Runs (files, env, findings) jobs in parallel, in order."""
    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        return list(pool.map(lambda job: run_script(job[0], job[1], findings=job[2]), jobs))


def normalize(output):
    """Drops the run times that the check prints, so the output of a combination is stable."""
    output = re.sub(r", exit (\d+), \d+s: quint run ", r", exit \1, <n>s: quint run ", output)
    return re.sub(r"^(specs/[^:\n]+): \d+s$", r"\1: <n>s", output, flags=re.M)


def expected_line(kind, run):
    """The result of one ci-runs.txt line with QUINT_SEED, as the table of 結果の分け方 says:
    ("ok",), ("finding", "invariant"), ("warning", "control", <reason>) or ("broken",)."""
    if kind == "pass":
        if run in ("violation", "state1=no"):
            return ("finding", "invariant")   # with or without [State 1]
        if run == "ok":
            return ("ok",)                    # exit 0, [ok], max=5
        return ("broken",)                    # max=1, no statistics, error
    if run == "violation":
        return ("ok",)                        # exit 1, violation, [State 1]
    if run == "state1=no":
        return ("warning", "control", "initial-state-only")
    if run in ("ok", "max=1", "max=none"):
        return ("warning", "control", "no-violation")
    return ("broken",)                        # error


def expected_test(test):
    """The result of the *_test.qnt with QUINT_SEED, as the table of 結果の分け方 says."""
    return {"pass": ("ok",), "named-fail": ("finding", "test", ["bTest", "cTest"]),
            "count-mismatch": ("broken",), "unnamed-fail": ("broken",)}[test]


def expected_rows(kind, run, witnesses, test):
    """The rows of findings.jsonl, warnings.jsonl and errors.jsonl, and the exit code."""
    findings, warnings, errors = Counter(), Counter(), set()
    line = expected_line(kind, run)
    if line[0] == "finding":
        findings[("invariant", None, SPEC_FILE)] += 1
    elif line[0] == "warning":
        warnings[("control", line[2], SPEC_FILE)] += 1
    elif line[0] == "broken":
        errors.add(LIST)
    if line[0] == "ok" and witnesses == 0:
        warnings[("witness", "wA", SPEC_FILE)] += 1
    unit = expected_test(test)
    if unit[0] == "finding":
        for name in unit[2]:
            findings[("test", name, TEST_FILE)] += 1
    elif unit[0] == "broken":
        errors.add(TEST_FILE)
    exit_code = 1 if findings or errors else 0
    return findings, warnings, errors, exit_code


def seeded_args(args, seed, factor):
    """args with every --seed value replaced and every --max-samples value multiplied."""
    out, i = [], 0
    while i < len(args):
        a = args[i]
        if a in ("--seed", "--max-samples") and i + 1 < len(args):
            out += [a, seed if a == "--seed" else str(int(args[i + 1]) * factor)]
            i += 2
            continue
        if a.startswith("--seed="):
            a = "--seed=" + seed
        elif a.startswith("--max-samples="):
            a = "--max-samples=" + str(int(a.split("=", 1)[1]) * factor)
        out.append(a)
        i += 1
    return out


def without_verbosity(call):
    return [a for a in call if a != "--verbosity=2"]


def split_flags(args, flags=("--seed", "--max-samples")):
    """(the other words in order, {flag: [values]}) for the two forms of each flag."""
    rest, values, i = [], {f: [] for f in flags}, 0
    while i < len(args):
        a = args[i]
        if a in flags and i + 1 < len(args) and not args[i + 1].startswith("--"):
            values[a].append(args[i + 1])
            i += 2
            continue
        flag = a.split("=", 1)[0]
        if "=" in a and flag in flags:
            values[flag].append(a.split("=", 1)[1])
        else:
            rest.append(a)
        i += 1
    return rest, values


class QuintCheckSpecsSeededTests(unittest.TestCase):
    """R-1, R-3 and R-4: these fail until tools/quint-check-specs.sh reads QUINT_SEED."""

    def assert_started(self, result, seed, context):
        self.assertIsNotNone(result["started"],
                             f"{context}: QUINT_FINDINGS has no `started`, so the check did not run as the "
                             f"scheduled check\n{result['output'][-2000:]}")
        self.assertIn(seed, result["started"], context)

    def test_classifies_every_unit_of_every_combination(self):
        """R-1: the 96 seeded combinations of the 192 (the other 96 are R-2)."""
        combos = list(itertools.product(LINE_KINDS, RUN_PLANS, WITNESS_COUNTS, TEST_PLANS))
        results = run_all([(combination_files(*c), SEEDED, True) for c in combos])
        for combo, result in zip(combos, results):
            with self.subTest(line=combo[0], run=combo[1], witnesses=combo[2], test=combo[3]):
                context = f"combination {combo}"
                self.assert_started(result, "0x1038", context)
                findings, warnings, errors, exit_code = expected_rows(*combo)
                self.assertEqual(result["exit"], exit_code, f"{context}\n{result['output'][-3000:]}")
                self.assertEqual(Counter((r.get("kind"), r.get("name"), r.get("file")) for r in result["findings"]),
                                 findings, context)
                self.assertEqual(
                    Counter((r.get("kind"), r.get("name") if r.get("kind") == "witness" else r.get("reason"),
                             r.get("file")) for r in result["warnings"]), warnings, context)
                self.assertEqual({r.get("file") for r in result["errors"]}, errors, context)
                for row in result["errors"]:
                    self.assertIsInstance(row.get("message"), str, context)
                for row in result["warnings"]:
                    fields = {"kind", "list", "line", "file", "args", "stable_args", "output"}
                    fields.add("name" if row.get("kind") == "witness" else "reason")
                    self.assertLessEqual(fields, set(row), context)
                    self.assertTrue(result["outputs"][str(row["output"])],
                                    f"{context}: the output {row['output']} of a warning is not in QUINT_FINDINGS")
                for row in result["findings"]:
                    self.assertEqual(set(row), {"kind", "list", "line", "file", "args", "stable_args", "name",
                                                "output"}, context)
                    self.assertTrue(result["outputs"][str(row["output"])],
                                    f"{context}: the output {row['output']} of a finding is not in QUINT_FINDINGS")
                    if row["kind"] == "invariant":
                        self.assertEqual((row["list"], int(row["line"])), (LIST, 1), context)
                        self.assertEqual(without_verbosity(row["args"]), seeded_args(LINE_ARGS, "0x1038", 3), context)
                        self.assertEqual(row["stable_args"], STABLE_ARGS, context)

    def test_runs_quint_with_the_seed_and_the_multiplied_samples(self):
        result = run_script(combination_files("pass", "ok", 4, "pass"), SEEDED, findings=True)
        self.assert_started(result, "0x1038", "pass line")
        self.assertEqual(result["exit"], 0, result["output"])
        tests = [c for c in result["calls"] if c[0] == "test"]
        self.assertEqual(tests, [["test", TEST_FILE, "--main", "spec_test", "--seed", "0x1038",
                                  "--max-samples", "30000"]])
        runs = [c for c in result["calls"] if c[0] == "run"]
        self.assertEqual([without_verbosity(c) for c in runs], [["run", SPEC_FILE] + seeded_args(LINE_ARGS, "0x1038", 3)])

    def test_names_the_invariant_that_quint_names(self):
        files = combination_files("pass", "violation", 4, "pass")
        files["spec.qnt"] = "module spec {}\n// fake: run init violation violated=liveness witness=wA:4\n"
        files["ci-runs.txt"] = files["ci-runs.txt"].replace("--invariant safety", "--invariants safety liveness")
        result = run_script(files, SEEDED, findings=True)
        self.assert_started(result, "0x1038", "--invariants line")
        self.assertEqual([(r.get("kind"), r.get("name")) for r in result["findings"]], [("invariant", "liveness")])
        self.assertEqual(result["exit"], 1, result["output"])

    def test_fails_on_half_of_the_scheduled_environment(self):
        """R-3: QUINT_SAMPLES_FACTOR or QUINT_FINDINGS without QUINT_SEED; an empty QUINT_SEED is no seed."""
        cases = [{"QUINT_SAMPLES_FACTOR": "3"}, {"QUINT_SEED": "", "QUINT_SAMPLES_FACTOR": "3"}]
        jobs = [(combination_files("pass", "ok", 4, "pass"), env, False) for env in cases]
        jobs += [(combination_files("pass", "ok", 4, "pass"), env, True) for env in ({}, {"QUINT_SEED": ""})]
        for job, result in zip(jobs, run_all(jobs)):
            with self.subTest(env=job[1], findings=job[2]):
                self.assertEqual(result["exit"], 1, result["output"])
                self.assertIn("::error::", result["output"])
                self.assertEqual([c for c in result["calls"] if c != ["--version"]], [], "quint must not run")

    def test_fails_on_a_malformed_seed_or_factor(self):
        """R-3: abc, 0x, 17 digits, upper case for QUINT_SEED; 0, 6, abc for QUINT_SAMPLES_FACTOR."""
        cases = [{"QUINT_SEED": seed} for seed in ("abc", "0x", "0x" + "1" * 17, "0xABC")]
        cases += [{"QUINT_SEED": "0x1038", "QUINT_SAMPLES_FACTOR": factor} for factor in ("0", "6", "abc")]
        jobs = [(combination_files("pass", "ok", 4, "pass"), env, True) for env in cases]
        for job, result in zip(jobs, run_all(jobs)):
            with self.subTest(env=job[1]):
                self.assertEqual(result["exit"], 1, result["output"])
                self.assertIn("::error::", result["output"])
                self.assertEqual([c for c in result["calls"] if c != ["--version"]], [], "quint must not run")

    def test_accepts_the_bounds_of_the_seed_and_the_factor(self):
        cases = [("0x0", "1"), ("0x" + "f" * 16, "5"), ("0x1038", "")]
        jobs = [(combination_files("pass", "ok", 4, "pass"), {"QUINT_SEED": seed, "QUINT_SAMPLES_FACTOR": factor}, True)
                for seed, factor in cases]
        for (seed, factor), result in zip(cases, run_all(jobs)):
            with self.subTest(seed=seed, factor=factor):
                self.assert_started(result, seed, f"seed {seed}")
                self.assertEqual(result["exit"], 0, result["output"])
                runs = [without_verbosity(c) for c in result["calls"] if c[0] == "run"]
                self.assertEqual(runs, [["run", SPEC_FILE] + seeded_args(LINE_ARGS, seed, int(factor or "1"))])

    def test_substitutes_the_seed_and_the_samples_of_generated_lines(self):
        """R-4 with QUINT_SEED: hundreds of generated argument lists."""
        lines, jobs, seeds = generated_batches()
        results = run_all([(files, {"QUINT_SEED": seed, "QUINT_SAMPLES_FACTOR": str(factor)}, True)
                           for files, (seed, factor) in zip(jobs, seeds)])
        for batch, ((seed, factor), result) in enumerate(zip(seeds, results)):
            self.assert_started(result, seed, f"batch {batch}")
            runs = {c[c.index("--hide") + 1]: without_verbosity(c[2:]) for c in result["calls"] if c[0] == "run"}
            for n, line in enumerate(lines[batch], 1):
                with self.subTest(batch=batch, line=n, args=line["args"]):
                    marker = line["marker"]
                    if line["valid"] and not line["duplicate"]:
                        self.assertIn(marker, runs, "a valid line must run")
                        rest, values = split_flags(runs[marker])
                        old_rest, old_values = split_flags(line["args"])
                        self.assertEqual(values["--seed"], [seed])
                        self.assertEqual(values["--max-samples"], [str(int(v) * factor) for v in old_values["--max-samples"]])
                        self.assertEqual(rest, old_rest, "the other words must not change, nor their order")
                    else:
                        self.assertNotIn(marker, runs, "a line that fails the line check or repeats a flag must not run")
                        self.assertTrue(any(r.get("file") == LIST and f"line {n}:" in str(r.get("message"))
                                            for r in result["errors"]),
                                        f"errors.jsonl has no row for line {n}: {result['errors']}")

    def test_marks_a_repeated_seed_or_samples_as_broken(self):
        line = "pass spec.qnt --invariant safety --max-samples 10 --max-steps 5 --seed 0x7"
        cases = [line + " --seed=0x8", line + " --seed 0x8", line + " --max-samples=20", line + " --max-samples 20"]
        jobs = []
        for text in cases:
            files = combination_files("pass", "ok", 4, "pass")
            files["ci-runs.txt"] = text + "\n"
            jobs.append((files, SEEDED, True))
        for text, result in zip(cases, run_all(jobs)):
            with self.subTest(line=text):
                self.assert_started(result, "0x1038", text)
                self.assertEqual(result["exit"], 1, result["output"])
                self.assertEqual([c for c in result["calls"] if c[0] == "run"], [])
                self.assertEqual({r.get("file") for r in result["errors"]}, {LIST})
                self.assertEqual(result["findings"], [])

    def test_keeps_stable_args_apart_from_the_seed_and_the_samples(self):
        """R-4: stable_args does not depend on the seed or the samples; any other argument changes it."""
        base = "--invariant safety --max-samples 10 --max-steps 5 --seed 0x7 --witnesses wA"
        cases = [
            (base, {"QUINT_SEED": "0x1", "QUINT_SAMPLES_FACTOR": "1"}, "same"),
            (base.replace("--seed 0x7", "--seed=0x9").replace("--max-samples 10", "--max-samples=20"),
             {"QUINT_SEED": "0x2", "QUINT_SAMPLES_FACTOR": "3"}, "same"),
            (base.replace("--max-steps 5", "--max-steps 6"), {"QUINT_SEED": "0x1"}, "other"),
            (base.replace("--invariant safety", "--invariant liveness"), {"QUINT_SEED": "0x1"}, "other"),
            (base + " --init init", {"QUINT_SEED": "0x1"}, "other"),
        ]
        jobs = []
        for args, env, _ in cases:
            files = combination_files("pass", "violation", 4, "pass")
            files["ci-runs.txt"] = f"pass spec.qnt {args}\n"
            jobs.append((files, env, True))
        for (args, env, kind), result in zip(cases, run_all(jobs)):
            with self.subTest(args=args, env=env):
                self.assert_started(result, env["QUINT_SEED"], args)
                self.assertEqual(len(result["findings"]), 1, result["output"])
                stable = result["findings"][0]["stable_args"]
                if kind == "same":
                    self.assertEqual(stable, STABLE_ARGS)
                else:
                    self.assertNotEqual(stable, STABLE_ARGS)

    def test_keeps_a_separate_output_for_every_finding_and_warning(self):
        """Two invariant findings, two test findings and two control warnings in one check: every
        row names its own output file, and that file holds the counterexample of that row."""
        invariant_names = ("invFirst", "invSecond")
        control_names = ("ctlFirst", "ctlSecond")
        plans = [f"// fake: run {name}Init violation violated={name}\n" for name in invariant_names]
        plans += [f"// fake: run {name}Init violation state1=no violated={name}\n" for name in control_names]
        common = "--invariant safety --max-samples 10 --max-steps 5 --seed 0x7"
        lines = [f"pass spec.qnt --init {name}Init {common}\n" for name in invariant_names]
        lines += [f"violation spec.qnt --init {name}Init {common}\n" for name in control_names]
        files = {
            "spec.qnt": "module spec {}\n" + "".join(plans),
            "spec_test.qnt": "module spec_test {}\n// fake: runs aTest bTest cTest\n" + TEST_PLANS["named-fail"],
            "ci-runs.txt": "".join(lines),
        }
        with tempfile.TemporaryDirectory() as temp:
            findings_dir = Path(temp) / "findings"
            result = run_script(files, {**SEEDED, "QUINT_FINDINGS": str(findings_dir)}, findings=False)
            self.assert_started({"started": (findings_dir / "started").read_text()
                                 if (findings_dir / "started").is_file() else None,
                                 "output": result["output"]}, "0x1038", "two findings and two warnings")
            rows = {}
            for name in ("findings", "warnings"):
                path = findings_dir / f"{name}.jsonl"
                rows[name] = [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []
            outputs = {name: (findings_dir / name).read_text() if (findings_dir / name).is_file() else None
                       for name in {str(r.get("output")) for r in rows["findings"] + rows["warnings"]}}
        context = f"{rows}\n{result['output'][-3000:]}"
        self.assertEqual(sorted((r.get("kind"), r.get("name")) for r in rows["findings"]),
                         sorted([("invariant", n) for n in invariant_names] + [("test", "bTest"), ("test", "cTest")]),
                         context)
        self.assertEqual(sorted((r.get("kind"), r.get("reason"), r.get("line")) for r in rows["warnings"]),
                         [("control", "initial-state-only", 3), ("control", "initial-state-only", 4)], context)
        names = [r.get("output") for r in rows["findings"] + rows["warnings"]]
        self.assertEqual(len(set(names)), len(names),
                         f"two rows name the same output file, so a later output overwrote an earlier one: {names}")
        for row in rows["findings"] + rows["warnings"]:
            with self.subTest(kind=row.get("kind"), name=row.get("name"), line=row.get("line")):
                text = outputs[str(row["output"])]
                self.assertIsNotNone(text, f"the output {row['output']} is not in QUINT_FINDINGS")
                if row.get("kind") == "test":
                    self.assertIn(f"{row['name']} failed after", text)
                    self.assertNotIn("[violation]", text, "a test finding holds the output of a quint run")
                    continue
                own = row["name"] if row.get("kind") == "invariant" else control_names[row["line"] - 3]
                self.assertIn(f"❌ {own}", text, f"the output {row['output']} is not the counterexample of {own}")
                for other in invariant_names + control_names:
                    if other != own:
                        self.assertNotIn(f"❌ {other}", text,
                                         f"the output {row['output']} of {own} holds the counterexample of {other}")


class QuintCheckSpecsWithoutSeedTests(unittest.TestCase):
    """R-2 and the no-seed half of R-4. These pass on origin/main too: they are the green
    controls that pin the behaviour without QUINT_SEED."""

    def test_keeps_the_output_and_the_exit_code_of_every_combination_without_a_seed(self):
        """R-2: the 96 combinations without QUINT_SEED match the output of origin/main."""
        fixture = json.loads(NO_SEED_FIXTURE.read_text())["combinations"]
        combos = list(itertools.product(LINE_KINDS, RUN_PLANS, WITNESS_COUNTS, TEST_PLANS))
        self.assertEqual(len(fixture), len(combos))
        results = run_all([(combination_files(*c), {}, False) for c in combos])
        for combo, result in zip(combos, results):
            key = "|".join(map(str, combo))
            with self.subTest(combination=key):
                self.assertEqual({"exit": result["exit"], "output": normalize(result["output"])}, fixture[key])

    def test_an_empty_seed_is_no_seed(self):
        result = run_script(combination_files("pass", "ok", 4, "pass"), {"QUINT_SEED": ""})
        self.assertEqual(result["exit"], 0, result["output"])
        self.assertEqual([without_verbosity(c) for c in result["calls"] if c[0] == "run"],
                         [["run", SPEC_FILE] + LINE_ARGS])

    def test_passes_the_arguments_of_generated_lines_unchanged_without_a_seed(self):
        """R-4 without QUINT_SEED: quint gets the words of the line, repeated flags included."""
        lines, jobs, _ = generated_batches()
        results = run_all([(files, {}, False) for files in jobs])
        for batch, result in enumerate(results):
            runs = {c[c.index("--hide") + 1]: without_verbosity(c[2:]) for c in result["calls"] if c[0] == "run"}
            for n, line in enumerate(lines[batch], 1):
                with self.subTest(batch=batch, line=n, args=line["args"]):
                    if line["valid"]:
                        self.assertEqual(runs.get(line["marker"]), line["args"])
                    else:
                        self.assertNotIn(line["marker"], runs)


BATCHES = 8
LINES_PER_BATCH = 50


def generated_batches():
    """BATCHES ci-runs.txt files of LINES_PER_BATCH generated lines each (400 lines), the
    same every time. Each line carries `--hide m<batch>-<n>` so that the quint call can be
    matched to the line. Returns (the lines of each batch, the files of each batch, the
    (seed, factor) of each batch)."""
    rng = random.Random(1038)
    seed_kinds = ("space", "equals", "repeated", "no-value-before-option", "no-value-at-end", "empty")
    samples_kinds = ("space", "equals", "repeated", "too-small")
    batches, files, seeds = [], [], []
    for batch in range(BATCHES):
        lines = []
        for n in range(1, LINES_PER_BATCH + 1):
            seed_kind, samples_kind = rng.choice(seed_kinds), rng.choice(samples_kinds)

            def seed():
                v = f"0x{rng.randrange(1, 1 << 20):x}"
                return ["--seed", v] if rng.random() < 0.5 else [f"--seed={v}"]

            def samples(v=None):
                v = str(v or rng.randrange(2, 60))
                return ["--max-samples", v] if rng.random() < 0.5 else [f"--max-samples={v}"]

            groups = [["--hide", f"m{batch}-{n}"],
                      rng.choice([["--max-steps", "5"], ["--max-steps=5"]]),
                      rng.choice([["--invariant", "safety"], ["--invariant=safety"], ["--invariants", "safety", "liveness"]])]
            groups += rng.sample([["--witnesses", "wA", "wB"], ["--init", "init"], ["--seeds", "3"], ["--seed-file=s.txt"],
                                  ["--max-samplesx=9"]], rng.randrange(0, 4))
            groups += {"space": lambda: [["--seed", f"0x{rng.randrange(1, 1 << 20):x}"]],
                       "equals": lambda: [[f"--seed=0x{rng.randrange(1, 1 << 20):x}"]],
                       "repeated": lambda: [seed(), seed()],
                       "no-value-before-option": lambda: [["--seed"]],
                       "no-value-at-end": lambda: [],
                       "empty": lambda: [["--seed="]]}[seed_kind]()
            groups += {"space": lambda: [["--max-samples", str(rng.randrange(2, 60))]],
                       "equals": lambda: [[f"--max-samples={rng.randrange(2, 60)}"]],
                       "repeated": lambda: [samples(), samples()],
                       "too-small": lambda: [samples(1)]}[samples_kind]()
            rng.shuffle(groups)
            if seed_kind == "no-value-before-option" and groups[-1] == ["--seed"]:
                groups.insert(0, groups.pop())          # an option must follow the bare --seed
            if seed_kind == "no-value-at-end":
                groups.append(["--seed"])
            args = [w for g in groups for w in g]
            valid = seed_kind in ("space", "equals", "repeated") and samples_kind in ("space", "equals", "repeated")
            lines.append({"marker": f"m{batch}-{n}", "args": args, "valid": valid,
                          "duplicate": "repeated" in (seed_kind, samples_kind)})
        batches.append(lines)
        files.append({
            "spec.qnt": "module spec {}\n// fake: run init ok max=5 witness=wA:4,wB:4\n",
            "spec_test.qnt": "module spec_test {}\n// fake: runs aTest bTest cTest\n",
            "ci-runs.txt": "".join(f"pass spec.qnt {' '.join(line['args'])}\n" for line in lines),
        })
        seeds.append((f"0x{rng.randrange(1, 1 << 32):x}", rng.choice((2, 3, 4, 5))))
    return batches, files, seeds


def write_no_seed_fixture(script):
    """Writes tools/tests/data/quint_check_specs_no_seed.json from <script>, the
    tools/quint-check-specs.sh of origin/main. See the `generated_by` key of the file."""
    combos = list(itertools.product(LINE_KINDS, RUN_PLANS, WITNESS_COUNTS, TEST_PLANS))
    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        results = list(pool.map(lambda c: run_script(combination_files(*c), {}, script=Path(script)), combos))
    fixture = {
        "generated_by": "git show 7e30ab5a:tools/quint-check-specs.sh > /tmp/quint-check-specs.main.sh && "
                        "python3 tools/tests/test_quint_check_specs.py --write-no-seed-fixture "
                        "/tmp/quint-check-specs.main.sh (7e30ab5a; the script is the same as at 8a46ad69)",
        "combinations": {"|".join(map(str, c)): {"exit": r["exit"], "output": normalize(r["output"])}
                         for c, r in zip(combos, results)},
    }
    NO_SEED_FIXTURE.parent.mkdir(parents=True, exist_ok=True)
    NO_SEED_FIXTURE.write_text(json.dumps(fixture, indent=1, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--write-no-seed-fixture"]:
        write_no_seed_fixture(sys.argv[2])
    else:
        unittest.main()
