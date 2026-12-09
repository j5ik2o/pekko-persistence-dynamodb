#!/usr/bin/env python3
"""Replay PR events against the Review Thread Resolution triggers.

Checks, for each event, whether a run and a refresh job start. issue_comment runs
on the default branch, so subscribing to it makes runs on main.
pull_request_review_comment makes a second run for a thread reply that already
arrives as pull_request_review. Bot reviews with no body are evaluated too: the
payload of a thread reply and of a review that adds new threads with no body is
the same. Retargeting the base to main keeps the head and sends only
pull_request edited, so edited is subscribed and only edits that keep the base are
skipped. The definition before the fix, the definition without edited, a
definition with issue_comment or pull_request_review_comment re-added, a
definition without the job if, and an if that skips bot reviews with no body are
replayed as negative controls. Parses the workflow with PyYAML and rejects
duplicate mapping keys.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path
from typing import Literal

import yaml

WORKFLOW = (
    Path(__file__).resolve().parents[2]
    / ".github"
    / "workflows"
    / "review-thread-resolution.yml"
)

Outcome = Literal["evaluated", "skipped", "no run"]

# The definition before the fix, copied verbatim. It subscribed to issue_comment and
# pull_request_review_comment, did not subscribe to pull_request, and had no job if.
BEFORE = """\
name: Review Thread Resolution

on:
  pull_request_review:
    types: [submitted, edited, dismissed]
  pull_request_review_comment:
    types: [created, edited, deleted]
  issue_comment:
    types: [created, edited, deleted]
  # Refresh every open pull request on the base branch once a day (03:17 JST).
  schedule:
    - cron: "17 18 * * *"
  workflow_dispatch:
    inputs:
      pr_number:
        description: PR number to refresh. Leave empty to refresh all open main PRs.
        required: false
        type: string
      wait_for_other_checks:
        description: Wait for other PR checks before evaluating review threads.
        required: false
        default: true
        type: boolean

jobs:
  refresh:
    uses: j5ik2o/ci/.github/workflows/review-thread-resolution.yml@v1
    permissions:
      contents: read
      checks: write
      statuses: write
      issues: read
      pull-requests: read
    with:
      pr_number: ${{ inputs.pr_number }}
      wait_for_other_checks: ${{ inputs.wait_for_other_checks }}
      base_branch: main
      required_context: Check unresolved comments
      # Publish the status on Dependabot PRs too, so that a required status does not leave them waiting.
      skip_status_for_dependabot: "false"
      ci_ref: v1
"""

# An if that skips bot reviews with no body (the form of ideo-plus/fraktor-rs#1381). In a
# repository with no merge queue, it misses a review that adds new threads with no body.
SKIP_BOT_NO_BODY = (
    "!(github.event.sender.type == 'Bot' && github.event_name == 'pull_request_review'"
    " && github.event.action == 'submitted' && !github.event.review.body)"
)

TOKEN = re.compile(
    r"\s*(?:(?P<str>'(?:[^']|'')*')|(?P<op>&&|\|\||==|!=|[!().])|(?P<name>[A-Za-z_][A-Za-z0-9_-]*))"
)


class Expression:
    """The subset of GitHub Actions expressions the triggers use: !, &&, ||, ==, !=, parentheses, strings, properties."""

    def __init__(self, text: str, context: dict):
        text = text.strip()
        if text.startswith("${{") and text.endswith("}}"):
            text = text[3:-2]
        self.tokens = []
        pos, text = 0, text.strip()
        while pos < len(text):
            match = TOKEN.match(text, pos)
            if not match:
                raise ValueError(f"cannot read the expression: {text[pos : pos + 20]!r}")
            self.tokens.append((match.lastgroup, match.group(match.lastgroup)))
            pos = match.end()
        self.pos = 0
        self.context = context

    def peek(self) -> str | None:
        return self.tokens[self.pos][1] if self.pos < len(self.tokens) else None

    def take(self, expected: str | None = None) -> tuple[str, str]:
        token = self.tokens[self.pos]
        if expected is not None and token[1] != expected:
            raise ValueError(f"expected {expected!r}, got {token[1]!r}")
        self.pos += 1
        return token

    def value(self):
        result = self.disjunction()
        if self.pos != len(self.tokens):
            raise ValueError(f"unexpected token {self.peek()!r}")
        return result

    def disjunction(self):
        result = self.conjunction()
        while self.peek() == "||":
            self.take()
            right = self.conjunction()
            result = result if truthy(result) else right
        return result

    def conjunction(self):
        result = self.unary()
        while self.peek() == "&&":
            self.take()
            right = self.unary()
            result = right if truthy(result) else result
        return result

    def unary(self):
        if self.peek() == "!":
            self.take()
            return not truthy(self.unary())
        left = self.primary()
        if self.peek() in ("==", "!="):
            op = self.take()[1]
            equal = loose_equal(left, self.primary())
            return equal if op == "==" else not equal
        return left

    def primary(self):
        kind, text = self.take()
        if text == "(":
            result = self.disjunction()
            self.take(")")
            return result
        if kind == "str":
            return text[1:-1].replace("''", "'")
        if text in ("true", "false", "null"):
            return {"true": True, "false": False, "null": None}[text]
        result = self.context.get(text)
        while self.peek() == ".":
            self.take()
            key = self.take()[1]
            result = result.get(key) if isinstance(result, dict) else None
        return result


def truthy(value) -> bool:
    return value not in (None, False, 0, "")


def loose_equal(left, right) -> bool:
    if isinstance(left, str) and isinstance(right, str):
        return left.casefold() == right.casefold()
    return left == right


def evaluate(expression: str, context: dict):
    return Expression(expression, context).value()


Triggers = dict[str, "set[str] | None"]


class _UniqueKeyLoader(yaml.SafeLoader):
    """SafeLoader that rejects duplicate mapping keys."""


def _construct_unique_mapping(
    loader: _UniqueKeyLoader, node: yaml.MappingNode, deep: bool = False
) -> dict:
    mapping: dict = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in mapping:
            raise ValueError(f"duplicate YAML key: {key!r}")
        mapping[key] = loader.construct_object(value_node, deep=deep)
    return mapping


_UniqueKeyLoader.add_constructor(
    yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, _construct_unique_mapping
)


def _load_workflow(text: str) -> dict:
    data = yaml.load(text, Loader=_UniqueKeyLoader)
    if not isinstance(data, dict):
        raise ValueError(f"workflow root must be a mapping, got {type(data).__name__}")
    return data


def _get_on_block(data: dict) -> dict:
    # PyYAML SafeLoader follows YAML 1.1 and parses an unquoted `on:` key as True.
    if "on" in data:
        on_block = data["on"]
    elif True in data:
        on_block = data[True]
    else:
        raise ValueError("workflow has no 'on:' trigger block")
    if not isinstance(on_block, dict):
        raise ValueError(f"'on:' block must be a mapping, got {type(on_block).__name__}")
    return on_block


def read_definition(text: str) -> tuple[Triggers, str]:
    """Return the events under on: with their types (None for any), and the if of the refresh job."""
    data = _load_workflow(text)
    on_block = _get_on_block(data)
    triggers: Triggers = {}
    for name, config in on_block.items():
        if not isinstance(name, str):
            raise ValueError(f"trigger name must be a string, got {name!r}")
        if config is None or isinstance(config, list):
            triggers[name] = None
        elif isinstance(config, dict):
            if "types" not in config:
                triggers[name] = None
            else:
                raw_types = config["types"]
                if not isinstance(raw_types, list) or not all(
                    isinstance(t, str) for t in raw_types
                ):
                    raise ValueError(f"invalid types for {name!r}: {raw_types!r}")
                triggers[name] = set(raw_types)
        else:
            raise ValueError(f"unsupported trigger config for {name!r}: {config!r}")

    jobs = data.get("jobs")
    if not isinstance(jobs, dict) or not isinstance(jobs.get("refresh"), dict):
        raise ValueError("workflow must define jobs.refresh")
    raw_if = jobs["refresh"].get("if")
    if raw_if is None:
        job_if = "true"
    elif isinstance(raw_if, str):
        job_if = raw_if.strip()
        if job_if.startswith("${{") and job_if.endswith("}}"):
            job_if = job_if[3:-2].strip()
    else:
        raise ValueError(f"unsupported jobs.refresh.if: {raw_if!r}")
    return triggers, job_if


def pull_request_filters(text: str) -> dict[str, list[str]]:
    """Return the structured branches and types filters under on.pull_request."""
    on_block = _get_on_block(_load_workflow(text))
    pr = on_block.get("pull_request")
    if not isinstance(pr, dict):
        return {}
    result: dict[str, list[str]] = {}
    for key in ("branches", "types"):
        if key in pr:
            value = pr[key]
            if not isinstance(value, list) or not all(isinstance(v, str) for v in value):
                raise ValueError(f"invalid on.pull_request.{key}: {value!r}")
            result[key] = value
    return result


def sender(login: str) -> dict:
    return {"login": login, "type": "Bot" if login.endswith("[bot]") else "User"}


def pr_event(action: str, login: str, changes: dict | None = None) -> tuple[str, dict]:
    payload = {"action": action, "sender": sender(login), "pull_request": {"number": 42}}
    if changes is not None:
        payload["changes"] = changes
    return "pull_request", payload


def review(action: str, login: str, body: str | None) -> tuple[str, dict]:
    payload = {"pull_request": {"number": 42}, "review": {"body": body}}
    return "pull_request_review", {"action": action, "sender": sender(login), **payload}


def review_comment(action: str, login: str) -> tuple[str, dict]:
    payload = {
        "pull_request": {"number": 42},
        "comment": {"user": {"login": login}, "body": "x"},
    }
    return "pull_request_review_comment", {
        "action": action,
        "sender": sender(login),
        **payload,
    }


def comment(action: str, login: str, body: str) -> tuple[str, dict]:
    payload = {
        "issue": {"number": 42, "pull_request": {"url": "u"}},
        "comment": {"user": {"login": login}, "body": body},
    }
    return "issue_comment", {"action": action, "sender": sender(login), **payload}


def other(event_name: str, login: str) -> tuple[str, dict]:
    return event_name, {"sender": sender(login)}


SUMMARY = "<!-- This is an auto-generated comment: summarize by coderabbit.ai -->\nWalkthrough"

EVENTS: list[tuple[str, tuple[str, dict], Outcome]] = [
    ("human push", pr_event("synchronize", "j5ik2o"), "evaluated"),
    ("bot push", pr_event("synchronize", "dependabot[bot]"), "evaluated"),
    ("PR opened", pr_event("opened", "j5ik2o"), "evaluated"),
    (
        "base retargeted to main",
        pr_event("edited", "j5ik2o", {"base": {"ref": {"from": "feature"}}}),
        "evaluated",
    ),
    (
        "PR body edit",
        pr_event("edited", "j5ik2o", {"body": {"from": "old"}}),
        "skipped",
    ),
    (
        "bot review with a body",
        review("submitted", "coderabbitai[bot]", "Actionable comments posted: 2"),
        "evaluated",
    ),
    (
        "bot thread reply",
        review("submitted", "coderabbitai[bot]", None),
        "evaluated",
    ),
    (
        "bot review with new threads and no body",
        review("submitted", "coderabbitai[bot]", None),
        "evaluated",
    ),
    (
        "bot review with an empty body",
        review("submitted", "coderabbitai[bot]", ""),
        "evaluated",
    ),
    (
        "bot thread reply comment",
        review_comment("created", "coderabbitai[bot]"),
        "no run",
    ),
    (
        "human thread reply comment",
        review_comment("created", "j5ik2o"),
        "no run",
    ),
    (
        "bot review edit",
        review("edited", "coderabbitai[bot]", "Actionable comments posted: 2"),
        "evaluated",
    ),
    (
        "dismissal of a bot review with no body",
        review("dismissed", "coderabbitai[bot]", None),
        "evaluated",
    ),
    ("human thread reply", review("submitted", "j5ik2o", None), "evaluated"),
    (
        "human reply in a review",
        review("submitted", "j5ik2o", "対応済み：直した"),
        "evaluated",
    ),
    (
        "human top-level reply",
        comment("created", "j5ik2o", "対応済み：直した"),
        "no run",
    ),
    (
        "CodeRabbit summary edit",
        comment("edited", "coderabbitai[bot]", SUMMARY),
        "no run",
    ),
    (
        "Codex top-level comment",
        comment("created", "chatgpt-codex-connector[bot]", "Codex Review"),
        "no run",
    ),
    ("daily refresh", other("schedule", "j5ik2o"), "evaluated"),
    ("manual refresh", other("workflow_dispatch", "j5ik2o"), "evaluated"),
]


def outcome(triggers: Triggers, job_if: str, event: tuple[str, dict]) -> Outcome:
    event_name, payload = event
    if event_name not in triggers:
        return "no run"
    types = triggers[event_name]
    if types is not None and payload.get("action") not in types:
        return "no run"
    context = {"github": {"event_name": event_name, "event": payload}, "inputs": {}}
    return "evaluated" if evaluate(job_if, context) else "skipped"


def violations(triggers: Triggers, job_if: str) -> list[str]:
    found = []
    for name, event, expected in EVENTS:
        actual = outcome(triggers, job_if, event)
        if actual != expected:
            found.append(f"{name}: {actual} (expected {expected})")
    return found


class ReviewThreadResolutionTriggers(unittest.TestCase):
    def test_runs_only_from_pr_events_and_evaluates_every_review(self):
        triggers, job_if = read_definition(WORKFLOW.read_text(encoding="utf-8"))
        self.assertEqual(violations(triggers, job_if), [])

    def test_every_new_head_on_main_gets_a_run(self):
        self.assertEqual(
            pull_request_filters(WORKFLOW.read_text(encoding="utf-8")),
            {"branches": ["main"], "types": ["opened", "synchronize", "reopened", "edited"]},
        )

    def test_block_sequence_types_are_parsed_and_duplicate_keys_rejected(self):
        block_seq = WORKFLOW.read_text(encoding="utf-8").replace(
            "types: [submitted, edited, dismissed]",
            "types:\n      - edited\n      - dismissed",
        )
        self.assertIn("bot review with a body: no run (expected evaluated)", violations(*read_definition(block_seq)))
        dup = "on:\n  pull_request:\n    types: [opened]\n  pull_request:\n    types: [synchronize]\njobs:\n  refresh:\n    uses: x\n"
        with self.assertRaisesRegex(ValueError, "duplicate YAML key"):
            read_definition(dup)

    def test_before_the_fix_comments_ran_on_main_and_pushes_got_no_status(self):
        self.assertEqual(
            violations(*read_definition(BEFORE)),
            [
                "human push: no run (expected evaluated)",
                "bot push: no run (expected evaluated)",
                "PR opened: no run (expected evaluated)",
                "base retargeted to main: no run (expected evaluated)",
                "PR body edit: no run (expected skipped)",
                "bot thread reply comment: evaluated (expected no run)",
                "human thread reply comment: evaluated (expected no run)",
                "human top-level reply: evaluated (expected no run)",
                "CodeRabbit summary edit: evaluated (expected no run)",
                "Codex top-level comment: evaluated (expected no run)",
            ],
        )

    def test_without_edited_a_base_retargeted_to_main_gets_no_status(self):
        text = WORKFLOW.read_text(encoding="utf-8").replace(
            "types: [opened, synchronize, reopened, edited]",
            "types: [opened, synchronize, reopened]",
        )
        self.assertEqual(
            violations(*read_definition(text)),
            [
                "base retargeted to main: no run (expected evaluated)",
                "PR body edit: no run (expected skipped)",
            ],
        )

    def test_readding_issue_comment_runs_on_main(self):
        triggers, job_if = read_definition(WORKFLOW.read_text(encoding="utf-8"))
        triggers_with_issue_comment = {
            **triggers,
            "issue_comment": {"created", "edited", "deleted"},
        }
        self.assertEqual(
            violations(triggers_with_issue_comment, job_if),
            [
                "human top-level reply: evaluated (expected no run)",
                "CodeRabbit summary edit: evaluated (expected no run)",
                "Codex top-level comment: evaluated (expected no run)",
            ],
        )

    def test_readding_review_comment_duplicates_thread_reply_runs(self):
        triggers, job_if = read_definition(WORKFLOW.read_text(encoding="utf-8"))
        triggers_with_review_comment = {
            **triggers,
            "pull_request_review_comment": {"created", "edited", "deleted"},
        }
        self.assertEqual(
            violations(triggers_with_review_comment, job_if),
            [
                "bot thread reply comment: evaluated (expected no run)",
                "human thread reply comment: evaluated (expected no run)",
            ],
        )

    def test_without_the_if_every_body_edit_is_evaluated(self):
        triggers, _ = read_definition(WORKFLOW.read_text(encoding="utf-8"))
        self.assertEqual(
            violations(triggers, "true"),
            ["PR body edit: evaluated (expected skipped)"],
        )

    def test_skipping_bot_reviews_with_no_body_misses_new_threads(self):
        triggers, job_if = read_definition(WORKFLOW.read_text(encoding="utf-8"))
        self.assertEqual(
            violations(triggers, f"({job_if}) && {SKIP_BOT_NO_BODY}"),
            [
                "bot thread reply: skipped (expected evaluated)",
                "bot review with new threads and no body: skipped (expected evaluated)",
                "bot review with an empty body: skipped (expected evaluated)",
            ],
        )


if __name__ == "__main__":
    unittest.main()
