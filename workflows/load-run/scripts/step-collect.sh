# Exit handler, second: the ALB's and the cluster's view of the run's window into the reports bucket.
source /steps/lib.sh

init_state
start_utc=$(state_get startUtc)
if [[ -z "$start_utc" ]]; then
  say "the run never started (workflow status ${WORKFLOW_STATUS}); nothing to collect"
  exit 0
fi
end_utc=$(state_get endUtc)
if [[ -z "$end_utc" ]]; then
  end_utc=$(now_utc)  # stopped mid-run: the window ends now
fi
run_folder=$(state_get runFolder)
git_ref=$(state_get gitRef)

git clone --quiet "$REPO_URL" /tmp/publishers
cd /tmp/publishers
git fetch --quiet origin "${git_ref:-main}"
git checkout --quiet FETCH_HEAD

out_dir=/tmp/analysis
mkdir -p "$out_dir"
profile_file=""
if [[ -n "$run_folder" ]]; then
  if aws s3 cp "s3://${BUCKET}/reports/${run_folder}/profile.txt" /tmp/profile.txt --only-show-errors; then
    profile_file=/tmp/profile.txt
  fi
fi

collect_failed=0
read -r alb_start alb_end <<< "$(pad_window "$start_utc" "$end_utc")"
if ! scripts/alb-metrics.sh "$alb_start" "$alb_end" > "${out_dir}/alb.txt" 2>&1; then
  say "alb-metrics.sh failed; its output is in alb.txt"
  collect_failed=1
fi
if ! RUN_FOLDER="$run_folder" PROFILE_FILE="$profile_file" scripts/collect.sh "$start_utc" "$end_utc" "$out_dir"; then
  say "collect.sh failed; uploading what exists"
  collect_failed=1
fi

prefix="${run_folder:-no-report-${WORKFLOW_NAME}}"
aws s3 cp --recursive "$out_dir" "s3://${BUCKET}/reports/${prefix}/analysis/" --only-show-errors
say "analysis: s3://${BUCKET}/reports/${prefix}/analysis/ (window ${start_utc} → ${end_utc}, workflow status ${WORKFLOW_STATUS})"
exit "$collect_failed"
