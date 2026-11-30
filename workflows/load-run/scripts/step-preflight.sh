# Preflight: the form, the AWS identity, the instance, a manual run already going, the base URL.
source /steps/lib.sh

validate_form
say "AWS identity: $(aws sts get-caller-identity --query Arn --output text)"

instance_id=$(find_instance)
ping_status=$(aws ssm describe-instance-information --filters "Key=InstanceIds,Values=${instance_id}" \
  --query 'InstanceInformationList[0].PingStatus' --output text)
if [[ "$ping_status" != "Online" ]]; then
  die "SSM sees ${instance_id} as '${ping_status}', not Online. Is its SSM Agent running?"
fi
say "load generator ${instance_id} is Online"

# The cluster-side mutex can't see a manual run in tmux on the instance: look for one.
command_id=$(send_script "$instance_id" "pgrep -u ec2-user -fl '${PROCESS_PATTERN}' || true" 60 "load-run preflight: busy check")
status=$(wait_command "$command_id" "$instance_id" 3)
if [[ "$status" != "Success" ]]; then
  die "the busy check on ${instance_id} ended with ${status}"
fi
if grep -q '[^[:space:]]' /tmp/command-output; then
  die "a Gatling or sbt process already runs on ${instance_id} (a manual run?): $(head -n 3 /tmp/command-output | tr '\n' ' ')"
fi

base_url="${BASE_URL:-}"
if [[ -z "$base_url" ]]; then
  dns_name=$(aws elbv2 describe-load-balancers \
    --query "LoadBalancers[?starts_with(LoadBalancerName, '${ALB_PREFIX}')].DNSName | [0]" --output text)
  if [[ -z "$dns_name" || "$dns_name" == "None" ]]; then
    die "baseUrl is empty and no ALB named ${ALB_PREFIX}* exists. Is the cluster up?"
  fi
  base_url="http://${dns_name}"
fi
say "base URL: ${base_url}"

init_state
state_put instanceId "$instance_id"
state_put baseUrl "$base_url"
state_put gitRef "$GIT_REF"
