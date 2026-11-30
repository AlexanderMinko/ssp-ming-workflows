# ssp-ming-workflows (ConfigMap version) — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move the `load-run` WorkflowTemplate and its step scripts out of `ssp-ming-exchange-helm` into a new repo `ssp-ming-workflows`, as real `.sh` files rendered into a ConfigMap by a Helm chart, deployed by a new Argo CD app.

**Architecture:** A chart at the repo root, like `ssp-ming-monitoring`: `.Files.Glob` turns `workflows/<name>/scripts/*.sh` into ConfigMap `<name>-scripts`, and `.Files.Get` emits `workflows/<name>/workflow.yaml` unevaluated, so Argo's `{{ }}` passes through. The helm repo gets an Application (wave 1) pointing at the new repo and loses its `manifests/` source.

**Tech Stack:** Helm 3 chart (rendered by Argo CD), bash, Ruby's built-in YAML for checks (PyYAML isn't installed), Argo Workflows v4.1.7.

**Spec:** `ssp-ming-publishers/docs/superpowers/specs/2026-11-29-argo-workflows-repo-design.md` (approved 29/11/2026). It amends `2026-11-29-load-run-workflow-design.md` next to it.

## Global Constraints

- Paths are relative to the workspace root `/Users/minko/Java-workspace/learning/AWS_EKS`. It isn't a repo.
- New repo folder: `ssp-ming-workflows/`. The owner runs `git init`, creates the public GitHub repo `AlexanderMinko/ssp-ming-workflows`, commits and pushes. No task runs git state changes.
- The owner commits, syncs and applies. Each task ends with the file list for review. `ssp-ming-exchange-helm` has unrelated uncommitted work: touch only the files named here.
- No behaviour change to `load-run`: script content and the WorkflowTemplate stay as they are today, except the ConfigMap name `load-run-steps` → `load-run-scripts` and comments.
- Scripts: no single-character identifiers, `if` blocks with braces/`fi` for every conditional. `check.sh` must run under macOS bash 3.2.
- ConfigMap name pattern: `<workflow folder>-scripts`. Label on every rendered object: `app.kubernetes.io/part-of: ssp-ming-workflows`.
- The source of today's files: `ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml` and `load-run-steps.yaml` (uncommitted, reviewed 29/11/2026).

## Review Focus

1. **Script text drifts during extraction** (a lost line, changed indentation inside the heredoc): the rendered ConfigMap's data must equal today's `load-run-steps` data key for key, byte for byte. Test: Task 1 step 1 (`scripts identical to the old ConfigMap`), kept until Task 3 deletes the old file.
2. **Helm evaluates or mangles Argo's `{{ }}`**: the rendered WorkflowTemplate must parse to the same object as `workflow.yaml`, and still contain `{{workflow.parameters.rps}}`. Test: Task 2 step 1.
3. **The template's volume names a ConfigMap the chart doesn't render**: the volume's `configMap.name` must equal a rendered ConfigMap name. Test: Task 2 step 1.
4. **`.helmignore` drops the workflows by mistake**: the render must contain both objects. Test: Task 2 step 1.
5. **The new app syncs before the CRDs exist, or tries to own namespace `argo`**: the Application has sync wave `"1"` and `CreateNamespace=false`. Test: Task 3 step 1.

---

### Task 1: Repo skeleton, scripts as files, `scripts/check.sh` (script checks)

**Files:**
- Create: `ssp-ming-workflows/workflows/load-run/scripts/{lib.sh,step-preflight.sh,step-run.sh,step-cancel.sh,step-collect.sh}`
- Create: `ssp-ming-workflows/scripts/check.sh` (executable)
- Create: `ssp-ming-workflows/.gitignore` (`*.tgz`, `.DS_Store`)

**Interfaces:**
- Produces: `scripts/check.sh` — no arguments, run from anywhere, prints `PASS <name>` / `FAIL <name>` per check and `failures=<n>`, exits `<n>`. Later tasks add checks to it.
- Produces: script files whose names equal today's ConfigMap keys.

- [ ] **Step 1: Write `check.sh` with the script checks first**

  Checks, each a named PASS/FAIL line:
  - `bash -n <file>` for every `workflows/*/scripts/*.sh`.
  - `shellcheck <file>` when `command -v shellcheck` finds it, otherwise one line `SKIP shellcheck (not installed)`.
  - `scripts identical to the old ConfigMap` (temporary, removed in Task 3): for each key of `../ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run-steps.yaml` `data`, read with `ruby -ryaml`, the file `workflows/load-run/scripts/<key>` exists and its content is exactly equal.
  - `validate_form` cases, by sourcing `workflows/load-run/scripts/lib.sh` in `env -i` with only `PATH` and the form variables:
    - pass: `RPS=5 RAMP_SECONDS=10 STEADY_SECONDS=30 GIT_REF=main`
    - pass: `BASE_URL=http://k8s-edge-shared-1.eu-central-1.elb.amazonaws.com RPS=500 RAMP_SECONDS=180 STEADY_SECONDS=600 RPS_MIN=450 RPS_MAX=550 BLOCK_SECONDS=30 SEED=7 GIT_REF=feature/x`
    - pass: `RAMP_SECONDS=0` with the other required values
    - reject: `BASE_URL='http://x;reboot'`, `RPS_MIN=450` without `RPS_MAX`, `STEADY_SECONDS=07200`, `RPS=five`, `GIT_REF='main;id'`, `GIT_REF=--upload-pack=x`, missing `RPS`
    - A reject check passes only if `lib.sh` exists (no vacuous pass).

- [ ] **Step 2: Run it and watch it fail**

  Run: `ssp-ming-workflows/scripts/check.sh`
  Expected: FAIL on every check (no scripts yet), `failures` > 0.

- [ ] **Step 3: Extract the five scripts**

  Write each `data` key of `load-run-steps.yaml` to `workflows/load-run/scripts/<key>`, with the exact text the YAML parser returns (extract with `ruby -ryaml`, don't retype). No edits.

- [ ] **Step 4: Run the checks**

  Run: `ssp-ming-workflows/scripts/check.sh`
  Expected: every check PASS (`SKIP shellcheck` allowed), `failures=0`.

- [ ] **Step 5: Hand the files to the owner**

  Files: the five scripts, `scripts/check.sh`, `.gitignore`.

---

### Task 2: The chart and `workflows/load-run/workflow.yaml`

**Files:**
- Create: `ssp-ming-workflows/Chart.yaml` (`apiVersion: v2`, `name: ssp-ming-workflows`, `version: 0.1.0`, `type: application`, a one-line description)
- Create: `ssp-ming-workflows/values.yaml` (comment only: empty on purpose; the image version will add `image.*`)
- Create: `ssp-ming-workflows/.helmignore` (`scripts/`, `docs/`, `*.md`, `.git/`, `.gitignore`, `.DS_Store`)
- Create: `ssp-ming-workflows/templates/scripts-configmaps.yaml`
- Create: `ssp-ming-workflows/templates/workflow-templates.yaml`
- Create: `ssp-ming-workflows/workflows/load-run/workflow.yaml`
- Modify: `ssp-ming-workflows/scripts/check.sh` (render checks)

**Interfaces:**
- Consumes: the scripts from Task 1.
- Produces: `helm template .` output with ConfigMap `load-run-scripts` (keys = the five file names) and WorkflowTemplate `load-run` whose volume `steps` uses `configMap.name: load-run-scripts`.

- [ ] **Step 1: Add the render checks to `check.sh`**

  `helm template ssp-ming-workflows <repo root> -n argo` into a temp file, then with `ruby -ryaml`:
  - `renders`: exit 0.
  - `ConfigMap load-run-scripts with the five keys`: keys equal `lib.sh step-cancel.sh step-collect.sh step-preflight.sh step-run.sh`, and each value equals its file's content.
  - `WorkflowTemplate load-run rendered unchanged`: the rendered document parses equal to `workflows/load-run/workflow.yaml` parsed on its own.
  - `Argo expressions survive`: the render contains the literal `{{workflow.parameters.rps}}`.
  - `volume points at a rendered ConfigMap`: the template's `spec.volumes[].configMap.name` values are all names of rendered ConfigMaps.
  - `no {{ in command, args or source`: as in the load-run review.
  - `part-of label on the ConfigMap`.

- [ ] **Step 2: Run it and watch the new checks fail**

  Expected: the Task 1 checks PASS, the render checks FAIL (no chart).

- [ ] **Step 3: Write the chart and `workflow.yaml`**

  - `scripts-configmaps.yaml`: the loop from the spec's "Chart" section (one ConfigMap per folder with `scripts/*.sh`, `.Files.Get` + `indent 4`). A comment block at the top in the style of `ssp-ming-monitoring/templates/dashboards.yaml`.
  - `workflow-templates.yaml`: `range .Files.Glob "workflows/*/workflow.yaml"`, emit `---` then `.Files.Get`. A comment saying why the file isn't a template (Helm and Argo both use `{{ }}`).
  - `workflow.yaml`: today's `load-run.yaml` with `configMap.name: load-run-scripts`, the header comment pointing at this repo, and the `load-run-steps.yaml` mention replaced by `scripts/`. Nothing else changes.

- [ ] **Step 4: Run all checks**

  Run: `ssp-ming-workflows/scripts/check.sh`
  Expected: `failures=0`.

- [ ] **Step 5: Hand the files to the owner**

  Files: `Chart.yaml`, `values.yaml`, `.helmignore`, both templates, `workflow.yaml`, `scripts/check.sh`.

---

### Task 3: Helm repo — new Application, old manifests removed

**Files:**
- Create: `ssp-ming-exchange-helm/argocd/apps/argo-workflow-templates.yaml`
- Modify: `ssp-ming-exchange-helm/argocd/apps/argo-workflows.yaml` (drop the third source and its header line)
- Delete: `ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml`, `load-run-steps.yaml` (and the empty folder)
- Modify: `ssp-ming-workflows/scripts/check.sh` (remove `scripts identical to the old ConfigMap`, add the Application checks)

**Interfaces:**
- Consumes: the chart at the new repo's root (Task 2).
- Produces: Application `argo-workflow-templates` in `argocd`, source `https://github.com/AlexanderMinko/ssp-ming-workflows.git`, `targetRevision: main`, `path: .`, destination namespace `argo`.

- [ ] **Step 1: Add the Application checks to `check.sh`**

  Reading `../ssp-ming-exchange-helm/argocd/apps/` with `ruby -ryaml`:
  - `app argo-workflow-templates: source, path, namespace`: the values above.
  - `app argo-workflow-templates: wave 1`: annotation `argocd.argoproj.io/sync-wave` is `"1"`.
  - `app argo-workflow-templates: CreateNamespace=false, automated prune and selfHeal`.
  - `app argo-workflows: no manifests source`: no source has `path: platform/argo-workflows/manifests`.
  - `old manifests removed`: the folder `platform/argo-workflows/manifests` doesn't exist.

- [ ] **Step 2: Run it and watch the new checks fail**

- [ ] **Step 3: Write the Application, trim `argo-workflows.yaml`, delete the old manifests, drop the temporary identity check**

  The Application's header comment follows `grafana-dashboards.yaml`: what it renders, that the chart lives in its own repo, and "create and push the GitHub repo before pushing this file".

- [ ] **Step 4: Run all checks, and render the trimmed install app**

  Run: `ssp-ming-workflows/scripts/check.sh`
  Expected: `failures=0`.

  Run: `helm template argo-workflows argo/argo-workflows --version 2.0.19 -n argo -f ssp-ming-exchange-helm/platform/argo-workflows/values.yaml > /dev/null && echo ok`
  Expected: `ok` (values unchanged).

- [ ] **Step 5: Hand the files to the owner**

  Files: the new Application, `argo-workflows.yaml`, the two deletions.

---

### Task 4: Docs in every affected repo

**Files:**
- Create: `ssp-ming-workflows/CLAUDE.md` (purpose, layout, how to add a workflow, `scripts/check.sh`, the contract table from the spec copied verbatim, the owner's rules: owner commits, no single-character identifiers, `if` blocks, no secrets, AI code needs review)
- Create: `ssp-ming-workflows/README.md` (what it is, layout, run `scripts/check.sh`, how it deploys, the planned image version)
- Move: `ssp-ming-publishers/docs/superpowers/specs/2026-11-29-argo-workflows-repo-design.md`, `…/2026-11-29-load-run-workflow-design.md`, `…/plans/2026-11-29-argo-workflows-repo.md`, `…/plans/2026-11-29-load-run-workflow.md`, `…/plans/2026-11-29-load-run-workflow-ledger.md` → `ssp-ming-workflows/docs/superpowers/{specs,plans}/`
- Modify: workspace `CLAUDE.md` (a repo row; the Argo Workflows line points at the new repo and app)
- Modify: `ssp-ming-exchange-helm/CLAUDE.md` (Argo Workflows paragraph and the `platform/` layout line)
- Modify: `ssp-ming-publishers/CLAUDE.md` (a pointer: `remote-run.sh`, `collect.sh`, `alb-metrics.sh` are a contract with `ssp-ming-workflows`; the "Design:" paths of the moved docs)
- Modify: `ssp-ming-exchange-helm/docs/load-run-workflow-3-workflow-template.md`, `…-4-step-scripts-and-ssm.md` (a one-line note at the top: moved to `ssp-ming-workflows`, line numbers refer to the old files)

- [ ] **Step 1: Write the docs and move the files**

- [ ] **Step 2: Check for stale references**

  Run: `grep -rn "load-run-steps\|platform/argo-workflows/manifests" --include='*.md' --include='*.yaml' CLAUDE.md ssp-ming-exchange-helm ssp-ming-publishers ssp-ming-workflows ssp-ming-exchange-terraform | grep -v docs/load-run-workflow- | grep -v docs/superpowers/`
  Expected: no output. Matches inside the saved walkthrough docs and the historical design docs and ledger are allowed.

- [ ] **Step 3: Run `check.sh` one last time**

  Expected: `failures=0`.

- [ ] **Step 4: Hand the files to the owner, with the owner's steps**

  The owner then:
  1. Creates the public GitHub repo `AlexanderMinko/ssp-ming-workflows`, runs `git init`, commits and pushes `ssp-ming-workflows`.
  2. Commits and pushes the helm repo changes **after** step 1 (else the new app shows `ComparisonError`).
  3. After the sync: `kubectl -n argo get configmap load-run-scripts -o jsonpath='{.data}' | head -c 200` shows the scripts, and `kubectl -n argo get workflowtemplate load-run` exists.
