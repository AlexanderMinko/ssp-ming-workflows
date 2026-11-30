# Load-run workflow on EKS (Argo Workflows) — design

Date: 29/11/2026. Status: draft for the owner's review. Reviewed once by a builder check; its questions are answered
below (three as my calls, the stopped-run behaviour by the owner).

## Intent

Start an EKS load run from a form in the Argo Workflows UI instead of an SSM shell on the load generator. The form
takes the load settings. The workflow runs `scripts/run.sh` on the EC2 load generator. Then it collects the raw inputs
of the "Analysing a run" checklist (`CLAUDE.md`) into one folder next to the Gatling report in S3.

Why: convenience. Today a run means opening an SSM session, starting `tmux`, typing the `run.sh` arguments, noting the
start and end times by hand, then running `alb-metrics.sh` and VictoriaMetrics queries one by one. A second reason is
learning: this is the owner's first Argo Workflows use, alongside the CAPA course.

## Goals

- A WorkflowTemplate `load-run`, submitted from the Argo Workflows UI, whose form fields map onto `run.sh`.
- The run executes on the existing EC2 load generator (`ssp-ming-exchange-terraform/load/`), never in the cluster.
- After the run, one analysis folder in S3 holds the raw data for checklist steps 2 to 5 (option B, chosen 29/11/2026).
- The collection logic lives in this repo as scripts that also run by hand from the laptop (option 1, chosen 29/11/2026).

## Non-goals

- kind. Postponed by the owner on 29/11/2026. kind has no "outside the cluster" for Gatling.
- A pass/fail verdict or thresholds. The spec lists thresholds under "Later". Option C was not chosen.
- Checklist step 6 (SigNoz). It needs an API key per instance. Not part of this design.
- Checklist step 1 analysis. The Gatling report itself already lands in S3 through `run.sh`.
- Triggers other than a manual submit: no Argo Events, no CronWorkflow.
- Writing the analysis report (`docs/reports/<date>-<topic>.md`). That stays a manual step.

## Anti-goals (a failure even if it works)

- Gatling running in a cluster pod. Rejected on 22/11/2026: it competes with the exchange for the nodes.
- A workflow that keeps generating load after the owner stops it in the UI.
- Load settings whose defaults are repeated in the workflow or its docs. Defaults stay only in `LoadProfile.scala`.
- Two runs at the same time against the same exchange.
- Credentials in git, in the WorkflowTemplate or in workflow logs.

## Constraints

- **Cluster:** EKS `eks-dev`, 4 × `t3.large`, fairly full. Check for `Pending` pods after the install.
- **Platform add-ons are Argo CD apps** (decided 27/11/2026, option B1). Argo Workflows follows that pattern: an
  Application in `ssp-ming-exchange-helm/argocd/apps/` that pins the upstream chart, values in
  `ssp-ming-exchange-helm/platform/argo-workflows/values.yaml`. First applied at the next EKS bring-up.
- **Pod AWS access is Pod Identity** (`ssp-ming-exchange-terraform/infra/05-addons.tf`). No IRSA.
- **The load generator has its own Terraform state** (`load/`) and may not exist when a workflow is submitted.
  Access is SSM only. Tag `Name = eks-dev-load-generator`. The code is a manual `git clone` of the public repo
  `https://github.com/AlexanderMinko/ssp-ming-publishers` into `ec2-user`'s home. `sbt` belongs to `ec2-user`.
- **Reports bucket:** `eks-dev-load-reports-<account-id>`, lives in the `load/` state, `force_destroy = true`. The
  instance role may only `PutObject` and `ListBucket` under `reports/`.
- **Ports:** every port lives in `ssp-ming-mcp/ports.json`. `eks-port-forward.sh` forwards the UIs from its `eks`
  section. Never hardcode a port elsewhere.
- **Owner's rules:** the owner runs applies, syncs and commits. AI-generated code needs the owner's review.
  No single-character identifiers. Braces on every `if`/`else`/`for`/`while` (applies to scripts too).

## Approaches considered

| Option | How | Trade-off | Chosen |
|---|---|---|---|
| 1. The workflow runs scripts from this repo | Run step: `run.sh` on EC2 through SSM. Collect step: a pod clones this repo and runs `alb-metrics.sh` and a new `collect.sh`. The WorkflowTemplate only wires steps. | One source for the logic, next to the checklist. Scripts still run by hand. Each run clones the repo (seconds). | Yes, 29/11/2026 |
| 2. All logic inline in the WorkflowTemplate | `script` templates hold the bash or Python. | Self-contained, but duplicates `alb-metrics.sh`, and the copies drift. Hard to run by hand. | No |
| 3. Run and collect both on EC2 | One SSM command does everything. | VictoriaMetrics and the Kubernetes API are cluster-internal. The instance would need cluster access. | Dropped |

Scope of the output: options A (run only), B (run + collect raw data) and C (B + verdict). The owner chose B.

## Design

### Components and where they live

| Piece | Repo and path | Notes |
|---|---|---|
| Argo Workflows install | `ssp-ming-exchange-helm/argocd/apps/argo-workflows.yaml`, values in `platform/argo-workflows/values.yaml` | Upstream `argo-workflows` chart, pinned. Namespace `argo`, `CreateNamespace=true`. |
| WorkflowTemplate `load-run` | `ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml` | Synced by the same Application as an extra source, like `platform/signoz/manifests/`. |
| ServiceAccount `load-run` | Same manifests folder | The identity of the workflow's pods. |
| IAM role + Pod Identity association | `ssp-ming-exchange-terraform/platform/` (new file) | Association: namespace `argo`, ServiceAccount `load-run`. Lives and dies with the cluster. (My call: `platform/`, because the association needs the cluster. It builds the bucket ARN from the account id instead of reading the `load/` state.) |
| `collect.sh` | `ssp-ming-publishers/scripts/collect.sh` | New. Read-only. Queries VictoriaMetrics for steps 3 to 5. |
| `alb-metrics.sh` | `ssp-ming-publishers/scripts/alb-metrics.sh` | Existing. Step 2. |
| UI port-forward | `ssp-ming-mcp/ports.json` `eks` section, picked up by `eks-port-forward.sh` | Service `argo-workflows-server` (name from the chart) in `argo`. |

### The form (WorkflowTemplate parameters)

Each parameter has a description shown in the UI. Required fields have no default. Optional fields default to an empty
string, which means "let `LoadProfile` decide". No field repeats a `LoadProfile` default.

| Parameter | Maps to | Required | Empty means |
|---|---|---|---|
| `baseUrl` | `run.sh` arg 1 | no | Look up the shared ALB's DNS name (`k8s-edge-shared*`, as `alb-metrics.sh` does) and use `http://<dns>` |
| `rps` | arg 2 | yes | n/a |
| `rampSeconds` | arg 3 | yes | n/a |
| `steadySeconds` | arg 4 | yes | n/a |
| `rpsMin`, `rpsMax` | args 5 and 6 | no, but both or neither | Steady state as `LoadProfile` defines it |
| `blockSeconds` | env `BLOCK_SECONDS` | no | `LoadProfile` default |
| `seed` | env `SEED` | no | `LoadProfile` default |
| `gitRef` | branch or tag checked out on EC2 before the run | no | `main` (my call) |

The preflight step rejects a non-number, and `rpsMin` without `rpsMax` or the reverse, before any load starts.

### The DAG

```
preflight ──► run ──► collect
                         │
onExit: stop-run-if-still-running (always runs)
```

1. **preflight** (pod, AWS CLI image)
   - Find the load generator's instance id by its `Name` tag. Fail with a clear message if there is none.
   - Check that SSM sees it `Online`.
   - Refuse to start when a Gatling or `sbt` process already runs as `ec2-user` on the instance (one short
     `send-command` with `pgrep`). Why: the cluster-side mutex cannot see a manual `run.sh` in `tmux`. (My call.)
   - Validate the parameters. Resolve `baseUrl` when it is empty.
   - Outputs: `instanceId`, `baseUrl`.
2. **run** (pod, AWS CLI image)
   - Record `startUtc`.
   - `aws ssm send-command` with `AWS-RunShellScript` to `instanceId`. The script runs as `ec2-user`
     (`sudo -iu ec2-user`). It uses its **own clone**, `~/load-run/ssp-ming-publishers`: clone it if missing, then
     `git fetch` and `git reset --hard` to `gitRef`. The owner's manual clone `~/ssp-ming-publishers` is never touched,
     and a missing clone after a `load/` apply needs no manual step. (My call.) Then it calls `scripts/run.sh` with
     the given arguments and env, wrapped in `timeout` set to the SSM execution timeout, so load always ends even if
     the workflow disappears without its exit handler (for example after Terminate). (My call.) It writes the full sbt output to a log file on the instance and prints only the
     last lines, including run.sh's `Run folder: <name>` line. Why: SSM returns only the start of a command's output
     (about 24,000 characters), so the run folder line would be cut off.
   - Set the SSM execution timeout to `rampSeconds + steadySeconds` plus a margin.
   - Poll `get-command-invocation` until it ends. Record `endUtc`.
   - Outputs: `commandId`, `runFolder`, `startUtc`, `endUtc`, the run's exit code.
   - The step fails when `run.sh` fails or the run is stopped, but **collect still runs** (a failed run is the one worth analysing, the same
     rule as `run.sh`'s upload). The builder picks the mechanism, for example `continueOn` or a DAG dependency on
     `run.Failed || run.Succeeded`.
3. **collect** (pod, image with AWS CLI, `jq`, `curl`, `git`)
   - Clone the public repo at `gitRef`.
   - Run `scripts/alb-metrics.sh <startUtc> <endUtc>` and `scripts/collect.sh <startUtc> <endUtc>` with
     `VM_URL=http://vmsingle-vm.monitoring:8428`.
   - Upload the outputs to `s3://<bucket>/reports/<runFolder>/analysis/`.
   - If `runFolder` is empty (run.sh wrote no report), upload to `reports/no-report-<workflow-name>/analysis/` instead.
4. **onExit** (exit handler)
   - If the workflow failed or was stopped and the SSM command is still running, call `aws ssm cancel-command`.
     `cancel-command` may stop only the top shell and leave the Gatling JVM running. The builder must verify that the
     whole tree (`sudo`, `run.sh`, `sbt`, the JVM) ends, and add a `pkill` for `ec2-user`'s Gatling processes on the
     instance if it does not.
   - **A stopped run** (decided by the owner, 29/11/2026): kill it, then still collect. The collect step runs for the
     window that ran and uploads to `reports/no-report-<workflow-name>/analysis/`, because a killed Gatling writes no
     report and `runFolder` stays empty. No partial Gatling report is rebuilt.
   - Argo's **Terminate** skips exit handlers. Use **Stop** in the UI. The `timeout` around `run.sh` is the backstop
     after a Terminate: load ends at the latest when the planned run would have ended.
   - Always print where the analysis landed, or why nothing did.

### What `collect.sh` writes

One plain-text or CSV file per topic, plus `summary.md` as an index. Per minute unless noted. All from VictoriaMetrics,
which already holds kube-state-metrics data (`vm-kube-state-metrics`), so the step needs no Kubernetes API access.

| File | Checklist step | Content |
|---|---|---|
| `alb.txt` | 2 | The `alb-metrics.sh` output, including the ALB dimension `app/<name>/<id>` |
| `status-split.csv` | 4 | Exchange responses per status (200, 204, 4xx, 5xx) per minute |
| `pods.csv` | 3, 4 | Per pod: CPU use and throttling, memory working set against its limit, restarts in the window |
| `terminations.txt` | 3 | Containers whose last termination reason was `OOMKilled` or another error in the window |
| `hpa.csv` | 3 | Exchange HPA current and desired replicas per minute |
| `placement.txt` | 5 | Which pod ran on which node, and node CPU per minute |
| `jvm.csv` | 4 | Heap used against max, GC pause time, per exchange and bidders pod |
| `summary.md` | all | Run folder, window, profile (copied from `profile.txt`), ALB dimension, file list |

`collect.sh` takes `VM_URL` and the window as arguments or env, so the owner can also run it from the laptop through
the existing `vmsingle` port-forward. The exact MetricsQL queries are left to the builder. They must use the metric
names the exchange and bidders actually expose (check with the `victoriametrics` MCP server's `list_metrics`).

### Concurrency

The WorkflowTemplate takes a `synchronization` mutex (name `load-run`), so a second submit waits until the first run
ends. The mutex works only inside the cluster, so preflight also refuses to start while a manual run is going on the
instance (see the DAG). (My calls.)

### IAM role for the workflow pods

Least privilege. (My call on the exact list; the builder may tighten it.)

| Need | Actions | Resource |
|---|---|---|
| Find the instance | `ec2:DescribeInstances` | `*` (the action does not support resource scoping) |
| Check SSM status | `ssm:DescribeInstanceInformation` | `*` |
| Start the run | `ssm:SendCommand` | the `AWS-RunShellScript` document, and instances tagged `Name = eks-dev-load-generator` |
| Follow and cancel | `ssm:GetCommandInvocation`, `ssm:ListCommandInvocations`, `ssm:CancelCommand` | `*` |
| Resolve the ALB | `elasticloadbalancing:DescribeLoadBalancers` | `*` |
| ALB metrics | `cloudwatch:GetMetricData` | `*` |
| Upload the analysis | `s3:PutObject` | `arn:aws:s3:::eks-dev-load-reports-<account-id>/reports/*` |
| Find run folders | `s3:ListBucket` | the bucket, prefix `reports/` |

### Argo Workflows install settings

- Server auth mode `server` (no login), reached only through `kubectl port-forward`. Same reasoning as Argo CD's
  `server.insecure` in `platform/05-argocd.tf`. (My call.)
- No artifact repository at first: the collect step uploads to S3 itself, as `run.sh` does. (My call. Adding one later
  would let the UI show the files.)
- Workflow archive off. Finished workflows stay as objects until a TTL removes them; the builder picks the TTL.
- The controller watches only namespace `argo`. (My call.)

### Docs to update

- Workspace `CLAUDE.md`: the publishers row says "no remote yet". It is public on GitHub. Add Argo Workflows to the
  platform add-ons.
- `ssp-ming-publishers/CLAUDE.md` and `README.md`: the workflow as the way to start an EKS run, and `collect.sh`.
- `ssp-ming-exchange-helm/CLAUDE.md`, `ssp-ming-exchange-terraform/CLAUDE.md` and the plan: the new add-on and role.
- `ssp-ming-mcp/CLAUDE.md`: the new port-forward entry.

## Left to the builder

- The chart version (latest stable at build time) and the container images (pin exact versions).
- The exact MetricsQL queries, checked against the real metric names.
- How `run` passes its outputs to `collect`, and the mechanism that lets `collect` run after a failed `run`.
- The SSM execution-timeout margin and the polling interval.
- Workflow TTL and pod garbage-collection settings.
- How the WorkflowTemplate syncs after the chart's CRDs (sync wave or `SkipDryRunOnMissingResource`).
- Smoke test: a short run (for example 5 rps, 10 s ramp, 30 s steady) once the cluster and the instance are up.
