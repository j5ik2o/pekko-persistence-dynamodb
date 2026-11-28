#!/usr/bin/env bash
# The steps of the scheduled Quint check (#1038) that the workflows call as
# subcommands, so tools/tests can run them without a workflow:
#   inputs     check SEED, SAMPLES_FACTOR and SHA, copy this script to
#              $RUNNER_TEMP, and write sha, seed and factor to $GITHUB_OUTPUT
#   classify   read the result of the check in $FINDINGS_DIR and write
#              findings, warnings and broken to $GITHUB_OUTPUT (always exit 0)
#   pr-summary append the summary of the second-seed check to
#              $GITHUB_STEP_SUMMARY (always exit 0)
# Design: docs/design/quint-scheduled.md.
set -uo pipefail

cmd=${1:-}

# output <key> <value>: append one output to $GITHUB_OUTPUT.
output() {
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    printf '%s=%s\n' "$1" "$2" >>"$GITHUB_OUTPUT"
  fi
}

do_inputs() {
  # Copy this script first: checking out an older SHA can move HEAD to a
  # commit that does not have this script yet, and classify runs the copy.
  if [ -n "${RUNNER_TEMP:-}" ]; then
    mkdir -p "$RUNNER_TEMP"
    cp "$0" "$RUNNER_TEMP/quint-scheduled-steps.sh"
  fi
  local seed=${SEED:-}
  if [ -z "$seed" ]; then
    seed="0x$(od -An -N8 -tx8 /dev/urandom | tr -d ' \n')"
  elif [[ ! $seed =~ ^0x[0-9a-f]{1,16}$ ]]; then
    echo "::error::SEED must be 0x followed by 1 to 16 lower-case hex digits, not '$seed'"
    exit 1
  fi
  local factor=${SAMPLES_FACTOR:-}
  if [[ ! $factor =~ ^[1-5]$ ]]; then
    echo "::error::SAMPLES_FACTOR must be 1 to 5, not '$factor'"
    exit 1
  fi
  local sha=${SHA:-}
  if [ -n "$sha" ]; then
    if [[ ! $sha =~ ^[0-9a-f]{40}$ ]]; then
      echo "::error::SHA must be a 40 digit lower-case hex SHA, not '$sha'"
      exit 1
    fi
    if ! git merge-base --is-ancestor "$sha" HEAD; then
      echo "::error::SHA $sha is not an ancestor of HEAD"
      exit 1
    fi
    git checkout --quiet --detach "$sha" || {
      echo "::error::could not check out SHA $sha"
      exit 1
    }
  fi
  output sha "$(git rev-parse HEAD)"
  output seed "$seed"
  output factor "$factor"
}

# has_lines <file>: the file exists and has at least one line.
has_lines() {
  [ -f "$1" ] && [ -s "$1" ]
}

# jsonl_unreadable <file> <fields...>: a line of the file is not a JSON object
# or lacks one of the fields.
jsonl_unreadable() {
  local file=$1
  shift
  [ -f "$file" ] || return 1
  local filter='type == "object"'
  local f
  for f in "$@"; do
    filter="$filter and has(\"$f\")"
  done
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    [ -n "$line" ] || continue
    if ! printf '%s' "$line" | jq -e "$filter" >/dev/null 2>&1; then
      return 0
    fi
  done <"$file"
  return 1
}

do_classify() {
  local dir=${FINDINGS_DIR:-}
  if [ -n "$dir" ]; then
    mkdir -p "$dir"
  fi
  local status=${STATUS:-}
  local outcome=${SPECS_OUTCOME:-}
  local findings=false warnings=false
  if [ -n "$dir" ] && has_lines "$dir/findings.jsonl"; then findings=true; fi
  if [ -n "$dir" ] && has_lines "$dir/warnings.jsonl"; then warnings=true; fi
  local errors=false
  if [ -n "$dir" ] && has_lines "$dir/errors.jsonl"; then errors=true; fi

  local reasons=()
  if [ -z "$status" ]; then
    if [ "$outcome" = skipped ]; then
      reasons+=(previous-step-failed)
    else
      reasons+=(timed-out-or-killed)
    fi
  fi
  if [ -z "$dir" ] || [ ! -f "$dir/started" ]; then
    reasons+=(not-started)
  fi
  if [ "$errors" = true ]; then
    reasons+=(errors)
  fi
  if [ -n "$status" ] && [ "$status" != 0 ] && [ "$findings" = false ] && [ "$errors" = false ]; then
    reasons+=(exit-without-findings)
  fi
  if [ "$status" = 0 ] && { [ "$findings" = true ] || [ "$errors" = true ]; }; then
    reasons+=(findings-with-exit-0)
  fi
  local unreadable=1
  if [ -n "$dir" ]; then
    if jsonl_unreadable "$dir/findings.jsonl" kind list line file args stable_args name output ||
      jsonl_unreadable "$dir/warnings.jsonl" kind list line file args stable_args name output reason count ||
      jsonl_unreadable "$dir/errors.jsonl" file message; then
      unreadable=0
    fi
  fi
  if [ "$unreadable" -eq 0 ]; then
    reasons+=(unreadable-line)
  fi

  local broken=false
  if [ ${#reasons[@]} -gt 0 ]; then
    broken=true
  fi
  output findings "$findings"
  output warnings "$warnings"
  output broken "$broken"
  if [ -n "$dir" ]; then
    if [ "$broken" = true ]; then
      local tmp="$dir/broken.json.tmp.$$"
      if [ ${#reasons[@]} -eq 0 ]; then
        printf '{"reasons": []}\n' >"$tmp"
      else
        printf '%s\n' "${reasons[@]}" | jq -R . | jq -s -c '{reasons: .}' >"$tmp"
      fi
      mv "$tmp" "$dir/broken.json"
    else
      rm -f "$dir/broken.json"
    fi
  fi
  exit 0
}

do_pr_summary() {
  local dir=${FINDINGS_DIR:-}
  local findings=${FINDINGS:-}
  local warnings=${WARNINGS:-}
  local broken=${BROKEN:-}
  local seed=${QUINT_SEED:-}
  local factor=${QUINT_SAMPLES_FACTOR:-}
  local enforce=${QUINT_SEED_ENFORCE:-}
  local pr=${PR_NUMBER:-}
  local sha
  sha=$(git rev-parse HEAD 2>/dev/null || echo unknown)

  local result
  if [ -z "$findings" ] || [ -z "$warnings" ] || [ -z "$broken" ]; then
    result=broken
  elif [ "$findings" = true ] && [ "$broken" = true ]; then
    result=finding,broken
  elif [ "$findings" = true ]; then
    result=finding
  elif [ "$broken" = true ]; then
    result=broken
  elif [ "$warnings" = true ]; then
    result=warning
  else
    result=ok
  fi

  local limit=900000
  local work_summary
  work_summary=$(mktemp)
  local truncated=false
  {
    echo "## Quint seed check (second seed)"
    if [ "$enforce" = false ]; then
      echo "This check is not required yet (trial period)."
    fi
    echo "Result: $result"
    echo "seed $seed, samples factor $factor"
    echo "Test merge: $sha"
    if [ "$broken" = true ] && [ -n "$dir" ] && [ -f "$dir/broken.json" ]; then
      local reasons_text
      reasons_text=$(jq -r '.reasons // [] | join(", ")' "$dir/broken.json" 2>/dev/null || echo "")
      if [ -n "$reasons_text" ]; then
        echo "Broken reasons: $reasons_text"
      fi
    fi
    echo "Re-run on the runner: use Re-run jobs on this run. The bundle artifact is kept for one day; after that, use Re-run all jobs instead."
    echo "Reproduce locally (the evaluator differs): git fetch origin pull/$pr/merge && git checkout FETCH_HEAD && npm ci && QUINT_SEED=$seed QUINT_SAMPLES_FACTOR=$factor bash tools/quint-check-specs.sh"
    if [ "$findings" = true ]; then
      echo "The job seed $seed re-runs every sample of a line. The value in the violation output's Use --seed=... --backend=rust to reproduce. line is the seed of the one violating trace; replacing the line's --seed with that value shows the same violation at once."
    fi
  } >"$work_summary"

  # One block per finding: the first 60 lines of its output, in a fence longer
  # than the longest run of backticks in them. Stop before the summary would
  # pass the limit and say that the rest is in the artifact.
  if [ -n "$dir" ] && [ -f "$dir/findings.jsonl" ]; then
    local line outfile block shown longest fence_len fence size block_size
    while IFS= read -r line || [ -n "$line" ]; do
      [ -n "$line" ] || continue
      outfile=$(printf '%s' "$line" | jq -r '.output // empty' 2>/dev/null || true)
      [ -n "$outfile" ] || continue
      [ -f "$dir/$outfile" ] || continue
      shown=$(mktemp)
      head -n 60 "$dir/$outfile" >"$shown"
      longest=$(grep -oE '`+' "$shown" | awk '{ if (length($0) > m) m = length($0) } END { print m + 0 }')
      fence_len=$((longest + 1))
      if [ "$fence_len" -lt 3 ]; then fence_len=3; fi
      fence=$(printf '%*s' "$fence_len" '' | tr ' ' '`')
      block=$(mktemp)
      {
        echo ""
        echo "Finding output: $outfile"
        echo "$fence"
        cat "$shown"
        echo "$fence"
      } >"$block"
      size=$(wc -c <"$work_summary")
      block_size=$(wc -c <"$block")
      # Leave room for the closing note.
      if [ $((size + block_size)) -gt $((limit - 200)) ]; then
        truncated=true
        rm -f "$block" "$shown"
        break
      fi
      cat "$block" >>"$work_summary"
      rm -f "$block" "$shown"
    done <"$dir/findings.jsonl"
  fi
  if [ "$truncated" = true ]; then
    echo "The rest of the findings is in the artifact." >>"$work_summary"
  fi
  # Never pass the limit, even if the header alone somehow would.
  if [ "$(wc -c <"$work_summary")" -gt "$limit" ]; then
    local cut
    cut=$(mktemp)
    head -c $((limit - 100)) "$work_summary" >"$cut"
    echo "" >>"$cut"
    echo "The rest of the findings is in the artifact." >>"$cut"
    mv "$cut" "$work_summary"
  fi
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    cat "$work_summary" >>"$GITHUB_STEP_SUMMARY"
  fi
  rm -f "$work_summary"
  exit 0
}

case $cmd in
  inputs) do_inputs ;;
  classify) do_classify ;;
  pr-summary) do_pr_summary ;;
  *)
    echo "::error::usage: quint-scheduled-steps.sh inputs|classify|pr-summary" >&2
    exit 1
    ;;
esac
