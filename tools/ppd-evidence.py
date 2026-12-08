#!/usr/bin/env python3
"""Read-only PR evidence collection and offline progress assessment."""

import argparse
import hashlib
import json
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

_TOOLS_DIR = str(Path(__file__).resolve().parent)
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

from ppd_evidence_assess import (  # noqa: E402
    LIMITS as LIMITS,
)
from ppd_evidence_assess import (
    assess_pr as assess_pr,
)
from ppd_evidence_assess import (
    assess_progress as assess_progress,
)
from ppd_evidence_assess import (
    check_state as check_state,
)


def now():
    return datetime.now(timezone.utc).isoformat()


def capture(argv):
    try:
        result = subprocess.run(argv, capture_output=True, text=True, timeout=120)
        return dict(
            kind="observed",
            source=argv,
            observed_at=now(),
            exit_code=result.returncode,
            stdout=result.stdout,
            stderr=result.stderr,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        return dict(
            kind="unknown",
            source=argv,
            observed_at=now(),
            exit_code=None,
            stdout="",
            stderr=str(error),
        )


def _latest_workflow_runs(query, repo, head):
    pages = query(f"repos/{repo}/actions/runs?head_sha={head}&per_page=100", True)
    runs = [r for page in pages for r in page["workflow_runs"] if r["head_sha"] == head]
    latest = {}
    for run in runs:
        key = str(run["workflow_id"])
        if key not in latest or (run["run_number"], run["run_attempt"]) > (
            latest[key]["run_number"],
            latest[key]["run_attempt"],
        ):
            latest[key] = run
    return list(latest.values())


def _collect_job_checks(query, repo, head, runs):
    checks = []
    for run in runs:
        pages = query(
            f"repos/{repo}/actions/runs/{run['id']}/attempts/{run['run_attempt']}/jobs?per_page=100",
            True,
        )
        for page in pages:
            for job in page["jobs"]:
                checks.append(
                    dict(
                        name=job["name"],
                        head=head,
                        status=job["status"],
                        conclusion=job["conclusion"],
                        source=job["html_url"],
                        run_id=run["id"],
                        attempt=run["run_attempt"],
                    )
                )
    return checks


def _collect_external_checks(query, repo, head):
    pages = query(
        f"repos/{repo}/commits/{head}/check-runs?filter=latest&per_page=100", True
    )
    external = {}
    for page in pages:
        for check in page["check_runs"]:
            app = check.get("app") or {}
            if app.get("slug") == "github-actions":
                continue
            key = (app.get("id"), check["name"])
            if key not in external or check["id"] > external[key]["id"]:
                external[key] = check
    return [
        dict(
            name=check["name"],
            head=check["head_sha"],
            status=check["status"],
            conclusion=check["conclusion"],
            source=check["html_url"],
            run_id=check["id"],
            attempt=None,
        )
        for check in external.values()
    ]


def _collect_status_checks(query, repo, head):
    pages = query(f"repos/{repo}/commits/{head}/statuses?per_page=100", True)
    contexts = {}
    for page in pages:
        for status in page:
            if (
                status["context"] not in contexts
                or status["id"] > contexts[status["context"]]["id"]
            ):
                contexts[status["context"]] = status
    return [
        dict(
            name=status["context"],
            head=head,
            status=status["state"],
            conclusion=status["state"],
            source=status["target_url"],
            run_id=status["id"],
            attempt=None,
        )
        for status in contexts.values()
    ]


def collect(repo, number, reviewed, required):
    records = []

    def query(endpoint, paginated=False):
        command = ["gh", "api", endpoint]
        if paginated:
            command += ["--paginate", "--slurp"]
        record = capture(command)
        records.append(record)
        if record["exit_code"] != 0:
            raise ValueError("GitHub collection failed: " + endpoint)
        try:
            return json.loads(record["stdout"])
        except json.JSONDecodeError as error:
            raise ValueError("GitHub returned invalid JSON: " + endpoint) from error

    data = dict(
        schema_version=1,
        kind="observed",
        source=f"{repo}#{number}",
        observed_at=now(),
        reviewed_head=reviewed,
        reviewed_head_kind="reported",
        required_checks=required,
        records=records,
        errors=[],
    )
    try:
        pr = query(f"repos/{repo}/pulls/{number}")
        data["pull_request"] = pr
        data["reviews"] = query(
            f"repos/{repo}/pulls/{number}/reviews?per_page=100", True
        )
        head = pr["head"]["sha"]
        data.update(head=head, state=pr["state"])
        data["runs"] = _latest_workflow_runs(query, repo, head)
        data["checks"] = (
            _collect_job_checks(query, repo, head, data["runs"])
            + _collect_external_checks(query, repo, head)
            + _collect_status_checks(query, repo, head)
        )
        script = Path(__file__).resolve().with_name("check-review-threads.sh")
        data["review_threads"] = capture(["bash", str(script), repo, str(number)])
        after = query(f"repos/{repo}/pulls/{number}")
        if after["head"]["sha"] != head or after["state"] != pr["state"]:
            data["errors"].append("PR changed during collection; collect again")
    except (ValueError, KeyError, TypeError) as error:
        data["errors"].append(str(error))
    return data


def collect_git():
    records = {
        name: capture(command)
        for name, command in (
            ("head", ["git", "rev-parse", "HEAD"]),
            ("status", ["git", "status", "--porcelain=v1", "--untracked-files=all"]),
            ("diff", ["git", "diff", "HEAD", "--no-ext-diff", "--no-textconv"]),
            ("log", ["git", "log", "-5", "--format=%H %cI %s"]),
        )
    }
    return dict(
        schema_version=1,
        kind="observed",
        source=str(Path.cwd()),
        observed_at=now(),
        records=records,
        head=records["head"]["stdout"].strip()
        if records["head"]["exit_code"] == 0
        else None,
        git_status=records["status"]["stdout"]
        if records["status"]["exit_code"] == 0
        else None,
        diff_sha256=hashlib.sha256(records["diff"]["stdout"].encode()).hexdigest()
        if records["diff"]["exit_code"] == 0
        else None,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    local = sub.add_parser("git")
    local.add_argument("--output")
    live = sub.add_parser("collect")
    live.add_argument("--repo", required=True)
    live.add_argument("--pr", type=int, required=True)
    live.add_argument("--reviewed-head", required=True)
    live.add_argument("--required-check", action="append", required=True)
    live.add_argument("--output", required=True)
    for name in ("pr", "progress"):
        offline = sub.add_parser(name)
        offline.add_argument("snapshot")
        offline.add_argument("--output")
    args = parser.parse_args()
    try:
        if args.command == "git":
            result = collect_git()
            if args.output:
                Path(args.output).write_text(json.dumps(result, indent=2) + "\n")
            print(json.dumps(result, indent=2))
            return (
                0 if all(r["exit_code"] == 0 for r in result["records"].values()) else 2
            )
        if args.command == "collect":
            if not re.fullmatch(r"[\w.-]+/[\w.-]+", args.repo) or args.pr <= 0:
                parser.error("expected owner/repo and positive PR number")
            snapshot = collect(
                args.repo, args.pr, args.reviewed_head, args.required_check
            )
            report = assess_pr(snapshot)
            result = dict(snapshot=snapshot, report=report)
        else:
            snapshot = json.loads(Path(args.snapshot).read_text())
            if args.command == "pr":
                report = assess_pr(snapshot.get("snapshot", snapshot))
            else:
                report = assess_progress(snapshot)
            result = report
        if args.output:
            Path(args.output).write_text(
                json.dumps(result, indent=2, ensure_ascii=False) + "\n"
            )
        print(json.dumps(result, indent=2, ensure_ascii=False))
        if args.command == "progress":
            return (
                2
                if any(f["assessment"] == "unknown" for f in report["findings"])
                else int(
                    any(
                        f["assessment"] == "investigate_repeated_preparation"
                        for f in report["findings"]
                    )
                )
            )
        print(
            f"{report['assessment']}: head={report['head']} reviewed={report['reviewed_head']}; "
            + "; ".join(report["reasons"])
            + f"; runs={report['runs']}; thread_exit={report['review_thread_exit']}. "
            + LIMITS,
            file=sys.stderr,
        )
        return (
            2
            if report["assessment"] == "unknown"
            else int(report["assessment"] != "evidence_satisfied")
        )
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(json.dumps(dict(assessment="unknown", error=str(error))), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
