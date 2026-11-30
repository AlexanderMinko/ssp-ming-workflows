# Shared by the step scripts. Sourced, never run.
set -euo pipefail

readonly REGION="eu-central-1"
readonly INSTANCE_NAME="eks-dev-load-generator"
readonly REPO_URL="https://github.com/AlexanderMinko/ssp-ming-publishers.git"
readonly ALB_PREFIX="k8s-edge-shared"
readonly URL_PATTERN='^https?://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._/-]*)?$'
readonly NUMBER_PATTERN='^(0|[1-9][0-9]*)$'  # no leading zeros: bash arithmetic reads 07200 as octal
readonly REF_PATTERN='^[A-Za-z0-9._][A-Za-z0-9._/-]*$'
readonly PROCESS_PATTERN='gatling|sbt-launch'                        # a run is going (preflight)
readonly KILL_PATTERN='gatling|sbt-launch|remote-run.sh|scripts/run.sh'   # everything a run starts (cancel)
export AWS_REGION="$REGION"

say() {
  echo "load-run: $*"
}

die() {
  echo "load-run: ERROR: $*" >&2
  exit 1
}

now_utc() {
  date -u +%Y-%m-%dT%H:%M:%SZ
}

# The form: rps, rampSeconds and steadySeconds required; rpsMin and rpsMax both or neither; the rest optional.
validate_form() {
  local name
  local value
  for name in RPS RAMP_SECONDS STEADY_SECONDS; do
    value="${!name:-}"
    if [[ -z "$value" ]]; then
      die "$name is required"
    fi
  done
  for name in RPS RAMP_SECONDS STEADY_SECONDS RPS_MIN RPS_MAX BLOCK_SECONDS SEED; do
    value="${!name:-}"
    if [[ -n "$value" && ! "$value" =~ $NUMBER_PATTERN ]]; then
      die "$name '$value' is not a whole number without leading zeros"
    fi
  done
  if [[ -n "${RPS_MIN:-}" && -z "${RPS_MAX:-}" ]] || [[ -z "${RPS_MIN:-}" && -n "${RPS_MAX:-}" ]]; then
    die "rpsMin and rpsMax come together: give both or neither"
  fi
  if [[ -n "${BASE_URL:-}" && ! "${BASE_URL}" =~ $URL_PATTERN ]]; then
    die "baseUrl '${BASE_URL}' is not a plain http(s) URL"
  fi
  if [[ ! "${GIT_REF:-}" =~ $REF_PATTERN ]]; then
    die "gitRef '${GIT_REF:-}' is not a branch or tag name"
  fi
}

# The same window rule as collect.sh: start down and end up to whole minutes, at least 60 s.
pad_window() {  # start UTC, end UTC → "start end"
  jq -nr --arg start "$1" --arg end "$2" '
    (($start | fromdateiso8601) / 60 | floor * 60) as $from
    | (($end | fromdateiso8601) / 60 | ceil * 60) as $to
    | (if $to - $from < 60 then $from + 60 else $to end) as $to
    | "\($from | todateiso8601) \($to | todateiso8601)"'
}

init_state() {
  BUCKET="eks-dev-load-reports-$(aws sts get-caller-identity --query Account --output text)"
  STATE_KEY="reports/load-run-state/${WORKFLOW_NAME}.env"
  STATE_FILE="/tmp/load-run-state.env"
}

state_load() {
  if ! aws s3 cp "s3://${BUCKET}/${STATE_KEY}" "$STATE_FILE" --only-show-errors >/dev/null 2>&1; then
    : > "$STATE_FILE"
  fi
}

state_get() {  # key → value, empty when unset
  state_load
  sed -n "s/^$1=//p" "$STATE_FILE" | tail -n 1
}

state_drop() {  # keys... — removes them (a retried run must not inherit the last attempt's values)
  local key
  state_load
  for key in "$@"; do
    grep -v "^${key}=" "$STATE_FILE" > "${STATE_FILE}.new" || true
    mv "${STATE_FILE}.new" "$STATE_FILE"
  done
  aws s3 cp "$STATE_FILE" "s3://${BUCKET}/${STATE_KEY}" --only-show-errors
}

state_put() {  # key, value
  state_load
  grep -v "^$1=" "$STATE_FILE" > "${STATE_FILE}.new" || true
  printf '%s=%s\n' "$1" "$2" >> "${STATE_FILE}.new"
  mv "${STATE_FILE}.new" "$STATE_FILE"
  aws s3 cp "$STATE_FILE" "s3://${BUCKET}/${STATE_KEY}" --only-show-errors
}

find_instance() {  # → the one running instance tagged Name=INSTANCE_NAME
  local ids
  ids=$(aws ec2 describe-instances \
    --filters "Name=tag:Name,Values=${INSTANCE_NAME}" "Name=instance-state-name,Values=running" \
    --query 'Reservations[].Instances[].InstanceId' --output text)
  set -- $ids
  if [[ $# -eq 0 ]]; then
    die "no running instance tagged Name=${INSTANCE_NAME}. Create or start it: terraform apply in ssp-ming-exchange-terraform/load/"
  fi
  if [[ $# -gt 1 ]]; then
    die "more than one running instance tagged Name=${INSTANCE_NAME}: $*"
  fi
  echo "$1"
}

send_script() {  # instance id, script text, execution timeout (s), comment → command id
  local parameters
  parameters=$(jq -n --arg script "$2" --arg timeout "$3" '{commands: [$script], executionTimeout: [$timeout]}')
  aws ssm send-command --instance-ids "$1" --document-name AWS-RunShellScript \
    --comment "$4" --parameters "$parameters" --query Command.CommandId --output text
}

wait_command() {  # command id, instance id, poll interval (s) → final status; stdout in /tmp/command-output
  local status
  local failed_calls=0
  while true; do
    if ! status=$(aws ssm get-command-invocation --command-id "$1" --instance-id "$2" \
      --query Status --output text 2>/tmp/command-error); then
      failed_calls=$(( failed_calls + 1 ))
      if [[ $failed_calls -ge 20 ]]; then
        die "get-command-invocation failed 20 times in a row: $(cat /tmp/command-error)"
      fi
      status="Pending"  # right after send-command the invocation may not exist yet
    else
      failed_calls=0
    fi
    case "$status" in
      Success|Failed|Cancelled|TimedOut|Undeliverable|Terminated)
        break
        ;;
    esac
    sleep "$3"
  done
  aws ssm get-command-invocation --command-id "$1" --instance-id "$2" \
    --query StandardOutputContent --output text > /tmp/command-output 2>/dev/null || : > /tmp/command-output
  echo "$status"
}
