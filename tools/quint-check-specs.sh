#!/usr/bin/env bash
# Checks every specs/<dir>/*.qnt with the quint pinned in package-lock.json:
# typecheck, every `run` of every *_test.qnt, and every `quint run` listed in
# specs/<dir>/ci-runs.txt. Run it from the repository root. CI runs it in the
# `quint` job of .github/workflows/ci.yml. Design: docs/design/quint-in-ci.md.
#
# QUINT and QUINT_SPECS_DIR replace the quint executable and the specs
# directory; tools/tests/test_quint_check_specs.py uses them.
#
# The scheduled check (#1038) sets QUINT_SEED, and may set
# QUINT_SAMPLES_FACTOR (1-5, default 1) and QUINT_FINDINGS (a directory for
# started, findings.jsonl, warnings.jsonl and errors.jsonl). With no
# QUINT_SEED none of this runs and the output and exit code are unchanged.
set -uo pipefail
shopt -s nullglob

quint=${QUINT:-./node_modules/.bin/quint}
specs=${QUINT_SPECS_DIR:-specs}
seed=0x7

seeded=0
samples_factor=1
findings_dir=
finding_count=0
warning_count=0
error_count=0
output_seq=0
copied_name=
if [ -n "${QUINT_SEED:-}" ]; then
  seeded=1
  if [[ ! $QUINT_SEED =~ ^0x[0-9a-f]{1,16}$ ]]; then
    echo "::error::QUINT_SEED must be 0x followed by 1 to 16 lower-case hex digits, not '$QUINT_SEED'"
    exit 1
  fi
  if [ -n "${QUINT_SAMPLES_FACTOR:-}" ]; then
    if [[ ! $QUINT_SAMPLES_FACTOR =~ ^[1-5]$ ]]; then
      echo "::error::QUINT_SAMPLES_FACTOR must be 1 to 5, not '$QUINT_SAMPLES_FACTOR'"
      exit 1
    fi
    samples_factor=$QUINT_SAMPLES_FACTOR
  fi
  findings_dir=${QUINT_FINDINGS:-}
elif [ -n "${QUINT_SAMPLES_FACTOR:-}" ] || [ -n "${QUINT_FINDINGS:-}" ]; then
  echo "::error::QUINT_SAMPLES_FACTOR and QUINT_FINDINGS need QUINT_SEED; set QUINT_SEED or neither"
  exit 1
fi

# json_array <words...>: the words as one JSON array on one line.
json_array() {
  if [ $# -eq 0 ]; then
    printf '[]'
  else
    printf '%s\n' "$@" | jq -R . | jq -s -c .
  fi
}

# append_row <file> <json>: write the row to a temporary file first and append
# it whole, so a check stopped in the middle never leaves half a row.
append_row() {
  [ -n "$findings_dir" ] || return 0
  local tmp=$work/row.tmp.$$
  printf '%s\n' "$2" >"$tmp"
  cat "$tmp" >>"$findings_dir/$1"
  rm -f "$tmp"
}

# record_error <file> <message>: one row of errors.jsonl (seeded mode only).
record_error() {
  error_count=$((error_count + 1))
  [ -n "$findings_dir" ] || return 0
  append_row errors.jsonl "$(jq -n -c --arg file "$1" --arg message "$2" '{file: $file, message: $message}')"
}

# copy_output <prefix> <source>: copy a unit's output into the findings
# directory and set copied_name to the name it was copied to. The count lives
# in this shell: calling this in $(...) would run it in a child shell, the
# parent's output_seq would never grow, and every unit would reuse the first
# name, each copy overwriting the one before.
copy_output() {
  output_seq=$((output_seq + 1))
  copied_name=$1-$output_seq.out
  if [ -n "$findings_dir" ]; then
    cp "$2" "$findings_dir/$copied_name"
  fi
}

# count_flag <flag> <args...>: how often --flag appears, in both of its forms.
count_flag() {
  local flag=$1 c=0 a
  shift
  for a in "$@"; do
    case $a in
      "$flag") c=$((c + 1)) ;;
      "$flag="*) c=$((c + 1)) ;;
    esac
  done
  echo "$c"
}

if [ "${BASH_VERSINFO[0]}" -lt 4 ] || { [ "${BASH_VERSINFO[0]}" -eq 4 ] && [ "${BASH_VERSINFO[1]}" -lt 4 ]; }; then
  echo "::error::bash 4.4 or later is required, not $BASH_VERSION"
  exit 1
fi
for tool in jq node; do
  if ! command -v "$tool" >/dev/null; then
    echo "::error::$tool is required"
    exit 1
  fi
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

failed=()

# fail <file> <message>: report one problem; the caller records the failure.
fail() {
  echo "::error file=$1::$2"
  if [ "$seeded" -eq 1 ]; then
    record_error "$1" "$2"
  fi
  return 1
}

check_version() {
  local expected actual
  expected=$(jq -r '.packages["node_modules/@informalsystems/quint"].version // empty' package-lock.json)
  actual=$("$quint" --version 2>/dev/null | tail -n 1)
  [ -n "$expected" ] || fail package-lock.json "package-lock.json pins no @informalsystems/quint" || return 1
  [ "$actual" = "$expected" ] ||
    fail package-lock.json "quint ${actual:-missing} is not the $expected that package-lock.json pins; run npm ci" || return 1
  echo "quint $actual"
}

# check_test <file>: the main module is the one named after the file; every
# `run` of it must end in Test, because `quint test` without --match runs only
# those, and quint must pass as many tests as there are runs.
check_test() {
  local spec=$1 base ir out runs=() bad=() name passing test_seed test_samples test_status failed_n failed_names=() valid_names fname args_json stable_json out_name row
  base=$(basename "$spec" .qnt)
  ir=$work/$base.ir.json
  out=$work/$base.test.out
  "$quint" parse --out="$ir" "$spec" </dev/null >/dev/null || fail "$spec" "quint parse failed" || return 1
  jq -e --arg m "$base" 'any(.modules[]; .name == $m)' "$ir" >/dev/null ||
    fail "$spec" "no module is named $base, so the main module is not known" || return 1
  while IFS= read -r name; do
    runs+=("$name")
    case $name in *Test) ;; *) bad+=("$name") ;; esac
  done < <(jq -r --arg m "$base" '.modules[] | select(.name == $m) | .declarations[] | select(.qualifier == "run") | .name' "$ir")
  [ ${#runs[@]} -gt 0 ] || fail "$spec" "module $base defines no run; every test file needs at least one" || return 1
  [ ${#bad[@]} -eq 0 ] || fail "$spec" "quint test skips these runs because their names do not end in Test: ${bad[*]}" || return 1
  # With --seed, --max-samples defaults to 1, so give the default of 10000 explicitly.
  test_seed=$seed
  test_samples=10000
  if [ "$seeded" -eq 1 ]; then
    test_seed=$QUINT_SEED
    test_samples=$((10000 * samples_factor))
  fi
  "$quint" test "$spec" --main "$base" --seed "$test_seed" --max-samples "$test_samples" </dev/null 2>&1 | tee "$out"
  test_status=${PIPESTATUS[0]}
  if [ "$seeded" -eq 1 ]; then
    passing=$(sed -nE 's/^ *([0-9]+) passing.*/\1/p' "$out" | tail -n 1)
    failed_n=$(sed -nE 's/^ *([0-9]+) (failed|failing).*/\1/p' "$out" | tail -n 1)
    if [ "$test_status" -eq 0 ]; then
      if [ -n "$failed_n" ] && [ "$failed_n" -ge 1 ]; then
        fail "$spec" "quint test reported $failed_n failed test(s) but exited 0"
        return 1
      fi
      [ "$passing" = "${#runs[@]}" ] ||
        fail "$spec" "quint test passed ${passing:-0} test(s) but module $base defines ${#runs[@]} run(s)" || return 1
      return 0
    fi
    mapfile -t failed_names < <(sed -nE 's/^ *[0-9]+\) (.+) failed after .*/\1/p' "$out")
    valid_names=1
    if [ -z "$failed_n" ] || [ "$failed_n" -lt 1 ] || [ ${#failed_names[@]} -ne "$failed_n" ]; then
      valid_names=0
    else
      for fname in "${failed_names[@]}"; do
        printf '%s\n' "${runs[@]}" | grep -qxF "$fname" || valid_names=0
      done
    fi
    if [ "$valid_names" -eq 0 ]; then
      fail "$spec" "quint test failed"
      return 1
    fi
    args_json=$(json_array --main "$base" --seed "$test_seed" --max-samples "$test_samples")
    stable_json=$(json_array --main "$base")
    for fname in "${failed_names[@]}"; do
      copy_output finding "$out"
      out_name=$copied_name
      row=$(jq -n -c --arg kind test --arg list "$(dirname "$spec")/ci-runs.txt" --arg file "$spec" \
        --argjson args "$args_json" --argjson stable_args "$stable_json" --arg name "$fname" --arg output "$out_name" \
        '{kind: $kind, list: $list, line: 0, file: $file, args: $args, stable_args: $stable_args, name: $name, output: $output}')
      append_row findings.jsonl "$row"
      finding_count=$((finding_count + 1))
      echo "::error file=$spec::quint test failed: $fname"
    done
    return 1
  fi
  [ "$test_status" -eq 0 ] || fail "$spec" "quint test failed" || return 1
  passing=$(sed -nE 's/^ *([0-9]+) passing.*/\1/p' "$out" | tail -n 1)
  [ "$passing" = "${#runs[@]}" ] ||
    fail "$spec" "quint test passed ${passing:-0} test(s) but module $base defines ${#runs[@]} run(s)" || return 1
}

# value_of <flag> <args...>: the value of --flag, written as `--flag v` or `--flag=v`.
# A flag followed by another option or by nothing has no value: quint then
# uses its default, so `--invariant --max-samples 9` checks `true`.
value_of() {
  local flag=$1 i
  shift
  local args=("$@")
  for ((i = 0; i < ${#args[@]}; i++)); do
    case ${args[i]} in
      "$flag")
        local value=${args[i + 1]:-}
        [[ -n $value && $value != --* ]] || return 1
        echo "$value"
        return 0
        ;;
      "$flag"=*)
        [ -n "${args[i]#*=}" ] || return 1
        echo "${args[i]#*=}"
        return 0
        ;;
    esac
  done
  return 1
}

# values_of <flag> <args...>: the values after --flag up to the next option.
values_of() {
  local flag=$1 i on=false
  shift
  for arg in "$@"; do
    if $on; then
      case $arg in --*) on=false ;; *) echo "$arg"; continue ;; esac
    fi
    case $arg in
      "$flag") on=true ;;
      "$flag"=*) echo "${arg#*=}" ;;
    esac
  done
}

# check_outcome: whether the run in $out ended as $expect says. It reads the
# locals of check_run.
check_outcome() {
  case $expect in
    pass)
      [ "$status" -eq 0 ] || fail "$list" "line $n: quint run failed (exit $status)" || return 1
      grep -q '\[ok\] No violation found' "$out" || fail "$list" "line $n: quint run did not report [ok] No violation found" || return 1
      max=$(sed -nE 's/.*Trace length statistics: max=([0-9]+),.*/\1/p' "$out" | tail -n 1)
      [ -n "$max" ] || fail "$list" "line $n: quint run printed no trace length statistics" || return 1
      # max=1 means no trace took a step, so the invariant was checked on initial states only.
      [ "$max" -gt 1 ] || fail "$list" "line $n: no trace took a step (max trace length $max)" || return 1
      ;;
    violation)
      [ "$status" -ne 0 ] || fail "$list" "line $n: quint run found no violation, but the line expects one" || return 1
      grep -q '\[violation\]' "$out" && grep -q 'Invariant violated' "$out" ||
        fail "$list" "line $n: quint run failed without an invariant violation" || return 1
      # A violating run prints no trace length statistics; its counterexample must take a step.
      grep -q '^\[State 1\]$' "$out" || fail "$list" "line $n: the counterexample takes no step" || return 1
      ;;
  esac
}

# check_run <ci-runs.txt> <line number> <expect> <spec> <args...>
check_run() {
  local list=$1 n=$2 expect=$3 spec=$4
  shift 4
  local args=("$@") where="$list:$n" samples steps invariant out status max w count start
  local witnesses=() invariants=()
  local run_args=() new_args=() stable_args=() i a vname args_json stable_json out_name row maxrun
  for flag in --seed --max-samples --max-steps; do
    value_of "$flag" "${args[@]}" >/dev/null || fail "$list" "line $n: $flag is required" || return 1
  done
  if value_of --verbosity "${args[@]}" >/dev/null; then
    fail "$list" "line $n: do not set --verbosity; the check runs quint with --verbosity=2" || return 1
  fi
  samples=$(value_of --max-samples "${args[@]}")
  steps=$(value_of --max-steps "${args[@]}")
  [[ $samples =~ ^[0-9]+$ ]] && [ "$samples" -ge 2 ] ||
    fail "$list" "line $n: --max-samples must be 2 or more, not '$samples'" || return 1
  [[ $steps =~ ^[0-9]+$ ]] && [ "$steps" -ge 1 ] ||
    fail "$list" "line $n: --max-steps must be 1 or more, not '$steps'" || return 1
  invariant=$(value_of --invariant "${args[@]}" || true)
  mapfile -t invariants < <(values_of --invariants "${args[@]}")
  # --invariant defaults to `true`, which checks nothing.
  [ -n "$invariant" ] || [ ${#invariants[@]} -gt 0 ] ||
    fail "$list" "line $n: --invariant or --invariants is required" || return 1
  for w in "$invariant" "${invariants[@]}"; do
    [ "$w" != true ] || fail "$list" "line $n: the invariant 'true' checks nothing" || return 1
  done
  mapfile -t witnesses < <(values_of --witnesses "${args[@]}")

  if [ "$seeded" -eq 1 ]; then
    for flag in --seed --max-samples; do
      if [ "$(count_flag "$flag" "${args[@]}")" -gt 1 ]; then
        fail "$list" "line $n: $flag is given more than once"
        return 1
      fi
    done
    for ((i = 0; i < ${#args[@]}; i++)); do
      a=${args[i]}
      case $a in
        --seed)
          new_args+=("$a" "$QUINT_SEED")
          i=$((i + 1))
          ;;
        --seed=*)
          new_args+=("--seed=$QUINT_SEED")
          ;;
        --max-samples)
          new_args+=("$a" "$((${args[i + 1]} * samples_factor))")
          i=$((i + 1))
          ;;
        --max-samples=*)
          new_args+=("--max-samples=$((${a#*=} * samples_factor))")
          ;;
        *)
          new_args+=("$a")
          stable_args+=("$a")
          ;;
      esac
    done
    run_args=("${new_args[@]}")
  else
    run_args=("${args[@]}")
  fi

  out=$work/run.out
  start=$SECONDS
  "$quint" run "$spec" "${run_args[@]}" --verbosity=2 >"$out" 2>&1 </dev/null
  status=$?
  echo "$where: $expect, exit $status, $((SECONDS - start))s: quint run $(basename "$spec") ${run_args[*]}"
  # The full output (every trace with --verbosity=2) is too long for the log.
  grep -oE '\[ok\] No violation found.*|\[violation\].*|Trace length statistics:.*|.* was witnessed in .*|Use --seed=.*|error: .*' "$out"

  if [ "$seeded" -eq 1 ]; then
    args_json=$(json_array "${run_args[@]}")
    stable_json=$(json_array "${stable_args[@]}")
    if grep -q '\[violation\]' "$out" && grep -q 'Invariant violated' "$out"; then
      maxrun=violation
    elif [ "$status" -eq 0 ] && grep -q '\[ok\] No violation found' "$out"; then
      maxrun=ok
    else
      maxrun=other
    fi
    if [ "$expect" = pass ] && [ "$maxrun" = violation ] && [ "$status" -ne 0 ]; then
      vname=$(sed -nE 's/.*❌[[:space:]]+([^[:space:]]+).*/\1/p' "$out" | tail -n 1)
      copy_output finding "$out"
      out_name=$copied_name
      if [ -n "$vname" ]; then
        row=$(jq -n -c --arg kind invariant --arg list "$list" --argjson line "$n" --arg file "$spec" \
          --argjson args "$args_json" --argjson stable_args "$stable_json" --arg name "$vname" --arg output "$out_name" \
          '{kind: $kind, list: $list, line: $line, file: $file, args: $args, stable_args: $stable_args, name: $name, output: $output}')
      else
        row=$(jq -n -c --arg kind invariant --arg list "$list" --argjson line "$n" --arg file "$spec" \
          --argjson args "$args_json" --argjson stable_args "$stable_json" --arg output "$out_name" \
          '{kind: $kind, list: $list, line: $line, file: $file, args: $args, stable_args: $stable_args, name: null, output: $output}')
      fi
      append_row findings.jsonl "$row"
      finding_count=$((finding_count + 1))
      echo "::error file=$spec::line $n: quint run found an invariant violation"
      return 1
    fi
    if [ "$maxrun" = ok ]; then
      if [ "$expect" = violation ]; then
        copy_output warning "$out"
        out_name=$copied_name
        row=$(jq -n -c --arg kind control --arg list "$list" --argjson line "$n" --arg file "$spec" \
          --argjson args "$args_json" --argjson stable_args "$stable_json" --arg reason no-violation --arg output "$out_name" \
          '{kind: $kind, list: $list, line: $line, file: $file, args: $args, stable_args: $stable_args, name: null, reason: $reason, count: null, output: $output}')
        append_row warnings.jsonl "$row"
        warning_count=$((warning_count + 1))
        echo "::warning file=$spec::line $n: the negative control found no violation"
        return 0
      fi
      max=$(sed -nE 's/.*Trace length statistics: max=([0-9]+),.*/\1/p' "$out" | tail -n 1)
      if [ -z "$max" ]; then
        fail "$list" "line $n: quint run printed no trace length statistics"
        return 1
      fi
      if [ "$max" -le 1 ]; then
        fail "$list" "line $n: no trace took a step (max trace length $max)"
        return 1
      fi
    fi
    if [ "$expect" = violation ] && [ "$maxrun" = violation ] && [ "$status" -ne 0 ]; then
      if grep -q '^\[State 1\]$' "$out"; then
        : # the counterexample takes a step: the line is fine, witnesses below
      else
        copy_output warning "$out"
        out_name=$copied_name
        row=$(jq -n -c --arg kind control --arg list "$list" --argjson line "$n" --arg file "$spec" \
          --argjson args "$args_json" --argjson stable_args "$stable_json" --arg reason initial-state-only --arg output "$out_name" \
          '{kind: $kind, list: $list, line: $line, file: $file, args: $args, stable_args: $stable_args, name: null, reason: $reason, count: null, output: $output}')
        append_row warnings.jsonl "$row"
        warning_count=$((warning_count + 1))
        echo "::warning file=$spec::line $n: the counterexample takes no step (initial state only)"
        return 0
      fi
    fi
    if [ "$maxrun" != ok ] && ! { [ "$expect" = violation ] && [ "$maxrun" = violation ] && [ "$status" -ne 0 ]; }; then
      if [ "$status" -ne 0 ] && [ "$expect" = violation ]; then
        fail "$list" "line $n: quint run failed without an invariant violation"
      elif [ "$status" -ne 0 ]; then
        fail "$list" "line $n: quint run failed (exit $status)"
      else
        fail "$list" "line $n: quint run did not report [ok] No violation found"
      fi
      return 1
    fi
    for w in "${witnesses[@]}"; do
      count=$(awk -v prefix="$w was witnessed in " 'index($0, prefix) == 1 { rest = substr($0, length(prefix) + 1); sub(/ .*/, "", rest); n = rest } END { print n }' "$out")
      [[ $count =~ ^[0-9]+$ ]] || count=
      if [ -z "$count" ] || [ "$count" -lt 1 ]; then
        copy_output warning "$out"
        out_name=$copied_name
        row=$(jq -n -c --arg kind witness --arg list "$list" --argjson line "$n" --arg file "$spec" \
          --argjson args "$args_json" --argjson stable_args "$stable_json" --arg name "$w" --argjson count "${count:-0}" --arg output "$out_name" \
          '{kind: $kind, list: $list, line: $line, file: $file, args: $args, stable_args: $stable_args, name: $name, reason: null, count: $count, output: $output}')
        append_row warnings.jsonl "$row"
        warning_count=$((warning_count + 1))
        echo "::warning file=$spec::line $n: witness $w was seen in ${count:-no} trace(s); see the comment at the top of ci-runs.txt"
      fi
    done
    return 0
  fi
  if ! check_outcome; then
    tail -n 40 "$out"
    return 1
  fi
  for w in "${witnesses[@]}"; do
    # A witness can be an expression such as not(wA), so match it as text, not as a pattern.
    count=$(awk -v prefix="$w was witnessed in " 'index($0, prefix) == 1 { rest = substr($0, length(prefix) + 1); sub(/ .*/, "", rest); n = rest } END { print n }' "$out")
    [[ $count =~ ^[0-9]+$ ]] || count=
    [ -n "$count" ] && [ "$count" -ge 1 ] ||
      fail "$list" "line $n: witness $w was seen in ${count:-no} trace(s); see the comment at the top of ci-runs.txt" || return 1
  done
}

# check_runs <dir>: every line of <dir>/ci-runs.txt, and every spec that is not
# a test file must be the subject of a line.
# shellcheck disable=SC2094 # fail writes to stdout, not to the list it reads.
check_runs() {
  local dir=$1 list=$1/ci-runs.txt n=0 line words spec ok=true covered=() s
  [ -f "$list" ] || fail "$dir" "$list is missing; list the quint runs of the specs in $dir" || return 1
  set -f
  while IFS= read -r line || [ -n "$line" ]; do
    n=$((n + 1))
    case $line in '' | '#'*) continue ;; esac
    read -r -a words <<<"$line"
    [ ${#words[@]} -ge 2 ] || { fail "$list" "line $n: expected '<pass|violation> <file> <args>'"; ok=false; continue; }
    case ${words[0]} in pass | violation) ;; *) fail "$list" "line $n: the first word must be pass or violation"; ok=false; continue ;; esac
    if [[ ! ${words[1]} =~ ^[A-Za-z0-9_.-]+\.qnt$ ]] || [ ! -f "$dir/${words[1]}" ]; then
      fail "$list" "line $n: ${words[1]} is not a .qnt file of $dir"
      ok=false
      continue
    fi
    covered+=("${words[1]}")
    check_run "$list" "$n" "${words[0]}" "$dir/${words[1]}" "${words[@]:2}" || ok=false
  done <"$list"
  set +f
  for spec in "$dir"/*.qnt; do
    case $spec in *_test.qnt) continue ;; esac
    s=$(basename "$spec")
    printf '%s\n' "${covered[@]}" | grep -qxF "$s" ||
      { fail "$spec" "$list runs no quint run of $s"; ok=false; }
  done
  $ok
}

check_dir() {
  local dir=${1%/} spec tests=() ok=true
  for spec in "$dir"/*.qnt; do
    echo "quint typecheck $spec"
    "$quint" typecheck "$spec" </dev/null || { fail "$spec" "quint typecheck failed"; ok=false; }
  done
  tests=("$dir"/*_test.qnt)
  if [ ${#tests[@]} -eq 0 ]; then
    fail "$dir" "$dir has no *_test.qnt"
    ok=false
  fi
  for spec in "${tests[@]}"; do
    check_test "$spec" || ok=false
  done
  check_runs "$dir" || ok=false
  $ok
}

if [ "$seeded" -eq 1 ] && [ -n "$findings_dir" ]; then
  mkdir -p "$findings_dir"
  started_tmp=$(mktemp)
  printf 'format=1\nseed=%s\nfactor=%s\n' "$QUINT_SEED" "$samples_factor" >"$started_tmp"
  mv "$started_tmp" "$findings_dir/started"
fi

check_version || exit 1

# Only specs/<dir>/<file>.qnt is checked, so a spec anywhere else would be left out.
# The globs below skip names that start with a dot, so such a spec fails here too.
misplaced=0
while IFS= read -r -d '' spec; do
  if [[ ! $spec =~ ^$specs/[^/.][^/]*/[^/.][^/]*\.qnt$ ]]; then
    echo "::error file=$spec::a spec must be at $specs/<dir>/<file>.qnt, with no name that starts with a dot, to be checked"
    if [ "$seeded" -eq 1 ]; then
      record_error "$spec" "a spec must be at $specs/<dir>/<file>.qnt, with no name that starts with a dot, to be checked"
    fi
    misplaced=1
  fi
done < <(find "$specs" -name '*.qnt' -type f -print0 2>/dev/null)
[ "$misplaced" -eq 0 ] || failed+=("$specs")

dirs=()
for dir in "$specs"/*/; do
  qnts=("$dir"*.qnt)
  [ ${#qnts[@]} -gt 0 ] && dirs+=("${dir%/}")
done
if [ ${#dirs[@]} -eq 0 ]; then
  echo "::error::No Quint spec matched $specs/*/*.qnt"
  if [ "$seeded" -eq 1 ]; then
    record_error "$specs" "No Quint spec matched $specs/*/*.qnt"
  fi
  exit 1
fi

for dir in "${dirs[@]}"; do
  echo "::group::$dir"
  start=$SECONDS
  check_dir "$dir" || failed+=("$dir")
  echo "$dir: $((SECONDS - start))s"
  echo '::endgroup::'
done

if [ "$seeded" -eq 1 ]; then
  if [ ${#failed[@]} -gt 0 ] || [ "$finding_count" -gt 0 ] || [ "$error_count" -gt 0 ]; then
    for dir in "${failed[@]}"; do
      echo "::error file=$dir::quint check failed (see the group for $dir above)"
    done
    exit 1
  fi
  echo "Every Quint spec passed."
  exit 0
fi
if [ ${#failed[@]} -gt 0 ]; then
  for dir in "${failed[@]}"; do
    echo "::error file=$dir::quint check failed (see the group for $dir above)"
  done
  exit 1
fi
echo "Every Quint spec passed."
