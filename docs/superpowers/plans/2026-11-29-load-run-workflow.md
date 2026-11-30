# Load-run workflow on EKS — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Start an EKS load run from a form in the Argo Workflows UI. Gatling runs on the EC2 load generator, and the raw data for checklist steps 2 to 5 lands in S3 next to the report.

**Architecture:** Argo Workflows is installed as an Argo CD app. A WorkflowTemplate `load-run` runs three things. Preflight checks the instance and the form. Run starts `scripts/remote-run.sh` on the instance through SSM. The exit handler cancels a still-running command, then runs `scripts/collect.sh` and `scripts/alb-metrics.sh` and uploads their output. Workflow pods get AWS access through Pod Identity.

**Tech Stack:** Argo Workflows (upstream `argo-workflows` Helm chart), Argo CD, Terraform (AWS provider `~> 5.0`), bash, AWS CLI v2, `jq`, `curl`, MetricsQL against VictoriaMetrics.

**Spec:** `ssp-ming-publishers/docs/superpowers/specs/2026-11-29-load-run-workflow-design.md` (approved 29/11/2026). Executors read both.

## Global Constraints

- Paths below are relative to the workspace root `/Users/minko/Java-workspace/learning/AWS_EKS`. It is not a repo: run git with `git -C <repo>`.
- **The owner commits, applies and syncs.** No task runs `git commit`, `terraform apply`, `kubectl apply` or `argocd app sync`. Each task ends with the file list for the owner's review. Never stage anything.
- **Unrelated uncommitted work exists** in `ssp-ming-exchange-helm`, `ssp-ming-exchange-terraform` and `ssp-ming-mcp` (the add-ons migration). Don't touch or revert those files.
- No single-character identifiers in any language, loop counters and lambda parameters included. Braces on every `if`/`else`/`for`/`while` (in bash: always `if ...; then ... fi`, never `cond && action` for control flow).
- No `LoadProfile` default value appears in any file this plan creates. Optional load settings default to the empty string.
- No credentials in files, logs or chat. Scripts print hosts and ARNs, never keys.
- Pin every chart and image to an exact version. No `latest` tags.
- `ssp-ming-publishers` has no unit tests (owner's rule). Scripts are proven by `bash -n`, by argument checks and by a smoke run. Run `shellcheck` too when it is installed; it is not installed today.
- Region `eu-central-1`. Cluster `eks-dev`. Instance tag `Name = eks-dev-load-generator`. Bucket `eks-dev-load-reports-<account-id>`. Workflow namespace `argo`, ServiceAccount `load-run`.
- Repo URL for clones: `https://github.com/AlexanderMinko/ssp-ming-publishers.git` (public).
- **The process pattern** for `pgrep` and `pkill` on the instance is `gatling|sbt-launch`, matched as `ec2-user` (`-u ec2-user -f`). Tables below refer to it by that name.

## Review Focus

1. **Free-text form fields with shell metacharacters** (`baseUrl`, `gitRef`): a value like `http://x;reboot` must be rejected before it reaches the SSM command. Preflight validates, and `remote-run.sh` validates again on the instance. Test: Task 1 step 2, Task 5 step 4.
2. **A stopped run leaves no Gatling process behind** on the instance, and its analysis still lands under `no-report-<workflow-name>/`. Test: Task 1 step 5 (`timeout` kills the whole tree locally), Task 7 step 6 (Stop on EKS).
3. **The instance is missing or SSM shows it offline**: the workflow fails at preflight with a message naming the cause, and the exit handler skips collect instead of failing on an empty window. Test: Task 7 step 4.
4. **A very short window** (sbt fails at startup, so the run lasts seconds): `collect.sh` must still query at least one full minute and write every file. Test: Task 2 step 4.
5. **`rpsMin` given without `rpsMax`, or the reverse**: rejected before any load starts. Test: Task 1 step 2, Task 5 step 4.

---

### Task 1: Instance-side runner `scripts/remote-run.sh`

The SSM command clones or resets the workflow's own clone, then calls this script. It owns validation on the instance, the `timeout`, the log file and the short output SSM returns.

**Files:**
- Create: `ssp-ming-publishers/scripts/remote-run.sh` (executable)
- Modify: `ssp-ming-publishers/CLAUDE.md` (Layout table row), `ssp-ming-publishers/README.md` (one paragraph under "From the EC2 load generator": the workflow is the normal way to start an EKS run, the manual steps stay)

**Interfaces:**
- Produces: `scripts/remote-run.sh <base-url> <rps> <ramp-seconds> <steady-seconds> [<rps-min> <rps-max>]`, same arguments as `run.sh`. Env passed through to `run.sh`: `BLOCK_SECONDS`, `SEED`, `UPLOAD`, `REPORTS_BUCKET`. Extra env: `RUN_TIMEOUT_SECONDS` (required, whole number), `RUN_LOG` (required, path of the full log).
- Produces on stdout, as the **last lines**, exactly:
  - `REMOTE_RUN_FOLDER=<name>` (empty after the `=` when run.sh wrote no report)
  - `REMOTE_RUN_EXIT=<code>` (`124` when `timeout` ended the run, as GNU `timeout` reports)
- Exit code: run.sh's exit code, or 124 after a timeout, or 2 for invalid arguments.

- [ ] **Step 1: Write the script's argument checks first, with nothing else**

  Rules: 4 or 6 arguments. `base-url` matches `^https?://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._/-]*)?$`. Every number matches `^[0-9]+$`. `RUN_TIMEOUT_SECONDS` and `RUN_LOG` are set. On failure: one line to stderr naming the bad value, then exit 2.

- [ ] **Step 2: Verify the checks reject bad input**

  Run each, expecting exit code 2 and a message naming the value:

  ```bash
  cd ssp-ming-publishers && export RUN_TIMEOUT_SECONDS=60 RUN_LOG=/tmp/remote-run-test.log
  scripts/remote-run.sh 'http://x;reboot' 5 2 10; echo "exit=$?"
  scripts/remote-run.sh http://localhost:8080 5 2 10 450; echo "exit=$?"
  scripts/remote-run.sh http://localhost:8080 five 2 10; echo "exit=$?"
  RUN_LOG= scripts/remote-run.sh http://localhost:8080 5 2 10; echo "exit=$?"
  ```

  Expected: four times `exit=2`. `bash -n scripts/remote-run.sh` prints nothing.

- [ ] **Step 3: Implement the run**

  `cd` to the repo root (the script's parent folder). Run `timeout --kill-after=30 "$RUN_TIMEOUT_SECONDS" scripts/run.sh <args>` with stdout and stderr to `$RUN_LOG`. Don't pass `--foreground`: without it, GNU `timeout` signals its whole process group, so `sbt` and the Gatling JVM end too. Use `timeout` when present, else `gtimeout` (macOS with `brew install coreutils`), else exit 2 with a message. Find the run folder the way `run.sh` does: the newest `target/gatling/exchangeloadsimulation-*` folder, compared before and after the run. Don't parse `run.sh`'s output for it. Print the two `REMOTE_RUN_*` lines last.

- [ ] **Step 4: Smoke run against the local exchange (only when the owner has it running on 8080)**

  ```bash
  cd ssp-ming-publishers && UPLOAD=0 RUN_TIMEOUT_SECONDS=120 RUN_LOG=/tmp/remote-run-test.log scripts/remote-run.sh http://localhost:8080 5 2 10
  ```

  Expected: the last two lines are `REMOTE_RUN_FOLDER=exchangeloadsimulation-<timestamp>` and `REMOTE_RUN_EXIT=0`. `/tmp/remote-run-test.log` holds the sbt output. If the exchange isn't running, skip this step and say so.

- [ ] **Step 5: Verify the timeout leaves no process behind**

  ```bash
  cd ssp-ming-publishers && UPLOAD=0 RUN_TIMEOUT_SECONDS=40 RUN_LOG=/tmp/remote-run-test.log scripts/remote-run.sh http://localhost:8080 5 2 600; sleep 35; pgrep -fl 'gatling|sbt-launch' || echo "no gatling or sbt left"
  ```

  Expected: `REMOTE_RUN_EXIT=124`, then `no gatling or sbt left`. This works without a running exchange: requests fail, and the run keeps going until the timeout. On the Mac it needs `gtimeout` (`command -v gtimeout`). If that's missing, ask the owner before installing `coreutils`, or move this check to Task 7 on the instance.

- [ ] **Step 6: Update `CLAUDE.md` and `README.md`, then hand the files to the owner**

  Files for review: `scripts/remote-run.sh`, `CLAUDE.md`, `README.md`.

---

### Task 2: Analysis collector `scripts/collect.sh`

**Files:**
- Create: `ssp-ming-publishers/scripts/collect.sh` (executable)
- Modify: `ssp-ming-publishers/CLAUDE.md` (Layout row, a line in "Analysing a run": steps 2–5 can come from the workflow's `analysis/` folder), `README.md` (how to run it by hand through the `vmsingle` port-forward)

**Interfaces:**
- Produces: `scripts/collect.sh <start UTC> <end UTC> <out-dir>`. Times in `alb-metrics.sh`'s format (`2026-11-23T22:50:00Z`). Env: `VM_URL` (required), `RUN_FOLDER` (optional, written into `summary.md`), `PROFILE_FILE` (optional path, copied into `summary.md`).
- Writes into `<out-dir>`: `status-split.csv`, `pods.csv`, `terminations.txt`, `hpa.csv`, `placement.txt`, `jvm.csv`, `summary.md`, the files named in the spec's "What `collect.sh` writes" table. `alb.txt` is not written here: the exit handler writes it with `alb-metrics.sh`.
- Exit code: 0 when every query ran, even with empty results. Non-zero only for bad arguments or VictoriaMetrics unreachable.

- [ ] **Step 1: Look up the real metric names before writing any query**

  Use the `victoriametrics` MCP server (`list_metrics`, `label_values`) against the local Compose stack, or the EKS one when it is up. Confirm at least: the exchange's request counter and its `status` and `uri` labels (`http_server_requests_seconds_count`), `container_cpu_usage_seconds_total`, `container_cpu_cfs_throttled_periods_total`, `container_memory_working_set_bytes`, `kube_pod_container_resource_limits`, `kube_pod_container_status_restarts_total`, `kube_pod_container_status_last_terminated_reason`, `kube_horizontalpodautoscaler_status_current_replicas` and `_desired_replicas`, `kube_pod_info`, `node_cpu_seconds_total`, `jvm_memory_used_bytes`, `jvm_memory_max_bytes`, `jvm_gc_pause_seconds_sum`. Write down any name that differs and use the real one.

- [ ] **Step 2: Implement argument checks and the window rule**

  Rule: round `start` down and `end` up to whole minutes. If the result is shorter than 60 s, extend `end` to `start + 60 s`. Do the time arithmetic with `jq` (`fromdateiso8601`, `todateiso8601`), not `date`. The script runs on macOS (BSD `date`) and in the Alpine toolbox, and `jq` behaves the same on both. Every range query uses `step=60`. A failed `curl` to `VM_URL` exits 1 with `collect.sh: VictoriaMetrics at <VM_URL> unreachable`.

- [ ] **Step 3: Implement one function per output file**

  Each writes a header line even when the result is empty. CSV columns start with `minute_utc`. Scope pods to namespace `production` (`exchange`, `bidders`, `mongodb`). `summary.md` lists the run folder, the window as given and as queried, the profile file's contents when present, and every file with its row count.

- [ ] **Step 4: Verify against the local Compose VictoriaMetrics**

  ```bash
  cd ssp-ming-publishers && start=$(date -u -v-10M +%Y-%m-%dT%H:%M:%SZ) && end=$(date -u +%Y-%m-%dT%H:%M:%SZ) && VM_URL=http://localhost:8428 scripts/collect.sh "$start" "$end" /tmp/collect-test && ls /tmp/collect-test && head -3 /tmp/collect-test/status-split.csv
  ```

  Expected: exit 0, all seven files exist, `status-split.csv` has rows when the local exchange took traffic in those 10 minutes. The Kubernetes files hold only headers locally (no kube-state-metrics in Compose).

  Then the short-window case (Review Focus 4):

  ```bash
  cd ssp-ming-publishers && now=$(date -u +%Y-%m-%dT%H:%M:%SZ) && VM_URL=http://localhost:8428 scripts/collect.sh "$now" "$now" /tmp/collect-short && grep -i window /tmp/collect-short/summary.md
  ```

  Expected: exit 0, and `summary.md` shows a queried window of exactly 60 s.

  Then unreachable VictoriaMetrics:

  ```bash
  cd ssp-ming-publishers && VM_URL=http://localhost:1 scripts/collect.sh 2026-11-29T10:00:00Z 2026-11-29T10:05:00Z /tmp/collect-x; echo "exit=$?"
  ```

  Expected: the unreachable message and `exit=1`.

- [ ] **Step 5: Update `CLAUDE.md` and `README.md`, then hand the files to the owner**

  Files for review: `scripts/collect.sh`, `CLAUDE.md`, `README.md`.

---

### Task 3: IAM role and Pod Identity association

**Files:**
- Create: `ssp-ming-exchange-terraform/platform/06-argo-workflows.tf`
- Modify: `ssp-ming-exchange-terraform/CLAUDE.md` (the platform file list and the add-ons paragraph), `ssp-ming-exchange-terraform/EKS_Cluster_Learning_Plan_v2.md` (a short entry: Argo Workflows for load runs, decided 29/11/2026)

**Interfaces:**
- Consumes: `local.pod_identity_trust` (`platform/01-lb-controller.tf:6`), `var.cluster_name`, `var.region`.
- Produces: `aws_iam_role.load_run` named `${var.cluster_name}-load-run-workflow`. `aws_eks_pod_identity_association.load_run` for namespace `argo`, service account `load-run`. Output `load_run_workflow_role_arn`.

- [ ] **Step 1: Write the file**

  Policy statements, exactly as the spec's "IAM role for the workflow pods" table. Two scopings are pinned here:
  - `ssm:SendCommand`: two statements. Document `arn:aws:ssm:${var.region}::document/AWS-RunShellScript` without a condition. Instances `arn:aws:ec2:${var.region}:${account}:instance/*` with condition `StringEquals` on `ssm:resourceTag/Name` = `eks-dev-load-generator`.
  - S3: build the bucket name from `data.aws_caller_identity` as `eks-dev-load-reports-${account_id}`. Never read the `load/` state.

  Header comment: why `platform/` (the association needs the cluster), why no `load/` state read, and the namespace and service account it binds.

- [ ] **Step 2: Validate**

  ```bash
  cd ssp-ming-exchange-terraform/platform && terraform fmt -check 06-argo-workflows.tf && terraform init -backend=false -input=false >/dev/null && terraform validate
  ```

  Expected: no `fmt` output and `Success! The configuration is valid.` Delete nothing that `init` creates in `.terraform/`; it's already gitignored there.

- [ ] **Step 3: Update `CLAUDE.md` and the plan, then hand the files to the owner**

  Files for review: `platform/06-argo-workflows.tf`, `CLAUDE.md`, `EKS_Cluster_Learning_Plan_v2.md`. The owner runs `terraform apply` in `platform/` at the next bring-up.

---

### Task 4: Install Argo Workflows as an Argo CD app

**Files:**
- Create: `ssp-ming-exchange-helm/argocd/apps/argo-workflows.yaml`
- Create: `ssp-ming-exchange-helm/platform/argo-workflows/values.yaml`
- Create: `ssp-ming-exchange-helm/platform/argo-workflows/manifests/service-account.yaml`
- Modify: `ssp-ming-exchange-helm/CLAUDE.md` (the add-ons list and the `platform/` layout)

**Interfaces:**
- Consumes: the Pod Identity association from Task 3 (namespace `argo`, service account `load-run`).
- Produces: namespace `argo`, the Argo Workflows controller and server, ServiceAccount `argo/load-run`, and a Role plus RoleBinding that let `load-run` pods report results: `workflowtaskresults` with `create` and `patch` in `argo.argoproj.io`. The server Service name and port, read from `helm template` in step 3, for Task 6.

- [ ] **Step 1: Pick and pin the chart version**

  ```bash
  helm repo add argo https://argoproj.github.io/argo-helm >/dev/null; helm repo update argo >/dev/null; helm search repo argo/argo-workflows --versions | head -5
  ```

  Expected: a table of versions. Use the newest stable one, and record it with the Argo Workflows app version in a comment.

- [ ] **Step 2: Write the Application and the values**

  Copy the three-source shape of `argocd/apps/signoz.yaml`: the upstream chart with `$values/platform/argo-workflows/values.yaml`, this repo as `ref: values`, and this repo's `platform/argo-workflows/manifests`. Destination namespace `argo`, `CreateNamespace=true`, automated with prune and self-heal. No sync-wave annotation (wave 0).

  The values set, with key names confirmed through `helm show values argo/argo-workflows --version <pin>`:
  - server auth mode `server` only;
  - the controller watches only namespace `argo`;
  - no artifact repository, workflow archive off;
  - no Ingress (UI through port-forward only).

- [ ] **Step 3: Check the rendered chart**

  ```bash
  helm template argo-workflows argo/argo-workflows --version <pin> -n argo -f ssp-ming-exchange-helm/platform/argo-workflows/values.yaml > /tmp/argo-wf.yaml && grep -n -E 'auth-mode|namespaced|kind: Service$' /tmp/argo-wf.yaml && grep -n -A3 'kind: Service$' /tmp/argo-wf.yaml | grep -E 'name:|port:'
  ```

  Expected: `--auth-mode=server` (or the chart's equivalent), the controller limited to `argo`, and the server Service name with port `2746`. Record the Service name for Task 6.

- [ ] **Step 4: Write the ServiceAccount and RBAC, then parse every new YAML file**

  ```bash
  cd ssp-ming-exchange-helm && for file in argocd/apps/argo-workflows.yaml platform/argo-workflows/values.yaml platform/argo-workflows/manifests/*.yaml; do python3 -c 'import sys, yaml; list(yaml.safe_load_all(open(sys.argv[1]))); print("ok", sys.argv[1])' "$file"; done
  ```

  Expected: one `ok` line per file.

- [ ] **Step 5: Update `CLAUDE.md`, then hand the files to the owner**

  Files for review: the four files in this task.

---

### Task 5: WorkflowTemplate `load-run`

**Files:**
- Create: `ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml`

**Interfaces:**
- Consumes: ServiceAccount `load-run` (Task 4). `scripts/remote-run.sh` and its `REMOTE_RUN_*` lines (Task 1). `scripts/collect.sh <start> <end> <out-dir>` with `VM_URL`, `RUN_FOLDER`, `PROFILE_FILE` (Task 2). `scripts/alb-metrics.sh <start> <end>` (existing).
- Produces: a WorkflowTemplate named `load-run` in `argo`, with the parameters from the spec's form table: `baseUrl`, `rps`, `rampSeconds`, `steadySeconds`, `rpsMin`, `rpsMax`, `blockSeconds`, `seed`, `gitRef`. Required ones have no value. Optional ones default to `""`, except `gitRef`, which defaults to `main`.

**Structure.** This deviates from the spec's DAG on purpose. Argo doesn't schedule more DAG steps after a **Stop**, so collect moves into the exit handler, which runs on success, failure and Stop alike. That is how "kill, still collect" (the owner's decision) works.

```
entrypoint (dag):  preflight ──► mark-start ──► run
onExit (steps):    cancel-if-running ──► collect   (collect skips when mark-start never ran)
```

| Template | Image | Does | Outputs (exported with `globalName` for the exit handler) |
|---|---|---|---|
| `preflight` | toolbox | Validates the form (Review Focus 1 and 5, the same regexes as Task 1). Prints `aws sts get-caller-identity`. Finds the instance by tag, checks SSM `Online`. Refuses when `pgrep` with the process pattern finds a process (one short `send-command`). Resolves an empty `baseUrl` from `elbv2 describe-load-balancers`, prefix `k8s-edge-shared`. | `instanceId`, `baseUrl` |
| `mark-start` | toolbox | Writes the current UTC time | `startUtc` |
| `run` | toolbox | `send-command` (`AWS-RunShellScript`, `executionTimeout` = ramp + steady + 1,800 s) running as `ec2-user`: clone `~/load-run/ssp-ming-publishers` if missing, `git fetch origin <gitRef>`, `git reset --hard FETCH_HEAD`, then `scripts/remote-run.sh` with `RUN_TIMEOUT_SECONDS` = ramp + steady + 900 s and `RUN_LOG=~/load-run/logs/<workflow-name>.log`. Polls `get-command-invocation` every 30 s. Parses the `REMOTE_RUN_*` lines. | `commandId`, `runFolder`, `endUtc`, `runExit` |
| `cancel-if-running` | toolbox | If `commandId` is set and the invocation is `InProgress`: `cancel-command`, then a `send-command` that runs `pkill` with the process pattern. | none |
| `collect` | toolbox | Skips with a message when `startUtc` is empty. Otherwise clones the repo at `gitRef`, runs `alb-metrics.sh` into `alb.txt` and `collect.sh` with `VM_URL=http://vmsingle-vm.monitoring:8428` (`endUtc` = now when empty). Downloads `profile.txt` from the run folder when present. Uploads to `s3://eks-dev-load-reports-<account>/reports/<runFolder or no-report-{{workflow.name}}>/analysis/`. Prints the S3 path. | none |

Pinned settings: `serviceAccountName: load-run`; the `synchronization` mutex `load-run` (use `mutexes:` or `mutex:` as the installed version's CRD expects); `ttlStrategy.secondsAfterCompletion: 604800` (7 days); `podGC.strategy: OnPodSuccess`; `activeDeadlineSeconds` on `run` = ramp + steady + 2,700 s; the annotation `argocd.argoproj.io/sync-options: SkipDryRunOnMissingResource=true`, so the first sync doesn't fail before the chart's CRDs exist. The toolbox is a pinned `alpine` image. Each script starts with `apk add --no-cache aws-cli jq git curl bash coreutils`. The repo has no image registry, so a custom image is out of scope. Every user value reaches the SSM script only after preflight validated it, and inside single quotes.

- [ ] **Step 1: Write the template**

- [ ] **Step 2: Parse the YAML**

  ```bash
  python3 -c 'import yaml; doc = yaml.safe_load(open("ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml")); print(doc["kind"], [param["name"] for param in doc["spec"]["arguments"]["parameters"]])'
  ```

  Expected: `WorkflowTemplate ['baseUrl', 'rps', 'rampSeconds', 'steadySeconds', 'rpsMin', 'rpsMax', 'blockSeconds', 'seed', 'gitRef']`.

- [ ] **Step 3: Lint when the CLI is available**

  Run `argo lint --offline ssp-ming-exchange-helm/platform/argo-workflows/manifests/load-run.yaml`. Expected: no errors. The CLI is not installed today. If it's still missing, say so and rely on step 4 and Task 7.

- [ ] **Step 4: Check the preflight validation in isolation**

  Copy the preflight's validation block into a scratch script and feed it `http://x;reboot`, `rpsMin=450` without `rpsMax`, `rps=five` and `gitRef='main;id'`. Expected: each is rejected with a message naming the value, and a valid set passes. Delete the scratch script afterwards.

- [ ] **Step 5: Hand the file to the owner**

  Files for review: `load-run.yaml`.

---

### Task 6: UI port-forward

**Files:**
- Modify: `ssp-ming-mcp/ports.json` (`eks` section)
- Modify: `ssp-ming-mcp/CLAUDE.md` (the gotcha that lists the forwarded UIs)

**Interfaces:**
- Consumes: the server Service name and port from Task 4 step 3.
- Produces: the forward `"argo-workflows": { "namespace": "argo", "service": "<from Task 4>", "localPort": 12746, "remotePort": 2746 }`. The UI is at `http://localhost:12746`.

- [ ] **Step 1: Add the entry**

- [ ] **Step 2: Run the tests (a test fails if two entries share a laptop port)**

  ```bash
  cd ssp-ming-mcp && PATH=/opt/homebrew/bin:$PATH npm test
  ```

  Expected: every test passes.

- [ ] **Step 3: Update `CLAUDE.md`, then hand the files to the owner**

  Files for review: `ports.json`, `CLAUDE.md`.

---

### Task 7: Workspace docs and the first EKS run

**Files:**
- Modify: `CLAUDE.md` (workspace root): the publishers row gets its GitHub URL, and Argo Workflows joins the platform add-ons line.

- [ ] **Step 1: Update the workspace `CLAUDE.md`**

- [ ] **Step 2: Owner's bring-up (the owner runs these)**

  1. Commit and push the helm repo and the publishers repo, so Argo CD and the instance can read them.
  2. `terraform apply` in `ssp-ming-exchange-terraform/platform/` (Task 3).
  3. Let the root app sync `argo-workflows`. Check with:

     ```bash
     kubectl -n argo get pods,workflowtemplates
     ```

     Expected: controller and server `Running`, and `load-run` listed.
  4. `kubectl get pods -A --field-selector=status.phase=Pending` shows nothing.
  5. `terraform apply` in `load/` if the instance doesn't exist.

- [ ] **Step 3: Smoke run from the UI**

  Start `ssp-ming-mcp/scripts/eks-port-forward.sh`, open `http://localhost:12746`, submit `load-run` with `rps=5`, `rampSeconds=10`, `steadySeconds=30` and everything else empty. Expected: preflight, mark-start, run, cancel-if-running (no-op) and collect all succeed. `aws s3 ls s3://eks-dev-load-reports-<account>/reports/<run-folder>/analysis/` lists `alb.txt` and the seven `collect.sh` files.

- [ ] **Step 4: Failure without an instance (Review Focus 3)**

  Only when it's convenient: with the `load/` instance stopped or destroyed, submit again. Expected: preflight fails with a message naming the missing or offline instance. collect prints that it skipped because the run never started.

- [ ] **Step 5: Bad form values from the UI (Review Focus 1 and 5)**

  Submit with `baseUrl=http://x;reboot`. Expected: preflight fails naming the value, and no `send-command` with a run appears in the SSM history.

- [ ] **Step 6: Stop mid-run (Review Focus 2)**

  Submit with `steadySeconds=600`. Press **Stop** after the ramp. Expected: the exit handler cancels the command, then a check shows no Gatling process. Check with this command (owner, through the SSM console or a session):

  ```bash
  pgrep -fl 'gatling|sbt-launch' || echo none
  ```

  The analysis lands under `reports/no-report-<workflow-name>/analysis/`.

- [ ] **Step 7: Hand the docs to the owner**

  Files for review: the workspace `CLAUDE.md`.
