# ssp-ming-workflows

Argo Workflows content for the SSP pet project on EKS: WorkflowTemplates and their step scripts, as a Helm chart that
Argo CD deploys into namespace `argo`. Argo Workflows itself is installed by `ssp-ming-exchange-helm`.

Today there is one workflow, `load-run`. It starts a Gatling run from `ssp-ming-publishers` on the EC2 load generator
through SSM, then uploads the ALB's and the cluster's view of the run to the reports bucket.

## Layout

The repo has these parts:

- `workflows/<name>/workflow.yaml`: a WorkflowTemplate, plain Argo YAML.
- `workflows/<name>/scripts/*.sh`: its step scripts, rendered into ConfigMap `<name>-scripts`.
- `templates/`: the two chart templates that do the rendering.
- `scripts/check.sh`: the local checks.
- `docs/superpowers/`: the designs and plans.

## Check before a commit

Run the checks from anywhere:

```bash
ssp-ming-workflows/scripts/check.sh
```

Expected: one `PASS` line per check (`SKIP shellcheck` when it isn't installed), then `failures=0`.

To see what Argo CD will apply:

```bash
helm template ssp-ming-workflows ssp-ming-workflows -n argo
```

Expected: ConfigMap `load-run-scripts` and WorkflowTemplate `load-run`.

## How it deploys

The helm repo's Argo CD app `argo-workflow-templates` (sync wave 1) reads this repo's `main` and renders the chart
at its root. A push is live after Argo CD's next poll (about 3 minutes).

To start `load-run`, open the Argo Workflows UI at `localhost:12746` (through `ssp-ming-mcp/scripts/eks-port-forward.sh`),
pick the template, fill the form and submit. Use Stop, not Terminate: Stop still runs the cleanup and the collection.

## Later

The scripts move into a toolbox image (Alpine with the tools preinstalled), built by CI and pinned per run. That
removes the `apk add` on every step and the risk of mixed script versions during a sync. This ConfigMap version comes
first on purpose: the project is for learning both approaches.
