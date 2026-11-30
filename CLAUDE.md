# ssp-ming-workflows — what runs on Argo Workflows

Part of the SSP/Exchange workspace (`../CLAUDE.md` is the umbrella; read it for how the repos connect). This repo
holds Argo Workflows **content**: WorkflowTemplates and the step scripts they run. The engine (the controller, the
server, the CRDs) is a platform add-on in `../ssp-ming-exchange-helm` (`argocd/apps/argo-workflows.yaml`). Working
mode: **teach** (platform blind spot), like the helm and terraform repos.

Split decided 29/11/2026, the way dashboards have `ssp-ming-monitoring`: orchestration is its own concern, apart from
the load generator (`ssp-ming-publishers`) and the platform (`ssp-ming-exchange-helm`). Designs and plans:
`docs/superpowers/`.

## How it deploys

```
git push (this repo) → Argo CD app argo-workflow-templates (helm repo argocd/apps/, wave 1)
                     → renders the chart at this repo's root into namespace `argo`
```

- Wave 1, after `argo-workflows` (wave 0) has installed the CRDs and created `argo`. `CreateNamespace=false`.
- Prune is on: a workflow deleted here disappears from the UI.
- The GitHub repo `AlexanderMinko/ssp-ming-workflows` must exist and be public before the helm repo's app is
  pushed, or the app shows `ComparisonError`.

## Layout

| Path | Holds |
|---|---|
| `Chart.yaml`, `values.yaml` | the chart; `values.yaml` is empty on purpose (the toolbox-image version will add `image.*`) |
| `templates/scripts-configmaps.yaml` | one ConfigMap `<folder>-scripts` per `workflows/<folder>/scripts/`, one key per `.sh` file |
| `templates/workflow-templates.yaml` | every `workflows/<folder>/workflow.yaml`, emitted as is (`.Files.Get`, so Helm never evaluates Argo's `{{ }}`) |
| `workflows/load-run/workflow.yaml` | WorkflowTemplate `load-run`: Gatling on the EC2 load generator through SSM, then the analysis into the reports bucket |
| `workflows/load-run/scripts/*.sh` | its step scripts, mounted at `/steps` from ConfigMap `load-run-scripts` |
| `scripts/check.sh` | the local checks (not in the chart) |
| `.helmignore` | keeps `/scripts/`, `/docs/` and `*.md` out of the chart. A leading `/` anchors a pattern: without it, `scripts/` would drop `workflows/<name>/scripts/` too |

## Adding a workflow

- Create `workflows/<name>/workflow.yaml` (plain Argo YAML) and, if it runs scripts, `workflows/<name>/scripts/*.sh`.
- Mount ConfigMap `<name>-scripts` as a volume. The chart needs no change.
- Pass form values to scripts only as environment variables, never inside `command`, `args` or `source`.
- Run `scripts/check.sh`. Its render checks cover every folder; the `validate_form` cases are load-run's.

## `scripts/check.sh`

Read-only. Run it before every commit; it prints PASS / FAIL / SKIP per check and exits with the number of failures.

| Check | Catches |
|---|---|
| `bash -n`, `shellcheck` when installed | a script that doesn't parse |
| `validate_form` cases | a form value that would reach the instance unvalidated |
| ConfigMap byte for byte, WorkflowTemplate unchanged | Helm mangling a script or Argo's `{{ }}` |
| volumes name rendered ConfigMaps | a renamed ConfigMap the template still mounts by its old name |
| no `{{` in `command`, `args`, `source` | a form value templated into shell code |
| the helm repo's apps | a wrong wave, namespace or source in `argo-workflow-templates` |

## Contract with ssp-ming-publishers

`load-run` depends on these facts in `../ssp-ming-publishers`. Change them only together.

| Fact | Lives in publishers | Used by |
|---|---|---|
| `scripts/remote-run.sh <base-url> <rps> <ramp> <steady> [<rps-min> <rps-max>]`, env `RUN_TIMEOUT_SECONDS`, `RUN_LOG`, `BLOCK_SECONDS`, `SEED` | `scripts/remote-run.sh` | `step-run.sh` (the SSM script) |
| Last output lines `REMOTE_RUN_FOLDER=` and `REMOTE_RUN_EXIT=` | `scripts/remote-run.sh` | `step-run.sh` |
| `scripts/collect.sh <start> <end> <out-dir>`, env `VM_URL`, `RUN_FOLDER`, `PROFILE_FILE` | `scripts/collect.sh` | `step-collect.sh` |
| `scripts/alb-metrics.sh <start> <end>` | `scripts/alb-metrics.sh` | `step-collect.sh` |
| Repo URL, public, cloned at `gitRef` | GitHub | `lib.sh` `REPO_URL`, `step-run.sh`, `step-collect.sh` |
| Report folder `target/gatling/exchangeloadsimulation-*`, `profile.txt` in it | `scripts/run.sh` | `remote-run.sh`, `step-collect.sh` |

Other facts the scripts hard-code: the IAM role and its scope (`ssp-ming-exchange-terraform/platform/06-argo-workflows.tf`),
the instance tag `eks-dev-load-generator` (`load/` layer), ServiceAccount `load-run` (helm repo
`platform/argo-workflows/values.yaml`), and `vmsingle-vm.monitoring:8428`.

## Gotchas

- **A ConfigMap change doesn't touch a running workflow's pods.** Each step pod mounts the ConfigMap when it starts.
  A sync in the middle of a run can give later steps newer scripts than earlier ones. Don't push script changes
  during a run. The planned toolbox image fixes this by pinning one image per run.
- Each step installs its tools with `apk add` (a few seconds). The image version removes that too.
- A ConfigMap holds at most 1 MiB. `load-run`'s scripts are about 13 KB.
- `SkipDryRunOnMissingResource=true` stays on each WorkflowTemplate: on a fresh cluster both apps can sync close
  together.

## Rules

- **The owner runs `git commit` and `git push`**, and every sync or apply. Never commit.
- AI-written files need the owner's review before merge. Never suggest skipping it.
- No secrets in git. The workflow's AWS access comes from Pod Identity, never from keys.
- Scripts: no single-character identifiers (loop counters included); every conditional is an `if … then … fi` block;
  `set -euo pipefail` through `lib.sh`. `scripts/check.sh` runs under macOS bash 3.2.
- Teach mode: explain before generating, the why and the trade-offs, then 1–3 ways to poke it.
- Dates DD/MM/YYYY, metric units.
