#!/usr/bin/env bash
# File the results of the scheduled Quint check as issues (#1038):
# findings, then warnings, then a broken check, in that order.
# Reads EVENT, REF, RUN_URL, SHA, SEED, FACTOR, CHECK_RESULT, FINDINGS,
# WARNINGS, BROKEN, BROKEN_EVENTS, GH_TOKEN and FINDINGS_DIR.
set -euo pipefail

EVENT_VALUE=${EVENT:-}
REF_VALUE=${REF:-}
RUN_URL_VALUE=${RUN_URL:-}
SHA_VALUE=${SHA:-}
SEED_VALUE=${SEED:-}
FACTOR_VALUE=${FACTOR:-}
CHECK_RESULT_VALUE=${CHECK_RESULT:-}
BROKEN_VALUE=${BROKEN:-}
BROKEN_EVENTS_VALUE=${BROKEN_EVENTS:-}
TOKEN_VALUE=${GH_TOKEN:-}
DIR_VALUE=${FINDINGS_DIR:-}

WORK_DIR=$(mktemp -d)
trap 'rm -rf "$WORK_DIR"' EXIT
SEEN_FILE="$WORK_DIR/seen"
touch "$SEEN_FILE"
WARNED_UNREADABLE=false

warn_unreadable() {
  if [ "$WARNED_UNREADABLE" = false ]; then
    WARNED_UNREADABLE=true
    echo "::warning::skipped a row of the Quint findings that could not be read"
  fi
}

row_readable() {
  printf '%s' "$1" | jq -e 'type == "object" and has("kind") and has("file") and has("stable_args")' >/dev/null 2>&1
}

sha256_hex() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum | awk '{print $1}'
  else
    shasum -a 256 | awk '{print $1}'
  fi
}

key_of() {
  # $1: a JSON array printed by jq -c
  printf '%s' "$1" | sha256_hex | cut -c1-16
}

check_token_in_file() {
  # $1: a file whose contents must not hold the token
  if [ -n "$TOKEN_VALUE" ] && [ -f "$1" ]; then
    if grep -qF "$TOKEN_VALUE" "$1"; then
      echo "::error::an output holds the token; not filing it" >&2
      exit 1
    fi
  fi
}

check_token_in_text() {
  if [ -n "$TOKEN_VALUE" ] && [ -f "$1" ]; then
    if grep -qF "$TOKEN_VALUE" "$1"; then
      echo "::error::a text to post holds the token; not filing it" >&2
      exit 1
    fi
  fi
}

fence_for() {
  # $1: shown text file; prints a fence longer than every backtick run in it
  local longest
  longest=$(awk '{ n=0; for (i=1; i<=length($0); i++) { c=substr($0,i,1); if (c=="`") { n++; if (n>m) m=n } else { n=0 } } } END { print m+0 }' "$1")
  local len=$((longest + 1))
  if [ "$len" -lt 3 ]; then len=3; fi
  printf '%*s' "$len" '' | tr ' ' '`'
}

append_output_section() {
  # $1: output file, $2: destination, $3: body or comment
  local src=$1 dest=$2 mode=$3
  [ -f "$src" ] || return 0
  check_token_in_file "$src"
  local shown="$WORK_DIR/shown.$$.${RANDOM:-0}"
  local truncated=false
  if [ "$mode" = comment ]; then
    head -n 60 "$src" >"$shown"
    if [ "$(wc -l <"$src" | tr -d ' ')" -gt "$(wc -l <"$shown" | tr -d ' ')" ]; then
      truncated=true
    fi
    local dest_size budget shown_size
    dest_size=$(wc -c <"$dest" | tr -d ' ')
    budget=$((65536 - dest_size - 300))
    if [ "$budget" -lt 0 ]; then
      budget=0
    fi
    shown_size=$(wc -c <"$shown" | tr -d ' ')
    if [ "$shown_size" -gt "$budget" ]; then
      head -c "$budget" "$shown" >"$shown.cut"
      mv "$shown.cut" "$shown"
      truncated=true
    fi
  else
    head -c 50000 "$src" >"$shown"
    if [ "$(wc -c <"$src" | tr -d ' ')" -gt 50000 ]; then
      truncated=true
    fi
  fi
  local fence
  fence=$(fence_for "$shown")
  {
    echo ""
    echo "$fence"
    cat "$shown"
    printf '\n'
    echo "$fence"
  } >>"$dest"
  if [ "$truncated" = true ]; then
    echo "The rest of the output is in the artifact quint-findings." >>"$dest"
  fi
  rm -f "$shown"
}

common_header() {
  # $1: destination, $2: key
  {
    echo "Quint scheduled check on $REF_VALUE"
    echo ""
    echo "SHA: $SHA_VALUE"
    echo "Ref: $REF_VALUE"
    echo "Seed: $SEED_VALUE"
    echo "Samples factor: $FACTOR_VALUE"
    echo "Run: $RUN_URL_VALUE"
    echo ""
    echo "Reproduce on a runner: run the workflow \"Quint scheduled\" on $REF_VALUE with seed $SEED_VALUE, samples_factor $FACTOR_VALUE, sha $SHA_VALUE."
    echo "Reproduce locally (the evaluator differs): git checkout $SHA_VALUE && npm ci && QUINT_SEED=$SEED_VALUE QUINT_SAMPLES_FACTOR=$FACTOR_VALUE bash tools/quint-check-specs.sh"
    echo ""
    printf '<!-- quint-scheduled key=%s -->\n' "$2"
  } >"$1"
}

file_issue() {
  # $1: label, $2: key, $3: title, $4: body file, $5: comment file
  local label=$1 key=$2 title=$3 body_file=$4 comment_file=$5
  local color description
  case "$label" in
    quint-scheduled) color=d73a4a; description="Quint scheduled check found a violation" ;;
    quint-scheduled-warning) color=fbca04; description="Quint scheduled check warning" ;;
    quint-scheduled-broken) color=5319e7; description="Quint scheduled check could not run" ;;
    *) color=ededed; description="Quint scheduled check" ;;
  esac
  gh label create "$label" --force --color "$color" --description "$description" </dev/null >/dev/null
  local list_file="$WORK_DIR/list.json"
  gh issue list --label "$label" --state all --limit 1000 --json number,state,body,closedAt </dev/null >"$list_file"
  local marker="<!-- quint-scheduled key=$key -->"
  local open_number open_count closed_number
  open_number=$(jq -r --arg m "$marker" '[.[] | select(.body != null and (.body | contains($m))) | select(.state == "OPEN")] | sort_by(.number) | .[0].number // empty' "$list_file")
  open_count=$(jq -r --arg m "$marker" '[.[] | select(.body != null and (.body | contains($m))) | select(.state == "OPEN")] | length' "$list_file")
  closed_number=$(jq -r --arg m "$marker" '[.[] | select(.body != null and (.body | contains($m))) | select(.state != "OPEN")] | sort_by(.closedAt // "") | .[-1].number // empty' "$list_file")
  if [ -n "$open_number" ]; then
    if [ "$open_count" -gt 1 ]; then
      echo "::warning::more than one open issue has key $key; commenting on #$open_number"
    fi
    check_token_in_text "$comment_file"
    gh issue comment "$open_number" --body-file "$comment_file" </dev/null >/dev/null
    return 0
  fi
  if [ -n "$closed_number" ]; then
    echo "" >>"$body_file"
    echo "This was reported before in #$closed_number, which is closed." >>"$body_file"
  fi
  check_token_in_text "$body_file"
  gh issue create --title "$title" --label "$label" --body-file "$body_file" </dev/null >/dev/null
}

already_seen() {
  grep -qx "$1" "$SEEN_FILE"
}

mark_seen() {
  echo "$1" >>"$SEEN_FILE"
}

process_findings() {
  local file="$DIR_VALUE/findings.jsonl"
  [ -n "$DIR_VALUE" ] && [ -f "$file" ] || return 0
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    [ -n "$line" ] || continue
    if ! row_readable "$line"; then
      warn_unreadable
      continue
    fi
    local kind spec_file row_line name stable output_name array key label title body comment
    kind=$(printf '%s' "$line" | jq -r '.kind')
    spec_file=$(printf '%s' "$line" | jq -r '.file')
    row_line=$(printf '%s' "$line" | jq -r '.line')
    name=$(printf '%s' "$line" | jq -r '.name // empty')
    stable=$(printf '%s' "$line" | jq -c '.stable_args')
    output_name=$(printf '%s' "$line" | jq -r '.output // empty')
    if [ "$kind" = test ]; then
      array=$(jq -cn --arg k "$kind" --arg f "$spec_file" --argjson n "$(printf '%s' "$line" | jq -c '.name')" --arg r "$REF_VALUE" '[$k, $f, $n, $r]')
      title="Quint の定期検査で違反：$spec_file の $name（test）"
    else
      array=$(jq -cn --arg k "$kind" --arg f "$spec_file" --argjson s "$stable" --argjson n "$(printf '%s' "$line" | jq -c '.name')" --arg r "$REF_VALUE" '[$k, $f, $s, $n, $r]')
      title="Quint の定期検査で違反：$spec_file line $row_line（invariant）"
    fi
    key=$(key_of "$array")
    if already_seen "$key"; then
      continue
    fi
    mark_seen "$key"
    label="quint-scheduled"
    body="$WORK_DIR/body-finding-$key"
    comment="$WORK_DIR/comment-finding-$key"
    common_header "$body" "$key"
    {
      echo ""
      echo "Finding: $kind $spec_file line $row_line $name"
      echo "Args: $(printf '%s' "$line" | jq -c '.args')"
    } >>"$body"
    common_header "$comment.tmp" "$key"
    # The comment does not need the marker; keep the same context lines.
    {
      echo "Quint scheduled check on $REF_VALUE"
      echo ""
      echo "SHA: $SHA_VALUE"
      echo "Ref: $REF_VALUE"
      echo "Seed: $SEED_VALUE"
      echo "Samples factor: $FACTOR_VALUE"
      echo "Run: $RUN_URL_VALUE"
      echo ""
      echo "Finding: $kind $spec_file line $row_line $name"
    } >"$comment"
    rm -f "$comment.tmp"
    if [ -n "$output_name" ] && [ -f "$DIR_VALUE/$output_name" ]; then
      check_token_in_file "$DIR_VALUE/$output_name"
      append_output_section "$DIR_VALUE/$output_name" "$body" body
      append_output_section "$DIR_VALUE/$output_name" "$comment" comment
    fi
    file_issue "$label" "$key" "$title" "$body" "$comment"
  done <"$file"
}

process_warnings() {
  local file="$DIR_VALUE/warnings.jsonl"
  [ -n "$DIR_VALUE" ] && [ -f "$file" ] || return 0
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    [ -n "$line" ] || continue
    if ! row_readable "$line"; then
      warn_unreadable
      continue
    fi
    local kind spec_file row_line name reason count stable output_name array key label title body comment
    kind=$(printf '%s' "$line" | jq -r '.kind')
    spec_file=$(printf '%s' "$line" | jq -r '.file')
    row_line=$(printf '%s' "$line" | jq -r '.line')
    name=$(printf '%s' "$line" | jq -r '.name // empty')
    reason=$(printf '%s' "$line" | jq -r '.reason // empty')
    count=$(printf '%s' "$line" | jq -r '.count // empty')
    stable=$(printf '%s' "$line" | jq -c '.stable_args')
    output_name=$(printf '%s' "$line" | jq -r '.output // empty')
    if [ "$kind" = control ]; then
      array=$(jq -cn --arg k "$kind" --arg f "$spec_file" --argjson s "$stable" --argjson rs "$(printf '%s' "$line" | jq -c '.reason')" --arg r "$REF_VALUE" '[$k, $f, $s, $rs, $r]')
      title="Quint の定期検査の警告：$spec_file line $row_line の陰性対照（$reason）"
    else
      array=$(jq -cn --arg k witness --arg f "$spec_file" --argjson s "$stable" --argjson n "$(printf '%s' "$line" | jq -c '.name')" --arg r "$REF_VALUE" '[$k, $f, $s, $n, $r]')
      title="Quint の定期検査の警告：$spec_file line $row_line の witness $name が 0 回"
    fi
    key=$(key_of "$array")
    if already_seen "$key"; then
      continue
    fi
    mark_seen "$key"
    label="quint-scheduled-warning"
    body="$WORK_DIR/body-warning-$key"
    comment="$WORK_DIR/comment-warning-$key"
    common_header "$body" "$key"
    {
      echo ""
      echo "Warning: $kind $spec_file line $row_line $name"
      if [ "$kind" = control ]; then
        echo "Reason: $reason"
      else
        echo "Count: $count"
        echo "Witness $name was seen $count times. See the comment at the top of the ci-runs.txt list for how to look into a witness that is seen 0 times."
      fi
      echo "Args: $(printf '%s' "$line" | jq -c '.args')"
    } >>"$body"
    {
      echo "Quint scheduled check on $REF_VALUE"
      echo ""
      echo "SHA: $SHA_VALUE"
      echo "Ref: $REF_VALUE"
      echo "Seed: $SEED_VALUE"
      echo "Samples factor: $FACTOR_VALUE"
      echo "Run: $RUN_URL_VALUE"
      echo ""
      echo "Warning: $kind $spec_file line $row_line $name"
      if [ "$kind" = control ]; then
        echo "Reason: $reason"
      else
        echo "Count: $count"
      fi
    } >"$comment"
    if [ -n "$output_name" ] && [ -f "$DIR_VALUE/$output_name" ]; then
      check_token_in_file "$DIR_VALUE/$output_name"
      append_output_section "$DIR_VALUE/$output_name" "$body" body
      append_output_section "$DIR_VALUE/$output_name" "$comment" comment
    fi
    file_issue "$label" "$key" "$title" "$body" "$comment"
  done <"$file"
}

process_broken() {
  if [ "$BROKEN_VALUE" = false ]; then
    return 0
  fi
  local eligible=false e
  local events="${BROKEN_EVENTS_VALUE//,/ }"
  for e in $events; do
    if [ "$e" = "$EVENT_VALUE" ]; then
      eligible=true
    fi
  done
  if [ "$eligible" != true ]; then
    return 0
  fi
  local array key label title body comment reasons_text
  array=$(jq -cn --arg k broken --arg r "$REF_VALUE" '[$k, $r]')
  key=$(key_of "$array")
  if already_seen "$key"; then
    return 0
  fi
  mark_seen "$key"
  label="quint-scheduled-broken"
  title="Quint の定期検査が壊れている（$REF_VALUE）"
  body="$WORK_DIR/body-broken-$key"
  comment="$WORK_DIR/comment-broken-$key"
  reasons_text=""
  if [ -n "$DIR_VALUE" ] && [ -f "$DIR_VALUE/broken.json" ]; then
    reasons_text=$(jq -r '.reasons // [] | join(", ")' "$DIR_VALUE/broken.json")
  fi
  common_header "$body" "$key"
  {
    echo ""
    echo "The scheduled Quint check is broken."
    if [ -n "$reasons_text" ]; then
      echo "Reasons: $reasons_text"
    else
      echo "The check stopped before it could classify the result, with result $CHECK_RESULT_VALUE (job timed out, cancelled, or the runner was lost)."
      echo "Reason: $CHECK_RESULT_VALUE"
    fi
  } >>"$body"
  {
    echo "Quint scheduled check on $REF_VALUE"
    echo ""
    echo "SHA: $SHA_VALUE"
    echo "Ref: $REF_VALUE"
    echo "Seed: $SEED_VALUE"
    echo "Samples factor: $FACTOR_VALUE"
    echo "Run: $RUN_URL_VALUE"
    echo ""
    echo "The scheduled Quint check is broken."
    if [ -n "$reasons_text" ]; then
      echo "Reasons: $reasons_text"
    else
      echo "Reason: $CHECK_RESULT_VALUE"
    fi
  } >"$comment"
  file_issue "$label" "$key" "$title" "$body" "$comment"
}

process_findings
process_warnings
process_broken
