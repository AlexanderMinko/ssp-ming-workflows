#!/usr/bin/env bash
# Local checks for this repo. Read-only. Run before every commit: scripts/check.sh
#
# Prints PASS / FAIL / SKIP per check, then failures=<n>, and exits <n>.
#   - every workflows/*/scripts/*.sh parses (bash -n), and passes shellcheck when it is installed
#   - load-run's validate_form accepts good forms and rejects the bad ones from the load-run review
#   - `helm template .` renders one ConfigMap <folder>-scripts per scripts/ folder, byte for byte, and every
#     workflow.yaml unchanged (Argo's {{ }} intact); volumes name rendered ConfigMaps; no {{ in command, args or source
#   - the helm repo's Argo CD apps deploy this repo (skipped when ../ssp-ming-exchange-helm isn't there)
# Runs under macOS bash 3.2. YAML is read with Ruby's built-in YAML (PyYAML isn't installed on the laptop).
set -uo pipefail

repo_root=$(cd "$(dirname "$0")/.." && pwd)
cd "$repo_root"

failures=0

pass() {
  echo "PASS $1"
}

fail() {
  echo "FAIL $1${2:+: $2}"
  failures=$((failures + 1))
}

check() {  # name, command... → PASS if the command exits 0
  local name="$1"
  shift
  if "$@"; then
    pass "$name"
  else
    fail "$name"
  fi
}

# A Ruby block prints one PASS/FAIL line per check. Count its FAIL lines, and count a crash (or a missing ruby) as
# a failure too: otherwise a crash would skip every check after it and still end with failures=0.
count_ruby_results() {  # name, ruby's exit status, ruby's output
  local name="$1"
  local ruby_status="$2"
  local results="$3"
  local result_failures
  if [[ -n "$results" ]]; then
    echo "$results"
  fi
  result_failures=$(echo "$results" | grep -c '^FAIL' || true)
  failures=$((failures + result_failures))
  if [[ "$ruby_status" -ne 0 ]]; then
    fail "$name ran" "ruby exited $ruby_status (its error is above)"
  fi
}

shopt -s nullglob

# --- scripts parse --------------------------------------------------------------------------------------------------

script_files=(workflows/*/scripts/*.sh)
if [[ ${#script_files[@]} -eq 0 ]]; then
  fail "scripts exist" "no workflows/*/scripts/*.sh"
fi
for script_file in ${script_files[@]+"${script_files[@]}"}; do
  check "bash -n $script_file" bash -n "$script_file"
done

if command -v shellcheck >/dev/null 2>&1; then
  for script_file in ${script_files[@]+"${script_files[@]}"}; do
    check "shellcheck $script_file" shellcheck -x "$script_file"
  done
else
  echo "SKIP shellcheck (not installed)"
fi

# --- load-run validate_form -----------------------------------------------------------------------------------------

lib_file=workflows/load-run/scripts/lib.sh

run_validate_form() {  # VAR=value... → validate_form's exit code; stderr kept in $validate_output
  validate_output=$(env -i PATH="$PATH" "$@" bash -c 'source "$0" && validate_form' "$lib_file" 2>&1)
}

accepts() {
  local name="$1"
  shift
  if [[ ! -f "$lib_file" ]]; then
    fail "validate_form accepts $name" "$lib_file missing"
  elif run_validate_form "$@"; then
    pass "validate_form accepts $name"
  else
    fail "validate_form accepts $name" "$validate_output"
  fi
}

rejects() {  # passes only when validate_form itself refused (its "load-run: ERROR" line), not on any other error
  local name="$1"
  shift
  if [[ ! -f "$lib_file" ]]; then
    fail "validate_form rejects $name" "$lib_file missing"
  elif run_validate_form "$@"; then
    fail "validate_form rejects $name" "accepted"
  elif [[ "$validate_output" == *"load-run: ERROR"* ]]; then
    pass "validate_form rejects $name"
  else
    fail "validate_form rejects $name" "failed without validate_form's message: $validate_output"
  fi
}

required=(RPS=5 RAMP_SECONDS=10 STEADY_SECONDS=30 GIT_REF=main)
accepts "the minimal form" "${required[@]}"
accepts "the full form" BASE_URL=http://k8s-edge-shared-1.eu-central-1.elb.amazonaws.com RPS=500 RAMP_SECONDS=180 \
  STEADY_SECONDS=600 RPS_MIN=450 RPS_MAX=550 BLOCK_SECONDS=30 SEED=7 GIT_REF=feature/x
accepts "rampSeconds 0" RPS=5 RAMP_SECONDS=0 STEADY_SECONDS=30 GIT_REF=main
rejects "a URL with a shell command" "${required[@]}" 'BASE_URL=http://x;reboot'
rejects "rpsMin without rpsMax" "${required[@]}" RPS_MIN=450
rejects "a leading zero" RPS=5 RAMP_SECONDS=10 STEADY_SECONDS=07200 GIT_REF=main
rejects "a word for a number" RPS=five RAMP_SECONDS=10 STEADY_SECONDS=30 GIT_REF=main
rejects "a ref with a shell command" RPS=5 RAMP_SECONDS=10 STEADY_SECONDS=30 'GIT_REF=main;id'
rejects "a ref that is a git option" RPS=5 RAMP_SECONDS=10 STEADY_SECONDS=30 GIT_REF=--upload-pack=x
rejects "a missing rps" RAMP_SECONDS=10 STEADY_SECONDS=30 GIT_REF=main

# --- the chart renders what Argo CD will apply ----------------------------------------------------------------------

render_dir=$(mktemp -d)
trap 'rm -rf "$render_dir"' EXIT
render_file="$render_dir/render.yaml"

if helm template ssp-ming-workflows . -n argo >"$render_file" 2>"$render_dir/helm.err"; then
  pass "renders"
  # One Ruby program reads the render once and prints a PASS/FAIL line per check.
  render_results=$(ruby -ryaml -e '
    def report(name, ok, detail = nil)
      puts(ok ? "PASS #{name}" : "FAIL #{name}#{detail ? ": #{detail}" : ""}")
    end

    render_text = File.binread(ARGV[0]).force_encoding("UTF-8")
    documents = YAML.load_stream(render_text).compact
    configmaps = documents.select { |doc| doc["kind"] == "ConfigMap" }
    templates = documents.select { |doc| doc["kind"] == "WorkflowTemplate" }
    configmap_names = configmaps.map { |doc| doc.dig("metadata", "name") }

    Dir.glob("workflows/*/").sort.each do |folder|
      workflow = File.basename(folder)
      script_paths = Dir.glob("#{folder}scripts/*.sh").sort
      unless script_paths.empty?
        name = "#{workflow}-scripts"
        configmap = configmaps.find { |doc| doc.dig("metadata", "name") == name }
        expected = script_paths.map { |path| [File.basename(path), File.binread(path)] }.to_h
        actual = (configmap && configmap["data"] || {}).map { |key, value| [key, value.b] }.to_h
        report("ConfigMap #{name} with the files as keys, byte for byte",
               configmap && actual == expected,
               configmap ? "keys #{actual.keys.sort.join(" ")}" : "not rendered")
        report("part-of label on ConfigMap #{name}",
               configmap && configmap.dig("metadata", "labels", "app.kubernetes.io/part-of") == "ssp-ming-workflows")
      end

      workflow_file = "#{folder}workflow.yaml"
      next unless File.file?(workflow_file)
      source = YAML.safe_load(File.binread(workflow_file).force_encoding("UTF-8"))
      source_name = source.dig("metadata", "name")
      rendered = templates.find { |doc| doc.dig("metadata", "name") == source_name }
      report("WorkflowTemplate #{source_name} rendered unchanged", rendered == source,
             rendered ? "differs from #{workflow_file}" : "not rendered")
    end

    report("Argo expressions survive", render_text.include?("{{workflow.parameters.rps}}"))

    report("WorkflowTemplates rendered", !templates.empty?)
    templates.each do |template|
      template_name = template.dig("metadata", "name")
      volume_maps = (template.dig("spec", "volumes") || []).map { |volume| volume.dig("configMap", "name") }.compact
      missing = volume_maps - configmap_names
      report("#{template_name}: volumes point at rendered ConfigMaps", missing.empty?, "not rendered: #{missing.join(" ")}")

      templated = []
      (template.dig("spec", "templates") || []).each do |step|
        %w[container script].each do |kind|
          body = step[kind] or next
          %w[command args source].each do |field|
            value = body[field] or next
            if Array(value).any? { |part| part.to_s.include?("{{") }
              templated << "#{step["name"]}.#{kind}.#{field}"
            end
          end
        end
      end
      report("#{template_name}: no {{ in command, args or source", templated.empty?, templated.join(" "))
    end
  ' "$render_file")
  count_ruby_results "render checks" $? "$render_results"
else
  fail "renders" "$(cat "$render_dir/helm.err")"
fi

# --- the helm repo deploys this repo (skipped when ../ssp-ming-exchange-helm isn't checked out next to it) ----------

helm_repo=../ssp-ming-exchange-helm
if [[ -d "$helm_repo/argocd/apps" ]]; then
  app_results=$(ruby -ryaml -e '
    def report(name, ok, detail = nil)
      puts(ok ? "PASS #{name}" : "FAIL #{name}#{detail ? ": #{detail}" : ""}")
    end

    apps_dir = ARGV[0]
    load_app = lambda do |file|
      path = File.join(apps_dir, file)
      File.file?(path) ? YAML.safe_load(File.binread(path).force_encoding("UTF-8")) : nil
    end

    app = load_app.call("argo-workflow-templates.yaml") || {}
    source = app.dig("spec", "source") || {}
    report("app argo-workflow-templates: source, path, namespace",
           source["repoURL"] == "https://github.com/AlexanderMinko/ssp-ming-workflows.git" &&
             source["targetRevision"] == "main" && source["path"] == "." &&
             app.dig("spec", "destination", "namespace") == "argo",
           source.inspect)
    report("app argo-workflow-templates: wave 1",
           app.dig("metadata", "annotations", "argocd.argoproj.io/sync-wave") == "1")
    sync_policy = app.dig("spec", "syncPolicy") || {}
    report("app argo-workflow-templates: CreateNamespace=false, automated prune and selfHeal",
           Array(sync_policy["syncOptions"]).include?("CreateNamespace=false") &&
             sync_policy.dig("automated", "prune") == true && sync_policy.dig("automated", "selfHeal") == true)

    install = load_app.call("argo-workflows.yaml") || {}
    install_paths = Array(install.dig("spec", "sources")).map { |entry| entry["path"] }
    report("app argo-workflows: no manifests source",
           !install.empty? && !install_paths.include?("platform/argo-workflows/manifests"))
  ' "$helm_repo/argocd/apps")
  count_ruby_results "helm repo checks" $? "$app_results"
  if [[ -e "$helm_repo/platform/argo-workflows/manifests" ]]; then
    fail "old manifests removed" "$helm_repo/platform/argo-workflows/manifests still exists"
  else
    pass "old manifests removed"
  fi
else
  echo "SKIP helm repo checks ($helm_repo not found)"
fi

echo "failures=$failures"
exit "$failures"
