#!/usr/bin/env python3
"""Read-only workflow evidence collection and deliberately limited offline analysis."""

import argparse
import base64
import json
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

_TOOLS_DIR = str(Path(__file__).resolve().parent)
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

from landing_effects_analysis import (  # noqa: E402
    analyze as analyze,
)
from landing_effects_analysis import (
    digest as digest,
)
from landing_effects_analysis import (
    load_yaml as load_yaml,
)
from landing_effects_analysis import (
    push_trigger as push_trigger,
)
from landing_effects_analysis import (
    strings as strings,
)


def now():
    return datetime.now(timezone.utc).isoformat()


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n")


def observed_object(value, name, unknowns):
    """Validate an optional GitHub API object while preserving absent evidence."""
    if value is None:
        return {}
    if not isinstance(value, dict):
        unknowns.append(dict(kind="invalid_api_object", object=name))
        return {}
    return value


def nested_object(value, key, name, unknowns):
    child = value.get(key)
    if child is None:
        return {}
    if not isinstance(child, dict):
        unknowns.append(dict(kind="invalid_api_object", object=name))
        return {}
    return child


class Collector:
    def __init__(self, out):
        self.out = out
        self.sources = []
        self.unknowns = []
        self.failed = False

    def get(self, endpoint, allow_404=False):
        index = len(self.sources)
        stem = f"api-{index:03}"
        args = ["gh", "api", "--method", "GET", endpoint]
        started = now()
        result = subprocess.run(args, capture_output=True, check=False)
        (self.out / (stem + ".stdout")).write_bytes(result.stdout)
        (self.out / (stem + ".stderr")).write_bytes(result.stderr)
        source = dict(
            api=endpoint,
            args=args,
            started_at=started,
            finished_at=now(),
            exit_code=result.returncode,
            stdout=stem + ".stdout",
            stderr=stem + ".stderr",
            sha256=digest(result.stdout),
        )
        self.sources.append(source)
        try:
            value = json.loads(result.stdout)
        except (ValueError, UnicodeError):
            value = None
        if result.returncode or not isinstance(value, dict):
            managed = (
                allow_404 and isinstance(value, dict) and value.get("status") == "404"
            )
            self.unknowns.append(
                dict(
                    kind="managed_workflow_404" if managed else "collection_failure",
                    source=index,
                    api=endpoint,
                )
            )
            self.failed |= not managed
            return None
        return value

    def inventory(self, repo, revision, states, label):
        tree = self.get(f"repos/{repo}/git/trees/{revision}?recursive=1")
        if not isinstance(tree, dict) or not isinstance(tree.get("tree"), list):
            self.failed = True
            self.unknowns.append(dict(kind="missing_inventory", inventory=label))
            return []
        if tree.get("truncated"):
            self.failed = True
            self.unknowns.append(dict(kind="truncated_inventory", inventory=label))
        workflows = []
        for item in tree["tree"]:
            path = item["path"]
            if (
                item.get("type") != "blob"
                or not path.startswith(".github/workflows/")
                or path.count("/") != 2
                or not path.endswith((".yml", ".yaml"))
            ):
                continue
            blob = self.get(f"repos/{repo}/git/blobs/{item['sha']}")
            entry = dict(
                path=path,
                git_blob_sha=item["sha"],
                source_revision=revision,
                state=states.get(path, "unknown"),
                raw_file=None,
                source_api=f"repos/{repo}/git/blobs/{item['sha']}",
                source_index=len(self.sources) - 1,
            )
            try:
                raw = base64.b64decode("".join(blob["content"].split()), validate=True)
                if blob.get("encoding") != "base64":
                    raise ValueError("unsupported blob encoding")
                filename = f"{label}-{len(workflows):03}.yaml"
                (self.out / filename).write_bytes(raw)
                entry.update(raw_file=filename, raw_sha256=digest(raw))
            except (TypeError, KeyError, ValueError):
                self.failed = True
                self.unknowns.append(dict(kind="missing_definition", path=path))
            workflows.append(entry)
        return workflows


def _workflow_state_inventory(collector, value, unknowns, phase=None):
    listing = observed_object(value, "workflow_state_inventory", unknowns)
    workflows = listing.get("workflows")
    if not isinstance(workflows, list) or any(
        not isinstance(w, dict) or not isinstance(w.get("path"), str) for w in workflows
    ):
        collector.failed = True
        unknowns.append(
            dict(
                kind="invalid_workflow_state_inventory",
                **({"phase": phase} if phase else {}),
            )
        )
        return {"workflows": []}
    return listing


def _observation_identities(collector, obs, unknowns, phase=None):
    # Compare the identities and workflow states, not unrelated volatile PR fields.
    p = observed_object(obs["pr"], "pull_request", unknowns)
    b = observed_object(obs["branch"], "branch", unknowns)
    w = _workflow_state_inventory(collector, obs["workflows"], unknowns, phase)
    commit = nested_object(b, "commit", "branch.commit", unknowns)
    pr_base_identity = nested_object(p, "base", "pull_request.base", unknowns)
    pr_head_identity = nested_object(p, "head", "pull_request.head", unknowns)
    return (
        commit.get("sha"),
        pr_base_identity.get("sha"),
        pr_head_identity.get("sha"),
        p.get("state"),
        sorted(
            (x["path"], x.get("state"))
            for x in w.get("workflows", [])
            if isinstance(x, dict) and isinstance(x.get("path"), str)
        ),
    )


def _collect_inventories(collector, args, prefix, base, head, states):
    inventories = {}
    for label, revision in (("base", base), ("head", head)):
        if not revision:
            collector.failed = True
            collector.unknowns.append(dict(kind="missing_revision", inventory=label))
        else:
            inventories[label] = collector.inventory(args.repo, revision, states, label)
    paths = {w["path"] for w in inventories.get("base", [])}
    for path in states.keys() - paths:
        collector.get(f"{prefix}/contents/{path}?ref={base}", allow_404=True)
        collector.unknowns.append(
            dict(
                kind="api_workflow_without_repository_definition",
                path=path,
                state=states[path],
            )
        )
    return inventories


def collect(args):
    out = args.out.resolve()
    root = Path(__file__).resolve().parents[1]
    if out == root or (root in out.parents and root / "target" not in out.parents):
        raise ValueError("Store raw evidence under target/ or outside the repository")
    out.mkdir(parents=True, exist_ok=False)
    c = Collector(out)
    prefix = f"repos/{args.repo}"

    def observe():
        return dict(
            branch=c.get(f"{prefix}/branches/{args.branch}"),
            pr=c.get(f"{prefix}/pulls/{args.pr}") if args.pr else None,
            workflows=c.get(f"{prefix}/actions/workflows?per_page=100"),
        )

    before = observe()
    branch = observed_object(before["branch"], "branch", c.unknowns)
    base = nested_object(branch, "commit", "branch.commit", c.unknowns).get("sha")
    pr = observed_object(before["pr"], "pull_request", c.unknowns)
    pr_head = nested_object(pr, "head", "pull_request.head", c.unknowns)
    pr_base = nested_object(pr, "base", "pull_request.base", c.unknowns)
    head = args.head or pr_head.get("sha") or base
    if args.pr and pr_base.get("ref") != args.branch:
        c.failed = True
        c.unknowns.append(dict(kind="pr_destination_mismatch"))
    listing = _workflow_state_inventory(c, before["workflows"], c.unknowns)
    states = {
        w["path"]: w.get("state", "unknown") for w in listing.get("workflows", [])
    }
    if listing.get("total_count", 0) > 100:
        c.failed = True
        c.unknowns.append(dict(kind="workflow_state_pagination_unsupported"))
    inventories = _collect_inventories(c, args, prefix, base, head, states)
    c.get(f"{prefix}/actions/permissions")
    c.get(f"{prefix}/actions/permissions/workflow")
    after = observe()
    after_unknowns = []
    if _observation_identities(c, before, []) != _observation_identities(
        c, after, after_unknowns, "after"
    ):
        c.unknowns.append(dict(kind="observation_drift"))
    c.unknowns.extend(after_unknowns)
    if any(item.get("kind") == "invalid_api_object" for item in c.unknowns):
        c.failed = True
    snapshot = dict(
        format_version=1,
        repository=args.repo,
        destination_branch=args.branch,
        observed_base_sha=base,
        observed_head_sha=head,
        pr=args.pr,
        observed_pr_base_sha=pr_base.get("sha"),
        started_at=c.sources[0]["started_at"],
        finished_at=now(),
        prospective_tree_verified=False,
        inventories=inventories,
        unknowns=c.unknowns,
        sources=c.sources,
        collection_complete=not c.failed,
    )
    save(out / "snapshot.json", snapshot)
    report = analyze(out / "snapshot.json")
    save(out / "analysis.json", report)
    print(
        json.dumps(
            dict(
                snapshot=str(out / "snapshot.json"),
                unknowns=report["unknowns"],
                evidence_saved=not c.failed,
            ),
            indent=2,
        )
    )
    return 1 if c.failed or report["parse_failures"] else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    collect_parser = sub.add_parser("collect")
    collect_parser.add_argument("--repo", required=True)
    collect_parser.add_argument("--branch", default="main")
    mode = collect_parser.add_mutually_exclusive_group()
    mode.add_argument("--pr", type=int)
    mode.add_argument(
        "--head", help="Explicit candidate revision; default is observed branch SHA"
    )
    collect_parser.add_argument("--out", required=True, type=Path)
    offline = sub.add_parser("analyze")
    offline.add_argument("snapshot", type=Path)
    args = parser.parse_args()
    if args.command == "collect":
        if not re.fullmatch(r"[\w.-]+/[\w.-]+", args.repo) or not re.fullmatch(
            r"[\w./-]+", args.branch
        ):
            parser.error("Invalid repository or branch")
        if args.head and not re.fullmatch(r"[0-9a-fA-F]{40}", args.head):
            parser.error("--head requires a full commit SHA")
    try:
        if args.command == "collect":
            return collect(args)
        report = analyze(args.snapshot)
        print(json.dumps(report, indent=2, ensure_ascii=False))
        return 1 if report["parse_failures"] or not report["collection_complete"] else 0
    except (OSError, ValueError, KeyError, TypeError, RecursionError) as exc:
        print(f"landing-effects: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
