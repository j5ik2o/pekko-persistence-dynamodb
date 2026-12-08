"""Offline PR and progress evidence assessment helpers for ppd-evidence.py."""

import collections
import re

LIMITS = (
    "Evidence only, not merge authorization. Check the diff, review contents and "
    "branch protection separately. Snapshots can become stale."
)


def check_state(status, conclusion):
    if status in (
        "queued",
        "in_progress",
        "pending",
        "waiting",
        "requested",
        "expected",
    ):
        return "pending"
    if status == "success" or (status == "completed" and conclusion == "success"):
        return "success"
    if status == "completed" and conclusion in ("neutral", "skipped"):
        return "neutral"
    if status in ("failure", "error") or conclusion in (
        "failure",
        "cancelled",
        "timed_out",
        "action_required",
        "startup_failure",
        "stale",
    ):
        return "failed"
    return "unknown"


def _assess_checks_and_runs(data, head, reasons):
    unknown = False
    by_name = collections.defaultdict(list)
    for check in data.get("checks", []):
        if check.get("head") != head:
            reasons.append("check head mismatch: " + check["name"])
            unknown = True
            continue
        by_name[check["name"]].append(
            check_state(check.get("status"), check.get("conclusion"))
        )
    for name in data.get("required_checks", []):
        states = by_name.get(name, [])
        if not states:
            reasons.append("missing required check: " + name)
        elif any(state != "success" for state in states):
            reasons.append("required check not successful: " + name)
    for name, states in by_name.items():
        for state in set(states) - {"success", "neutral"}:
            reasons.append(f"{state} check: {name}")
            unknown |= state == "unknown"
    for run in data.get("runs", []):
        state = check_state(run.get("status"), run.get("conclusion"))
        if state not in ("success", "neutral"):
            reasons.append(
                f"{state} workflow: {run['name']} run {run['id']} attempt {run['run_attempt']}"
            )
            unknown |= state == "unknown"
    return unknown


def assess_pr(data):
    reasons = list(data.get("errors", []))
    unknown = bool(reasons)
    head = data.get("head")
    if not head:
        unknown = True
        reasons.append("current head unknown")
    if not data.get("reviewed_head"):
        unknown = True
        reasons.append("reviewed head unknown")
    elif head and head != data["reviewed_head"]:
        reasons.append("reviewed head does not match current head")
    if data.get("state") not in ("open", "closed"):
        unknown = True
        reasons.append("PR state unknown")
    elif data["state"] == "closed":
        reasons.append("PR is not open")
    thread = data.get("review_threads", {})
    code = thread.get("exit_code")
    if code != 0:
        reasons.append(f"review-thread exit {code}")
        unknown |= code != 1
    if not data.get("required_checks"):
        unknown = True
        reasons.append("required check list is empty")
    unknown |= _assess_checks_and_runs(data, head, reasons)
    assessment = (
        "unknown" if unknown else ("blocked" if reasons else "evidence_satisfied")
    )
    return dict(
        kind="inferred",
        source=data.get("source"),
        observed_at=data.get("observed_at"),
        head=head,
        reviewed_head=data.get("reviewed_head"),
        assessment=assessment,
        reasons=reasons,
        runs=[
            dict(
                run_id=r["id"],
                attempt=r["run_attempt"],
                source=r.get("html_url"),
                status=r["status"],
                conclusion=r.get("conclusion"),
            )
            for r in data.get("runs", [])
        ],
        review_thread_exit=code,
        limits=LIMITS,
    )


def assess_progress(data):
    findings = []
    for task in data["tasks"]:
        reads = collections.Counter()
        events = task["events"]
        for event in events:
            if event["type"] != "command_execution":
                continue
            command = (event.get("text") or "").split("\n", 1)[0]
            if re.search(r"\b(cat|sed|tail|head)\s", command):
                reads.update(
                    set(
                        re.findall(
                            r"/?(?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+\.(?:md|txt|scala|json|py)",
                            command,
                        )
                    )
                )
        compactions = sum(e["type"] == "compaction" for e in events)
        verification = [
            e
            for e in events
            if e["type"] == "verification"
            and e.get("kind") == "observed"
            and e.get("exit_code") is not None
            and e.get("head") == task.get("current_head")
            and e.get("source")
            and e.get("run_id")
        ]
        known = all(
            task.get(k) is not None
            for k in ("initial_head", "current_head", "git_status")
        )
        delta = known and (
            task["initial_head"] != task["current_head"]
            or task["git_status"] != task.get("initial_git_status", "")
            or task.get("diff_changed") is True
            or (
                task.get("initial_diff_sha256") is not None
                and task.get("current_diff_sha256") is not None
                and task["initial_diff_sha256"] != task["current_diff_sha256"]
            )
        )
        trigger = compactions >= 3 and max(reads.values(), default=0) >= 3
        assessment = (
            "unknown"
            if not known
            else "investigate_repeated_preparation"
            if trigger and not delta and not verification
            else "repetition_with_progress_evidence"
            if trigger
            else "no_repetition_trigger"
        )
        findings.append(
            dict(
                task=task["task"],
                kind="inferred",
                source=task.get("source_thread"),
                observed_at=task.get("observed_at", data.get("observed_at")),
                compactions=compactions,
                repeated_reads=dict(reads),
                artifact_delta=delta,
                verification=verification,
                assessment=assessment,
            )
        )
    return dict(
        kind="inferred",
        findings=findings,
        limits="Candidates only. No trigger does not prove health or completion. "
        "Activity timestamps and reported success do not prove progress.",
    )
