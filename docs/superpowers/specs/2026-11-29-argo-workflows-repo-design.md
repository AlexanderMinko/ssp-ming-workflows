# ssp-ming-workflows — a repo for workflow content (ConfigMap version) — design

Date: 29/11/2026. Status: draft for the owner's review. Amends
`2026-11-29-load-run-workflow-design.md` (the load-run workflow itself is unchanged). Moves into the new repo's
`docs/superpowers/specs/` once the repo exists.

## Intent

Workflow content gets its own repo, the way dashboards have `ssp-ming-monitoring`: the engine (Argo Workflows) stays a
platform add-on in `ssp-ming-exchange-helm`, and what runs on it (WorkflowTemplates and their scripts) lives in
`ssp-ming-workflows`. Why (owner, 29/11/2026): orchestration is a separate concern from the load generator and
from the platform, and the step scripts need a proper home instead of bash inside a YAML ConfigMap.

This is a learning project: the owner starts with the ConfigMap version on purpose and plans to move to a toolbox
image later, to learn both approaches.

## Goals

- New repo `ssp-ming-workflows` with a Helm chart at its root (like `ssp-ming-monitoring`).
- The step scripts are plain `.sh` files, checked by `bash -n` (and `shellcheck` when installed).
- The chart renders one ConfigMap of scripts per workflow and emits each WorkflowTemplate unchanged.
- Argo CD deploys it through a new Application in the helm repo, like `grafana-dashboards`.
- `load-run` behaves exactly as today after the move.

## Non-goals

- The toolbox image, CI or ECR for this repo (the planned later step).
- kind (still postponed).
- Any change to `load-run`'s behaviour, form, IAM or the publishers scripts.

## Anti-goals (a failure even if it works)

- Helm evaluating Argo's `{{ ... }}` expressions, or Argo expressions escaped into unreadable `{{ "{{...}}" }}` form.
- A WorkflowTemplate that can't be read or applied on its own as plain Argo YAML.
- Breaking the contract with `ssp-ming-publishers` (`remote-run.sh`, `collect.sh`, `alb-metrics.sh`) silently.

## Constraints

- Argo CD needs a public GitHub repo `AlexanderMinko/ssp-ming-workflows` before the new Application can sync.
  The owner creates it and pushes, as with `ssp-ming-monitoring`. Until then the Application shows `ComparisonError`.
- Namespace `argo` and the Argo CRDs come from the `argo-workflows` app (wave 0). The new app must sync after it.
- A ConfigMap holds at most 1 MiB. The load-run scripts are about 16 KB.
- The owner runs commits, pushes, applies and syncs. AI-written files need the owner's review.
- No single-character identifiers; braces/`if` blocks on every conditional in the scripts.

## Approaches

| Option | How | Trade-off | Chosen |
|---|---|---|---|
| A. New repo, chart renders `.sh` files into a ConfigMap | `.Files.Glob` like the monitoring chart | No CI, ECR or Docker. Keeps `apk add` per step and possible version mixing during a mid-run sync | **Yes, 29/11/2026, as the first of two** |
| B. New repo, toolbox image | Dockerfile + CI → ECR, tag and commit SHA bumped into the helm repo app | Pinned per run, fast step start. Needs CI, ECR, OIDC trust, a deploy key | Later, by the owner's plan |
| C. ConfigMap with inline bash in the helm repo | Today's uncommitted state | Bash in YAML: no linting, indentation-sensitive heredocs, workflow content mixed into the platform repo | Replaced |
| D. Scripts and an image in `ssp-ming-publishers` | Docker/CI in the load-generator repo | Mixes orchestration into the load generator (owner, 29/11/2026) | Rejected |

## Design

### Repo layout

```
ssp-ming-workflows/
  Chart.yaml                     # name ssp-ming-workflows, version 0.1.0
  values.yaml                    # empty for now (the image version will add image.*)
  templates/
    workflow-templates.yaml      # emits every workflows/*/workflow.yaml as is
    scripts-configmaps.yaml      # one ConfigMap <name>-scripts per workflows/<name>/scripts/
  workflows/
    load-run/
      workflow.yaml              # today's load-run.yaml, with the volume renamed (below)
      scripts/lib.sh, step-preflight.sh, step-run.sh, step-cancel.sh, step-collect.sh
  scripts/check.sh               # the local checks (below)
  CLAUDE.md, README.md, .helmignore, .gitignore
  docs/superpowers/specs/        # this document and the load-run design move here
```

A new workflow is a new `workflows/<name>/` folder. The chart needs no change for it.

### Chart

- `templates/scripts-configmaps.yaml`: for each folder under `workflows/` that has `scripts/*.sh`, one ConfigMap named
  `<folder>-scripts`, one data key per script file name, value = the file's text (`.Files.Get`, `indent 4`). Label
  `app.kubernetes.io/part-of: ssp-ming-workflows`.
- `templates/workflow-templates.yaml`: for each `workflows/*/workflow.yaml`, emit `.Files.Get` of the file after a
  `---`. Helm doesn't evaluate a file's text, so Argo's `{{ ... }}` reaches the cluster unchanged.
- `.helmignore` excludes `scripts/`, `docs/`, `*.md` so only the chart and `workflows/` are packaged.

### `workflows/load-run/workflow.yaml`

Today's `ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml`, with two changes:

- The volume's ConfigMap becomes `load-run-scripts` (was `load-run-steps`). Mount path `/steps` and all script paths
  stay the same, so the scripts need no change.
- The header comment points at this repo.

`SkipDryRunOnMissingResource=true` stays: on a fresh cluster the two apps can sync close together.

### Scripts

The five data keys of today's `load-run-steps.yaml` become files with the same names and content, minus the YAML block
indentation. No behaviour changes. The YAML-indentation trap around the nested heredoc in `step-run.sh` disappears.

### Argo CD

- New `ssp-ming-exchange-helm/argocd/apps/argo-workflow-templates.yaml`: source
  `https://github.com/AlexanderMinko/ssp-ming-workflows.git`, `targetRevision: main`, `path: .`, destination
  namespace `argo`, `CreateNamespace=false` (the `argo-workflows` app owns it), automated sync with prune and self-heal,
  annotation `argocd.argoproj.io/sync-wave: "1"`. The root app waits for wave 0 to be healthy first (the Application
  health check in `platform/05-argocd.tf`), so the CRDs exist.
- `argocd/apps/argo-workflows.yaml` drops its third source (`platform/argo-workflows/manifests`).
- `ssp-ming-exchange-helm/platform/argo-workflows/manifests/` is deleted (both files).

### Contract with ssp-ming-publishers

The new repo's `CLAUDE.md` carries this table, like the exchange contract table in the publishers `CLAUDE.md`:

| Fact | Lives in publishers | Used by |
|---|---|---|
| `scripts/remote-run.sh <base-url> <rps> <ramp> <steady> [<rps-min> <rps-max>]`, env `RUN_TIMEOUT_SECONDS`, `RUN_LOG`, `BLOCK_SECONDS`, `SEED` | `scripts/remote-run.sh` | `step-run.sh` (the SSM script) |
| Last output lines `REMOTE_RUN_FOLDER=` and `REMOTE_RUN_EXIT=` | `scripts/remote-run.sh` | `step-run.sh` |
| `scripts/collect.sh <start> <end> <out-dir>`, env `VM_URL`, `RUN_FOLDER`, `PROFILE_FILE` | `scripts/collect.sh` | `step-collect.sh` |
| `scripts/alb-metrics.sh <start> <end>` | `scripts/alb-metrics.sh` | `step-collect.sh` |
| Repo URL, public, cloned at `gitRef` | GitHub | `lib.sh` `REPO_URL`, `step-run.sh`, `step-collect.sh` |
| Report folder `target/gatling/exchangeloadsimulation-*`, `profile.txt` in it | `scripts/run.sh` | `remote-run.sh`, `step-collect.sh` |

The publishers `CLAUDE.md` gets a one-line pointer back: change these only together with the workflows repo.

### `scripts/check.sh`

Read-only, run before every commit. Each check prints PASS or FAIL. It exits non-zero on any failure:

- `bash -n` on every `workflows/*/scripts/*.sh`; `shellcheck` too when installed (not installed today).
- `helm template .` renders, and the render contains ConfigMap `load-run-scripts` with the five keys and
  WorkflowTemplate `load-run`.
- No `{{` in any WorkflowTemplate `command`, `args` or `source` (form values only through env).
- The `validate_form` cases from the load-run review: valid forms pass; `http://x;reboot`, `rpsMin` without `rpsMax`,
  `07200`, `main;id`, `--upload-pack=x` and a missing `rps` are rejected.

These are the checks that lived in the scratch scripts during the load-run build (ledger
`ssp-ming-publishers/docs/superpowers/plans/2026-11-29-load-run-workflow-ledger.md`), now kept in the repo.

### Docs to update

- Workspace `CLAUDE.md`: a row for the new repo, and the Argo Workflows line pointing at it.
- `ssp-ming-exchange-helm/CLAUDE.md`: the Argo Workflows paragraph (template now in the new repo, the new app).
- `ssp-ming-publishers/CLAUDE.md`: the contract pointer.
- `ssp-ming-exchange-helm/docs/load-run-workflow-3-*.md` and `-4-*.md`: a note at the top that the template and
  scripts moved to `ssp-ming-workflows` (the walkthrough text stays as saved).
- New repo `CLAUDE.md` and `README.md`: purpose, layout, how to add a workflow, `check.sh`, the contract table, the
  owner's rules.

## Left to the builder

- The exact label set and `Chart.yaml` fields.
- How `check.sh` runs the `validate_form` cases (sourcing `lib.sh` with test env is enough).
- The wording of the new repo's README.
