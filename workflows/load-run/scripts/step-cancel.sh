# Exit handler, first: if the run started but didn't finish (Stop, a failure elsewhere), cancel its SSM command and
# make sure nothing it started is left on the instance.
source /steps/lib.sh

init_state
start_utc=$(state_get startUtc)
end_utc=$(state_get endUtc)
command_id=$(state_get commandId)
instance_id=$(state_get instanceId)
if [[ -z "$start_utc" ]]; then
  say "no run was started; nothing to cancel"
  exit 0
fi
if [[ -n "$end_utc" ]]; then
  say "the run ended at ${end_utc}; nothing to cancel"
  exit 0
fi

# Started, not ended. The command id may be missing if Stop hit between send-command and saving its id.
if [[ -n "$command_id" ]]; then
  status=$(aws ssm get-command-invocation --command-id "$command_id" --instance-id "$instance_id" \
    --query Status --output text 2>/dev/null || echo "Unknown")
  case "$status" in
    Pending|InProgress|Delayed)
      say "cancelling SSM command ${command_id} (status ${status})"
      aws ssm cancel-command --command-id "$command_id" --instance-ids "$instance_id"
      ;;
    *)
      say "SSM command ${command_id} is ${status}"
      ;;
  esac
else
  say "the run started but its command id was never saved; killing by process name only"
fi

# cancel-command may end only the outer shell: end everything the run started, SIGTERM first, then SIGKILL.
kill_script="pkill -u ec2-user -f '${KILL_PATTERN}' || true
sleep 10
if pgrep -u ec2-user -f '${KILL_PATTERN}' >/dev/null; then
  pkill -KILL -u ec2-user -f '${KILL_PATTERN}' || true
  sleep 2
fi
pgrep -u ec2-user -fl '${KILL_PATTERN}' || echo 'nothing left'"
kill_id=$(send_script "$instance_id" "$kill_script" 120 "load-run ${WORKFLOW_NAME}: stop leftovers")
kill_status=$(wait_command "$kill_id" "$instance_id" 3)
say "leftover check (${kill_status}): $(cat /tmp/command-output)"
