#!/usr/bin/env bash
# Local checks for this repo. Read-only. Run before every commit: scripts/check.sh
#
# Prints PASS / FAIL / SKIP per check, then failures=<n>, and exits <n>.
#   - `helm template . --set image.tag=0.0.0-check` renders every workflow.yaml unchanged apart from ${TOOLBOX_IMAGE}
#     (Argo's {{ }} intact); every container runs the pinned toolbox image as `java -jar /app/toolbox.jar <workflow>
#     <step>` with a known step; no {{ in command, args or source; no ${TOOLBOX_IMAGE} left
#   - a render without image.tag fails with "image.tag is required"
#   - the helm repo's app argo-workflow-templates deploys this repo, either not yet released (main, no tag) or pinned
#     by CI (a commit SHA and one image.tag). HELM_REPO_DIR overrides the helm repo (default ../ssp-ming-exchange-helm);
#     skipped when it isn't there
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

# --- the chart renders what Argo CD will apply ----------------------------------------------------------------------

render_dir=$(mktemp -d)
trap 'rm -rf "$render_dir"' EXIT
render_file="$render_dir/render.yaml"
check_tag=0.0.0-check

if helm template ssp-ming-workflows . -n argo --set image.tag="$check_tag" \
  >"$render_file" 2>"$render_dir/helm.err"; then
  pass "renders"
  # One Ruby program reads the render once and prints a PASS/FAIL line per check.
  render_results=$(ruby -ryaml -e '
    def report(name, ok, detail = nil)
      puts(ok ? "PASS #{name}" : "FAIL #{name}#{detail ? ": #{detail}" : ""}")
    end

    # Workflow → the step names its toolbox registry knows (load-run/.../LoadRunSteps.java).
    known_steps = { "load-run" => %w[preflight run cancel collect] }
    command = %w[java -jar /app/toolbox.jar]
    placeholder = "${TOOLBOX_IMAGE}"

    render_text = File.binread(ARGV[0]).force_encoding("UTF-8")
    check_tag = ARGV[1]
    documents = YAML.load_stream(render_text).compact
    templates = documents.select { |doc| doc["kind"] == "WorkflowTemplate" }
    values = YAML.safe_load(File.binread("values.yaml").force_encoding("UTF-8")) || {}
    repository = values.dig("image", "repository").to_s
    image = "#{repository}:#{check_tag}"

    Dir.glob("workflows/*/").sort.each do |folder|
      workflow_file = "#{folder}workflow.yaml"
      next unless File.file?(workflow_file)
      source_text = File.binread(workflow_file).force_encoding("UTF-8").gsub(placeholder, image)
      source = YAML.safe_load(source_text)
      source_name = source.dig("metadata", "name")
      rendered = templates.find { |doc| doc.dig("metadata", "name") == source_name }
      report("WorkflowTemplate #{source_name} rendered unchanged", rendered == source,
             rendered ? "differs from #{workflow_file} with #{placeholder} = #{image}" : "not rendered")
    end

    report("Argo expressions survive", render_text.include?("{{workflow.parameters.rps}}"))
    report("no #{placeholder} left in the render", !render_text.include?(placeholder))

    report("WorkflowTemplates rendered", !templates.empty?)
    templates.each do |template|
      template_name = template.dig("metadata", "name")
      steps = known_steps.fetch(template_name, [])
      wrong_image = []
      wrong_command = []
      wrong_args = []
      templated = []
      (template.dig("spec", "templates") || []).each do |step|
        %w[container script].each do |kind|
          body = step[kind] or next
          where = "#{step["name"]}.#{kind}"
          wrong_image << "#{where}=#{body["image"]}" unless body["image"] == image
          wrong_command << "#{where}=#{Array(body["command"]).join(" ")}" unless body["command"] == command
          arguments = Array(body["args"])
          unless arguments.size == 2 && arguments[0] == template_name && steps.include?(arguments[1])
            wrong_args << "#{where}=#{arguments.join(" ")}"
          end
          %w[command args source].each do |field|
            value = body[field] or next
            if Array(value).any? { |part| part.to_s.include?("{{") }
              templated << "#{where}.#{field}"
            end
          end
        end
      end
      report("#{template_name}: every container uses the pinned image #{image}", wrong_image.empty?,
             wrong_image.join(" "))
      report("#{template_name}: command is #{command.join(" ")}", wrong_command.empty?, wrong_command.join(" "))
      report("#{template_name}: args are #{template_name} and a known step (#{steps.join(", ")})", wrong_args.empty?,
             wrong_args.join(" "))
      report("#{template_name}: no {{ in command, args or source", templated.empty?, templated.join(" "))
    end
  ' "$render_file" "$check_tag")
  count_ruby_results "render checks" $? "$render_results"
else
  fail "renders" "$(cat "$render_dir/helm.err")"
fi

# A missing pin must stop the render, not deploy "<repository>:" or a moving tag.
if helm template ssp-ming-workflows . -n argo >/dev/null 2>"$render_dir/untagged.err"; then
  fail "render without a tag fails" "helm template succeeded without image.tag"
elif grep -q "image.tag is required" "$render_dir/untagged.err"; then
  pass "render without a tag fails"
else
  fail "render without a tag fails" "failed without the required message: $(cat "$render_dir/untagged.err")"
fi

# --- the helm repo deploys this repo (skipped when the helm repo isn't checked out next to it) ------------------------

helm_repo=${HELM_REPO_DIR:-../ssp-ming-exchange-helm}
if [[ -d "$helm_repo/argocd/apps" ]]; then
  app_results=$(ruby -ryaml -e '
    def report(name, ok, detail = nil)
      puts(ok ? "PASS #{name}" : "FAIL #{name}#{detail ? ": #{detail}" : ""}")
    end

    app_file = File.join(ARGV[0], "argo-workflow-templates.yaml")
    app = File.file?(app_file) ? (YAML.safe_load(File.binread(app_file).force_encoding("UTF-8")) || {}) : {}
    report("app argo-workflow-templates: file exists", !app.empty?, app_file)
    source = app.dig("spec", "source") || {}
    report("app argo-workflow-templates: source, path, namespace",
           source["repoURL"] == "https://github.com/AlexanderMinko/ssp-ming-workflows.git" && source["path"] == "." &&
             app.dig("spec", "destination", "namespace") == "argo",
           source.inspect)
    report("app argo-workflow-templates: wave 1",
           app.dig("metadata", "annotations", "argocd.argoproj.io/sync-wave") == "1")
    sync_policy = app.dig("spec", "syncPolicy") || {}
    report("app argo-workflow-templates: CreateNamespace=false, automated prune and selfHeal",
           Array(sync_policy["syncOptions"]).include?("CreateNamespace=false") &&
             sync_policy.dig("automated", "prune") == true && sync_policy.dig("automated", "selfHeal") == true)

    # Before the first CI bump: main and no tag (the render then fails loudly with "image.tag is required").
    # After it: the bump-config job of release.yml pins the commit SHA and the image tag built from that commit.
    revision = source["targetRevision"]
    parameters = source.dig("helm", "parameters")
    not_released = revision == "main" && parameters.nil?
    pinned = revision.is_a?(String) && revision.match?(/\A[0-9a-f]{40}\z/) &&
             parameters.is_a?(Array) && parameters.size == 1 &&
             parameters[0].is_a?(Hash) && parameters[0]["name"] == "image.tag" &&
             parameters[0]["value"].is_a?(String) && parameters[0]["value"].match?(/\A0\.0\.[0-9]+\z/)
    report("app argo-workflow-templates: pinned or not yet released", not_released || pinned,
           "targetRevision=#{revision.inspect} helm.parameters=#{parameters.inspect}")
  ' "$helm_repo/argocd/apps")
  count_ruby_results "helm repo checks" $? "$app_results"
else
  echo "SKIP helm repo checks ($helm_repo not found)"
fi

echo "failures=$failures"
exit "$failures"
