"""Tests for the "Verify required results" step of the PR CI Required job in ci.yml."""
import itertools
import json
import os
import re
import shutil
from pathlib import Path
import subprocess
import tempfile
import unittest

from pr_ci_text_edit import TEXT_EDIT, normalized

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

CI = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "ci.yml"
# The job names carry the Scala line without the patch version, so that a patch upgrade keeps the names that the
# branch protection requires (design of 1.5.0, section 1.4; PPD 2.0.0 stage 2a drops Scala 2.12 and Java 11/19).
SCALA_LINES = ("2.13", "3.6")
JDK_VERSIONS = (17, 21, 25)
MATRIX = [f"test ({jdk}, {scala})" for jdk in JDK_VERSIONS for scala in SCALA_LINES]
MIMA = [f"mima ({scala})" for scala in SCALA_LINES]
AISLOP_STEP = "Check aislop"
# The selections that the changes job can make: tools/ also selects Scala, and quint is independent of both.
SELECTIONS = [(scala, tools, quint)
              for scala, tools in (("true", "true"), ("true", "false"), ("false", "false"))
              for quint in ("true", "false")]


def job(name, step, status="completed", conclusion="success", step_conclusion="success"):
    return {"name": name, "run_attempt": 1, "status": status, "conclusion": conclusion,
            "steps": [{"name": step, "conclusion": step_conclusion}]}


def passed_jobs():
    return [job("changes", "Select PR checks"), job("lint", "sbt lint"), job("aislop", AISLOP_STEP)] + \
        [job(name, "sbt mimaReportBinaryIssues") for name in MIMA] + \
        [job(name, "sbt test") for name in MATRIX]


def selected(scala, tools, quint):
    """The environment of the required step and the jobs of a run that passed with this selection."""
    jobs = passed_jobs() if scala == "true" else \
        [job("changes", "Select PR checks"), job("aislop", AISLOP_STEP)] + \
        [job(name, "Validate CI selection") for name in MATRIX]
    if tools == "true":
        jobs.append(job("tools / tools-tests", "Check the test counts"))
    if quint == "true":
        jobs.append(job("quint", "Check the Quint specs"))
    result = {"true": "success", "false": "skipped"}
    env = {"RUN_SCALA": scala, "LINT_RESULT": result[scala], "MIMA_RESULT": result[scala],
           "RUN_TOOLS": tools, "TOOLS_RESULT": result[tools], "RUN_QUINT": quint, "QUINT_RESULT": result[quint]}
    return env, jobs


def replaced(jobs, new):
    """Replace the one job named like new, so that no other job is lost or duplicated."""
    names = [j["name"] for j in jobs]
    assert names.count(new["name"]) == 1, new["name"]
    return [new if j["name"] == new["name"] else j for j in jobs]


@unittest.skipUnless(HAVE_PYYAML, PYYAML_REASON)
class PrCiRequiredTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        steps = yaml.safe_load(CI.read_text())["jobs"]["required"]["steps"]
        self.step = next(step["run"] for step in steps if step["name"] == "Verify required results")
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        self.calls = self.root / "calls"
        # The fake jobs API answers read N from reads/N.json, or from the last file.
        # reads/N.fail makes read N exit 1 with that file's text on stderr, after
        # printing reads/N.json when it exists.
        (bin_dir / "gh").write_text(
            '#!/bin/sh\necho "$*" >> "$CALLS"\nn=$(wc -l < "$CALLS" | tr -d " ")\n'
            'if [ -f "$READS/$n.fail" ]; then\n'
            '  [ -f "$READS/$n.json" ] && cat "$READS/$n.json"; cat "$READS/$n.fail" >&2; exit 1\n'
            'fi\n'
            'f="$READS/$n.json"; [ -f "$f" ] || f=$(ls "$READS"/*.json | sort -n | tail -n 1)\n'
            'cat "$f"\n')
        (bin_dir / "sleep").write_text("#!/bin/sh\n")
        # Like jq 1.6, this jq exits 0 on empty input even with -e.
        real_jq = shutil.which("jq")
        (bin_dir / "jq-1.6").write_text(
            f'#!/bin/bash\ninput=$(cat)\n[ -z "$input" ] && exit 0\n'
            # The original PATH keeps a version manager's jq shim from finding this file.
            f'printf %s "$input" | PATH="{os.environ["PATH"]}" "{real_jq}" "$@"\n')
        for tool in ("gh", "sleep", "jq-1.6"):
            (bin_dir / tool).chmod(0o755)
        self.reads = self.root / "reads"
        self.reads.mkdir()
        self.env = dict(os.environ, PATH=f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
                        CALLS=str(self.calls), READS=str(self.reads), GITHUB_REPOSITORY="owner/repo",
                        GITHUB_RUN_ID="1", GITHUB_RUN_ATTEMPT="1", CHANGES_RESULT="success",
                        RUN_SCALA="true", LINT_RESULT="success", MIMA_RESULT="success",
                        MATRIX_RESULT="success", AISLOP_RESULT="success",
                        RUN_TOOLS="false", TOOLS_RESULT="skipped",
                        RUN_QUINT="false", QUINT_RESULT="skipped")

    def answer(self, *reads):
        for n, jobs in enumerate(reads, start=1):
            (self.reads / f"{n}.json").write_text(json.dumps([{"jobs": jobs}]))

    def answer_bad_reads_then_pass(self, write):
        """Make reads 1 and 2 bad with write(path), and read 3 report every job as passed."""
        self.answer(passed_jobs(), passed_jobs(), passed_jobs())
        for n in (1, 2):
            write(self.reads / f"{n}.json")

    def assert_passes_on_read_3(self):
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(reads, 3)
        self.assertIn("Every required job and step succeeded (read 3)", result.stdout)

    def run_step(self, **env):
        result = subprocess.run(["bash", "-e", "-o", "pipefail", "-c", self.step],
                                env=dict(self.env, **env), capture_output=True, text=True)
        calls = self.calls.read_text().splitlines() if self.calls.exists() else []
        return result, len(calls)

    def test_passes_when_every_job_is_reported_as_succeeded(self):
        self.answer(passed_jobs())
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(reads, 1)

    def test_reads_again_when_the_api_lags_a_job_that_just_finished(self):
        lagging = replaced(passed_jobs(), job(MATRIX[-1], "sbt test", status="in_progress",
                                              conclusion=None, step_conclusion=None))
        self.answer(lagging, lagging, passed_jobs())
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(reads, 3)
        self.assertIn("Every required job and step succeeded (read 3)", result.stdout)

    def test_reads_again_when_the_api_returns_an_empty_response(self):
        self.answer_bad_reads_then_pass(lambda path: path.write_text(""))
        self.assert_passes_on_read_3()

    def test_reads_again_when_the_api_returns_truncated_json(self):
        self.answer_bad_reads_then_pass(lambda path: path.write_text('[{"jobs": ['))
        self.assert_passes_on_read_3()

    def test_reads_again_when_the_gh_api_call_fails(self):
        self.answer_bad_reads_then_pass(lambda path: (
            path.unlink(), path.with_suffix(".fail").write_text("API rate limit exceeded\n")))
        self.assert_passes_on_read_3()

    def test_reads_again_when_gh_fails_after_printing_a_passing_answer(self):
        # Only the exit status says that this read failed.
        self.answer_bad_reads_then_pass(
            lambda path: path.with_suffix(".fail").write_text("gh: HTTP 502\n"))
        self.assert_passes_on_read_3()

    def test_reads_again_on_an_empty_response_with_a_jq_that_accepts_empty_input(self):
        jq16 = self.root / "jq16"
        jq16.mkdir()
        (jq16 / "jq").symlink_to(self.root / "bin" / "jq-1.6")
        self.env["PATH"] = f"{jq16}{os.pathsep}{self.env['PATH']}"
        self.answer_bad_reads_then_pass(lambda path: path.write_text(""))
        self.assert_passes_on_read_3()

    def test_fails_when_a_job_stays_failed(self):
        self.answer(replaced(passed_jobs(), job(MATRIX[1], "sbt test", conclusion="failure",
                                                step_conclusion="failure")))
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 6)
        self.assertIn("::error::A required job or step did not succeed.", result.stdout)

    def test_fails_when_a_required_step_was_skipped(self):
        self.answer(replaced(passed_jobs(), job("lint", "sbt lint", step_conclusion="skipped")))
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 6)

    def test_fails_without_reading_the_api_when_needs_did_not_pass(self):
        self.answer(passed_jobs())
        result, reads = self.run_step(MATRIX_RESULT="failure")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 0)
        self.assertIn("::error::Required jobs did not complete as expected.", result.stdout)

    def test_fails_without_reading_the_api_when_mima_did_not_pass(self):
        self.answer(passed_jobs())
        for mima in ("failure", "cancelled", "skipped"):
            with self.subTest(mima=mima):
                self.calls.unlink(missing_ok=True)
                result, reads = self.run_step(MIMA_RESULT=mima)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(reads, 0)
                self.assertIn("::error::Required jobs did not complete as expected.", result.stdout)

    def test_fails_when_a_mima_job_failed(self):
        self.answer(replaced(passed_jobs(), job(MIMA[-1], "sbt mimaReportBinaryIssues",
                                                conclusion="failure", step_conclusion="failure")))
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 6)
        self.assertIn("::error::A required job or step did not succeed.", result.stdout)

    def test_fails_when_a_mima_step_was_skipped(self):
        self.answer(replaced(passed_jobs(), job(MIMA[0], "sbt mimaReportBinaryIssues",
                                                step_conclusion="skipped")))
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 6)

    def test_fails_when_a_mima_job_is_missing(self):
        missing = [j for j in passed_jobs() if j["name"] != MIMA[1]]
        self.answer(missing)
        result, reads = self.run_step()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 6)

    def test_passes_without_lint_and_mima_when_scala_is_out_of_scope(self):
        self.answer([job("changes", "Select PR checks"), job("aislop", AISLOP_STEP)] +
                    [job(name, "Validate CI selection") for name in MATRIX])
        result, reads = self.run_step(RUN_SCALA="false", LINT_RESULT="skipped", MIMA_RESULT="skipped")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(reads, 1)

    def test_fails_when_scala_is_out_of_scope_but_mima_ran(self):
        self.answer(passed_jobs())
        result, reads = self.run_step(RUN_SCALA="false", LINT_RESULT="skipped", MIMA_RESULT="success")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 0)

    def test_passes_when_the_quint_job_ran_and_passed(self):
        self.answer(passed_jobs() + [job("quint", "Check the Quint specs")])
        result, reads = self.run_step(RUN_QUINT="true", QUINT_RESULT="success")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(reads, 1)

    def test_passes_with_only_the_quint_job_when_scala_is_out_of_scope(self):
        self.answer([job("changes", "Select PR checks"), job("quint", "Check the Quint specs"),
                     job("aislop", AISLOP_STEP)] +
                    [job(name, "Validate CI selection") for name in MATRIX])
        result, reads = self.run_step(RUN_SCALA="false", LINT_RESULT="skipped", MIMA_RESULT="skipped",
                                      RUN_QUINT="true", QUINT_RESULT="success")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(reads, 1)

    def test_fails_without_reading_the_api_when_the_quint_job_did_not_pass(self):
        self.answer(passed_jobs() + [job("quint", "Check the Quint specs")])
        for quint in ("failure", "cancelled", "skipped"):
            with self.subTest(quint=quint):
                self.calls.unlink(missing_ok=True)
                result, reads = self.run_step(RUN_QUINT="true", QUINT_RESULT=quint)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(reads, 0)
                self.assertIn("::error::The quint job did not complete as expected.", result.stdout)

    def test_fails_without_reading_the_api_when_the_quint_job_ran_but_was_not_selected(self):
        self.answer(passed_jobs() + [job("quint", "Check the Quint specs")])
        result, reads = self.run_step(RUN_QUINT="false", QUINT_RESULT="success")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 0)
        self.assertIn("::error::The quint job did not complete as expected.", result.stdout)

    def test_fails_when_the_quint_check_step_did_not_succeed(self):
        for step_conclusion in ("failure", "skipped"):
            with self.subTest(step=step_conclusion):
                self.calls.unlink(missing_ok=True)
                self.answer(passed_jobs() + [job("quint", "Check the Quint specs", conclusion="success",
                                                 step_conclusion=step_conclusion)])
                result, reads = self.run_step(RUN_QUINT="true", QUINT_RESULT="success")
                self.assertEqual(result.returncode, 1)
                self.assertEqual(reads, 6)
                self.assertIn("::error::A required job or step did not succeed.", result.stdout)

    def test_fails_when_the_quint_job_is_missing(self):
        self.answer(passed_jobs())
        result, reads = self.run_step(RUN_QUINT="true", QUINT_RESULT="success")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(reads, 6)

    def run_afresh(self, jobs, **env):
        self.calls.unlink(missing_ok=True)
        self.answer(jobs)
        return self.run_step(**env)

    def test_passes_every_selection_when_the_aislop_job_passed(self):
        for selection in SELECTIONS:
            with self.subTest(scala_tools_quint=selection):
                env, jobs = selected(*selection)
                result, reads = self.run_afresh(jobs, **env)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual(reads, 1)

    def test_fails_every_selection_without_reading_the_api_when_the_aislop_job_did_not_pass(self):
        for selection in SELECTIONS:
            for aislop in ("failure", "cancelled", "skipped", ""):
                with self.subTest(scala_tools_quint=selection, aislop=aislop):
                    env, jobs = selected(*selection)
                    result, reads = self.run_afresh(jobs, AISLOP_RESULT=aislop, **env)
                    self.assertEqual(result.returncode, 1,
                                     f"required passed although needs.aislop.result is {aislop!r}")
                    self.assertEqual(reads, 0)
                    self.assertIn("::error::", result.stdout)

    def test_fails_every_selection_when_the_aislop_job_is_missing(self):
        for selection in SELECTIONS:
            with self.subTest(scala_tools_quint=selection):
                env, jobs = selected(*selection)
                result, reads = self.run_afresh([j for j in jobs if j["name"] != "aislop"], **env)
                self.assertEqual(result.returncode, 1, "required passed although the run has no aislop job")
                self.assertEqual(reads, 6)
                self.assertIn("::error::A required job or step did not succeed.", result.stdout)

    def test_fails_when_the_aislop_job_or_its_check_step_did_not_succeed(self):
        bad = {
            "job failed": job("aislop", AISLOP_STEP, conclusion="failure"),
            "job cancelled": job("aislop", AISLOP_STEP, conclusion="cancelled"),
            "job still running": job("aislop", AISLOP_STEP, status="in_progress", conclusion=None),
            "step failed": job("aislop", AISLOP_STEP, step_conclusion="failure"),
            "step skipped": job("aislop", AISLOP_STEP, step_conclusion="skipped"),
            "step missing": job("aislop", "npm ci"),
        }
        for case, aislop in bad.items():
            with self.subTest(case=case):
                result, reads = self.run_afresh(replaced(passed_jobs(), aislop))
                self.assertEqual(result.returncode, 1, f"required passed although the {case}")
                self.assertEqual(reads, 6)


def expand(matrix):
    """The combinations that GitHub Actions builds from a strategy.matrix, with its rules for include and exclude.

    An include entry adds its values to every combination whose original values it does not change; when it fits no
    combination, it becomes a combination of its own. Values compare with their YAML types, as GitHub compares them.
    """
    keys = [key for key in matrix if key not in ("include", "exclude")]
    combos = [dict(zip(keys, values)) for values in itertools.product(*(matrix[key] for key in keys))]
    for entry in matrix.get("exclude", []):
        combos = [c for c in combos if not all(key in c and c[key] == value and type(c[key]) is type(value)
                                               for key, value in entry.items())]
    original = list(combos)
    for entry in matrix.get("include", []):
        fits = [c for c in original if all(c[key] == value and type(c[key]) is type(value)
                                           for key, value in entry.items() if key in keys)]
        for combo in fits:
            combo.update({key: value for key, value in entry.items() if key not in keys})
        if not fits:
            combos.append(dict(entry))
    return combos


def render(name, combo):
    """The job name with each ${{ matrix.<key> }} replaced by the value of the combination."""
    def value(match):
        key = match.group(1)
        if key not in combo:
            raise AssertionError(f"{name!r} uses matrix.{key}, which the combination {combo} does not have")
        return str(combo[key])
    return re.sub(r"\$\{\{\s*matrix\.([A-Za-z0-9_-]+)\s*\}\}", value, name)


@unittest.skipUnless(HAVE_PYYAML, PYYAML_REASON)
class CiRequiredNeedsTests(unittest.TestCase):
    def test_needs_every_required_job_and_reads_the_result_of_the_aislop_job(self):
        required = yaml.safe_load(CI.read_text())["jobs"]["required"]
        self.assertEqual(sorted(required["needs"]),
                         sorted(["changes", "lint", "mima", "test", "tools", "quint", "aislop"]),
                         "required.needs is not the list of required jobs, which includes aislop")
        self.assertEqual(required["env"].get("AISLOP_RESULT"), "${{ needs.aislop.result }}")


@unittest.skipUnless(HAVE_PYYAML, PYYAML_REASON)
class CiJobNameTests(unittest.TestCase):
    def test_text_edits_use_their_own_group_and_skip_the_jobs_with_status_conditions(self):
        ci = yaml.safe_load(CI.read_text())
        jobs = ci["jobs"]
        group = "ci-${{ (" + TEXT_EDIT + ") && format('text-{0}', github.run_id) || github.event.pull_request.number || github.run_id }}"
        self.assertEqual(normalized(ci["concurrency"]["group"]), group)
        self.assertIs(ci["concurrency"]["cancel-in-progress"], True)
        canonical = "!(" + TEXT_EDIT + ")"
        self.assertEqual(normalized(jobs["changes"]["if"]), "${{ " + canonical + " }}")
        self.assertEqual(normalized(jobs["test"]["if"]),
                         "${{ !cancelled() && " + canonical + " && (github.event_name != 'pull_request' || "
                         "github.base_ref == 'main' || needs.changes.outputs.scala == 'true') }}")
        self.assertEqual(normalized(jobs["required"]["if"]),
                         "${{ always() && github.base_ref == 'main' && " + canonical + " }}")
        self.assertEqual(normalized(jobs["required"]["name"]),
                         "${{ (" + TEXT_EDIT + ") && 'CI text edit (summary)' || github.base_ref == 'main' "
                         "&& 'PR CI Required' || 'CI Summary (other refs)' }}")

    def test_test_and_mima_jobs_are_named_by_the_scala_line_without_the_patch_version(self):
        jobs = yaml.safe_load(CI.read_text())["jobs"]
        names = []
        for job_id in ("test", "mima"):
            job = jobs[job_id]
            self.assertIn("name", job, f"jobs.{job_id} has no name, so GitHub builds the name from every matrix value "
                                       "including those that include adds")
            for combo in expand(job["strategy"]["matrix"]):
                self.assertIsInstance(combo.get("scala"), str,
                                      f"jobs.{job_id}: scala of {combo} must be a quoted string (2.10 reads as 2.1)")
                self.assertIn("scala-version", combo, f"jobs.{job_id}: {combo} has no scala-version for sbt")
                self.assertEqual(combo["scala"], ".".join(str(combo["scala-version"]).split(".")[:2]),
                                 f"jobs.{job_id}: scala of {combo} is not its scala-version without the patch")
                template = normalized(job["name"])
                if job_id == "test":
                    prefix = "${{ (" + TEXT_EDIT + ") && 'CI text edit' || 'test' }}"
                    self.assertTrue(template.startswith(prefix), template)
                    suffix = template[len(prefix):]
                    self.assertNotIn(render("CI text edit" + suffix, combo), MATRIX)
                    template = "test" + suffix
                names.append(render(template, combo))
        self.assertEqual(sorted(names), sorted(MATRIX + MIMA))

    def test_lint_and_mima_run_on_java_17_and_drop_scala_212(self):
        jobs = yaml.safe_load(CI.read_text())["jobs"]
        for job_id in ("lint", "mima"):
            setup_java = [step for step in jobs[job_id]["steps"]
                          if str(step.get("uses", "")).startswith("actions/setup-java@")]
            self.assertEqual(len(setup_java), 1, f"jobs.{job_id} must configure actions/setup-java once")
            self.assertEqual(str(setup_java[0]["with"].get("java-version")), "17",
                             f"jobs.{job_id} must run on Java 17 for PPD 2.0.0")
        self.assertEqual(jobs["test"]["strategy"]["matrix"]["jdk"], list(JDK_VERSIONS))
        for job_id in ("test", "mima"):
            matrix = jobs[job_id]["strategy"]["matrix"]
            self.assertEqual(matrix["scala"], list(SCALA_LINES),
                             f"jobs.{job_id} must drop Scala 2.12 and run only {list(SCALA_LINES)}")
            include_scalas = [entry.get("scala") for entry in matrix.get("include", [])]
            self.assertNotIn("2.12", include_scalas, f"jobs.{job_id} matrix.include still lists Scala 2.12")


if __name__ == "__main__":
    unittest.main()
