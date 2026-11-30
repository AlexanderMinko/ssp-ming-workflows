# Run: scripts/remote-run.sh on the instance through SSM, as ec2-user, in the workflow's own clone.
source /steps/lib.sh

validate_form  # cheap, and these values are about to reach a shell on the instance
init_state
instance_id=$(state_get instanceId)
base_url=$(state_get baseUrl)
if [[ -z "$instance_id" || ! "$base_url" =~ $URL_PATTERN ]]; then
  die "preflight left no instance id or base URL in the state file"
fi

run_timeout=$(( RAMP_SECONDS + STEADY_SECONDS + 900 ))   # remote-run.sh's timeout: load always ends
execution_timeout=$(( RAMP_SECONDS + STEADY_SECONDS + 1800 ))   # SSM's limit, above remote-run.sh's

run_args="'${base_url}' ${RPS} ${RAMP_SECONDS} ${STEADY_SECONDS}"
if [[ -n "${RPS_MIN:-}" ]]; then
  run_args="${run_args} ${RPS_MIN} ${RPS_MAX}"
fi
optional_env=""
if [[ -n "${BLOCK_SECONDS:-}" ]]; then
  optional_env="${optional_env}export BLOCK_SECONDS=${BLOCK_SECONDS}"$'\n'
fi
if [[ -n "${SEED:-}" ]]; then
  optional_env="${optional_env}export SEED=${SEED}"$'\n'
fi

# Every value below passed validate_form or comes from the state file and was checked above.
remote_script=$(cat <<EOF
sudo -iu ec2-user bash <<'AS_EC2_USER'
set -euo pipefail
clone="\$HOME/load-run/ssp-ming-publishers"
if [ ! -d "\$clone/.git" ]; then
  git clone --quiet ${REPO_URL} "\$clone"
fi
cd "\$clone"
git fetch --quiet origin '${GIT_REF}'
git reset --quiet --hard FETCH_HEAD
export RUN_TIMEOUT_SECONDS=${run_timeout}
export RUN_LOG="\$HOME/load-run/logs/${WORKFLOW_NAME}.log"
${optional_env}scripts/remote-run.sh ${run_args}
AS_EC2_USER
EOF
)

state_drop commandId endUtc runFolder   # Argo's Retry reuses the workflow name, so the state file too
state_put startUtc "$(now_utc)"
command_id=$(send_script "$instance_id" "$remote_script" "$execution_timeout" "load-run ${WORKFLOW_NAME}")
state_put commandId "$command_id"
say "started SSM command ${command_id} on ${instance_id}; the full log is ~ec2-user/load-run/logs/${WORKFLOW_NAME}.log there"

status=$(wait_command "$command_id" "$instance_id" 30)
state_put endUtc "$(now_utc)"

run_folder=$(sed -n 's/^REMOTE_RUN_FOLDER=//p' /tmp/command-output | tail -n 1)
run_exit=$(sed -n 's/^REMOTE_RUN_EXIT=//p' /tmp/command-output | tail -n 1)
state_put runFolder "$run_folder"
say "SSM status ${status}, remote-run.sh exit ${run_exit:-unknown}, report folder '${run_folder}'"
tail -n 20 /tmp/command-output

if [[ "$status" != "Success" || "${run_exit:-1}" != "0" ]]; then
  die "the run did not succeed; the exit handler still collects its window"
fi
