"""Offline workflow YAML validation and landing-effect analysis helpers."""

import hashlib
import json
import re


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def _validate_yaml_tree(value):
    seen = set()

    def check(node, ancestors):
        if isinstance(node, (list, dict)):
            if id(node) in ancestors:
                raise ValueError("cyclic YAML")
            if id(node) in seen:
                raise ValueError("shared YAML alias expansion is unsupported")
            seen.add(id(node))
            for child in node.values() if isinstance(node, dict) else node:
                check(child, ancestors | {id(node)})

    check(value, set())


def _is_valid_on_shape(events):
    if isinstance(events, str) and events:
        return True
    if isinstance(events, list) and events and all(isinstance(x, str) for x in events):
        return True
    if not (isinstance(events, dict) and events):
        return False
    return all(
        isinstance(x, dict)
        or x == ""
        or (
            k == "schedule"
            and isinstance(x, list)
            and all(
                isinstance(item, dict) and isinstance(item.get("cron"), str)
                for item in x
            )
        )
        for k, x in events.items()
    )


def _validate_jobs(jobs):
    for job in jobs.values():
        if not isinstance(job, dict):
            raise ValueError("job must be a mapping")
        if "steps" in job and (
            not isinstance(job["steps"], list)
            or any(not isinstance(s, dict) for s in job["steps"])
        ):
            raise ValueError("steps must be a list of mappings")
        for key in ("uses", "if"):
            if key in job and not isinstance(job[key], str):
                raise ValueError(f"job {key} must be a string")
        if "strategy" in job and not isinstance(job["strategy"], dict):
            raise ValueError("strategy must be a mapping")
        for step in job.get("steps", []):
            for key in ("uses", "run", "if"):
                if key in step and not isinstance(step[key], str):
                    raise ValueError(f"step {key} must be a string")


def load_yaml(raw):
    try:
        import yaml
    except ImportError as exc:
        raise ValueError(
            "PyYAML required: use target/docs-venv/bin/python; no parser fallback"
        ) from exc

    class UniqueLoader(yaml.BaseLoader):
        def construct_mapping(self, node, deep=False):
            result = {}
            for key_node, value_node in node.value:
                key = self.construct_object(key_node, deep=deep)
                if not isinstance(key, str) or key in result:
                    raise ValueError("duplicate or non-string YAML key")
                result[key] = self.construct_object(value_node, deep=deep)
            return result

    try:
        value = yaml.load(raw, Loader=UniqueLoader)
    except yaml.YAMLError as exc:
        raise ValueError(f"invalid YAML: {exc}") from exc

    _validate_yaml_tree(value)
    if (
        not isinstance(value, dict)
        or "on" not in value
        or not isinstance(value.get("jobs"), dict)
    ):
        raise ValueError("workflow requires on and a jobs mapping")
    if not _is_valid_on_shape(value["on"]):
        raise ValueError("invalid on shape")
    _validate_jobs(value["jobs"])
    return value


def push_trigger(config, branch):
    evidence = dict(pointer="/on", raw=config)
    if isinstance(config, str):
        events = {config: ""}
    elif isinstance(config, list) and all(isinstance(x, str) for x in config):
        events = {x: "" for x in config}
    elif isinstance(config, dict):
        events = config
    else:
        return dict(status="unknown", reason="invalid on shape", **evidence)
    if "push" not in events:
        return dict(status="excluded", reason="no push event", **evidence)
    push = events["push"]
    if push == "":
        return dict(status="potential", reason="unfiltered push", **evidence)
    if not isinstance(push, dict):
        return dict(status="unknown", reason="invalid push shape", **evidence)
    if any(key not in {"branches", "tags"} for key in push):
        return dict(
            status="unknown",
            reason="unsupported push filter, including paths",
            **evidence,
        )
    for values in push.values():
        if (
            not isinstance(values, list)
            or not values
            or any(not isinstance(x, str) for x in values)
        ):
            return dict(status="unknown", reason="invalid filter shape", **evidence)
    if "branches" not in push:
        return dict(
            status="excluded" if "tags" in push else "potential",
            reason="tags-only" if "tags" in push else "unfiltered push",
            **evidence,
        )
    if any(any(c in x for c in "*?![+${}") for x in push["branches"]):
        return dict(
            status="unknown",
            reason="glob, negation or expression unevaluated",
            **evidence,
        )
    return dict(
        status="potential" if branch in push["branches"] else "excluded",
        reason="literal branch comparison",
        **evidence,
    )


def strings(value, pointer=""):
    if isinstance(value, dict):
        for key, child in value.items():
            yield from strings(
                child, pointer + "/" + key.replace("~", "~0").replace("/", "~1")
            )
    elif isinstance(value, list):
        for i, child in enumerate(value):
            yield from strings(child, pointer + "/" + str(i))
    elif isinstance(value, str):
        yield pointer, value


def _scan_workflow_strings(config, entry):
    for pointer, value in strings(config):
        for kind, pattern in (
            ("publish", r"publish|ci-release|sonatype"),
            ("tag_release", r"git\s+tag|gh\s+release|release"),
            ("deploy", r"deploy"),
        ):
            if re.search(pattern, value, re.IGNORECASE):
                entry["effect_candidates"].append(
                    dict(
                        kind=kind,
                        pointer=pointer,
                        raw=value,
                        conditions="See workflow conditions and raw job/step if; all unevaluated",
                    )
                )
        if pointer.endswith("/uses") or pointer.endswith("/run"):
            kind = (
                "run_or_local_script" if pointer.endswith("/run") else "external_action"
            )
            if pointer.endswith("/uses") and value.startswith("./"):
                kind = "local_action"
            if pointer.endswith("/uses") and pointer.count("/") == 3:
                kind = "unexpanded_reusable_workflow"
            entry["unknowns"].append(dict(kind=kind, pointer=pointer, raw=value))
        if "${{" in value or pointer.endswith(("/if", "/matrix")):
            entry["unknowns"].append(
                dict(kind="unevaluated_condition", pointer=pointer, raw=value)
            )


def _analyze_workflow(path, snapshot, report, inventory, workflow):
    entry = dict(inventory=inventory, **workflow, effect_candidates=[], unknowns=[])
    report["workflows"].append(entry)
    try:
        raw_path = (path.parent / workflow["raw_file"]).resolve()
        if path.parent.resolve() not in raw_path.parents:
            raise ValueError("raw reference must stay in snapshot directory")
        raw = raw_path.read_bytes()
        if digest(raw) != workflow["raw_sha256"]:
            raise ValueError("raw SHA256 mismatch")
        config = load_yaml(raw)
    except (OSError, ValueError, TypeError, KeyError, RecursionError) as exc:
        entry["trigger"] = dict(status="unknown", reason=str(exc))
        entry["unknowns"].append(dict(kind="definition_parse_failure", reason=str(exc)))
        report["parse_failures"] = True
        return
    entry["trigger"] = push_trigger(config["on"], snapshot.get("destination_branch"))
    if workflow.get("state") != "active":
        entry["unknowns"].append(
            dict(kind="workflow_state", observed=workflow.get("state"))
        )
    entry["conditions"] = {
        "on": config["on"],
        "jobs": {
            name: {
                k: job[k]
                for k in ("if", "strategy", "needs", "environment")
                if k in job
            }
            for name, job in config["jobs"].items()
        },
    }
    if isinstance(config["on"], dict) and "workflow_run" in config["on"]:
        report["indirect_candidates"].append(
            dict(
                inventory=inventory,
                path=workflow["path"],
                pointer="/on/workflow_run",
                raw=config["on"]["workflow_run"],
                reason="Upstream names, branches and types are not a push execution guarantee",
            )
        )
    for name, job in config["jobs"].items():
        for key in ("if", "strategy", "needs", "environment"):
            if key in job:
                entry["unknowns"].append(
                    dict(
                        kind="unevaluated_job_condition",
                        pointer="/jobs/"
                        + name.replace("~", "~0").replace("/", "~1")
                        + "/"
                        + key,
                        raw=job[key],
                    )
                )
    _scan_workflow_strings(config, entry)
    if entry["trigger"]["status"] == "unknown":
        entry["unknowns"].append(dict(kind="trigger_unknown", **entry["trigger"]))


def analyze(path):
    snapshot = json.loads(path.read_text())
    if not isinstance(snapshot, dict):
        raise ValueError("snapshot must be a mapping")
    inventories = snapshot.get("inventories", {})
    if not isinstance(inventories, dict) or any(
        not isinstance(items, list)
        or any(not isinstance(w, dict) or "path" not in w for w in items)
        for items in inventories.values()
    ):
        raise ValueError("inventories must map names to workflow lists")
    report = dict(
        repository=snapshot.get("repository"),
        destination_branch=snapshot.get("destination_branch"),
        prospective_tree_verified=False,
        workflows=[],
        indirect_candidates=[],
        unknowns=list(snapshot.get("unknowns", [])),
        parse_failures=False,
        collection_complete=snapshot.get("collection_complete") is True,
    )
    report["unknowns"].append(
        dict(
            kind="prospective_tree_unverified",
            reason="Candidate head is not a verified prospective squash tree",
        )
    )
    if snapshot.get("collection_complete") is not True or not snapshot.get(
        "inventories"
    ):
        report["unknowns"].append(dict(kind="missing_collection"))
    base = {w["path"]: w.get("git_blob_sha") for w in inventories.get("base", [])}
    head = {w["path"]: w.get("git_blob_sha") for w in inventories.get("head", [])}
    if base != head:
        report["unknowns"].append(dict(kind="changed_workflow_inventory"))
    for inventory, workflows in inventories.items():
        for workflow in workflows:
            _analyze_workflow(path, snapshot, report, inventory, workflow)
    report["unknowns"].extend(
        dict(inventory=w["inventory"], path=w["path"], **u)
        for w in report["workflows"]
        for u in w["unknowns"]
    )
    return report
