# Java toolbox image for ssp-ming-workflows — design

Date: 30/11/2026. Status: approved 30/11/2026, implemented. Replaces the ConfigMap version
(`2026-11-29-argo-workflows-repo-design.md`), which is built but was never pushed or deployed. The load-run workflow's
behaviour stays as designed in `2026-11-29-load-run-workflow-design.md`.

## Intent

The `load-run` step scripts are 337 lines of bash, and `collect.sh` and `alb-metrics.sh` add 297 more. The owner is a
Java developer and can't read or safely change that bash (owner, 30/11/2026). The code is mostly application logic,
not CLI glue: form validation, a state store in S3, a polling loop with a retry cap, cancellation and cleanup. This
design moves that logic into a Java toolbox image that every workflow's steps run. Argo Workflows stays the
orchestrator: the form, the DAG, the exit handler, Stop and the mutex don't change.

This is also the "second approach" the owner planned to learn: a pinned image per run instead of scripts in a
ConfigMap.

## Goals

- A plain Maven project at the root of `ssp-ming-workflows`, without Spring or another framework, so the image stays
  small. Modules: one shared, one per workflow, one that assembles the jar.
- One image `eks-dev/workflows-toolbox:0.0.<run>` for all workflows. A step runs
  `java -jar /app/toolbox.jar <workflow> <step>`.
- The four load-run steps (`preflight`, `run`, `cancel`, `collect`) in Java, with the same behaviour as the bash
  steps, listed under "Behaviour to keep".
- `collect.sh` and `alb-metrics.sh` ported to Java inside the toolbox. The collect step no longer clones
  `ssp-ming-publishers`.
- CI like the bidders': every push to `main` builds and pushes the image, then pins the image tag and this repo's
  commit SHA in the helm repo.
- Form validation and the other logic covered by JUnit tests.

## Non-goals

- Changing `ssp-ming-publishers`. `run.sh`, `remote-run.sh`, `collect.sh` and `alb-metrics.sh` stay as they are.
  The last two remain for manual runs (owner, 30/11/2026).
- A Java entry point for manual runs (`collect` from the laptop with only a start and end time). Possible later.
- `jlink` or a GraalVM native image (option B and C below). A later Dockerfile change, if ever.
- kind (still postponed).
- New load-run features, form fields or IAM rights.

## Anti-goals (a failure even if it works)

- Bash logic hidden somewhere else in the image. Bash remains only in the short script that SSM runs on the EC2
  instance, and that text is built and unit-tested in Java.
- A form value that reaches the instance's shell without passing validation, or a form value placed inside an Argo
  `command`, `args` or `source`. Form values still reach the container only as environment variables.
- A WorkflowTemplate and an image from different commits. The helm repo pins both together.
- Spring, or a framework that makes the image or the startup heavy.
- The ported collect writing different files or columns than `collect.sh`. The analysis checklist in the
  publishers `CLAUDE.md` reads those files.

## Constraints

- Java 25, like the bidders. Maven Wrapper (`./mvnw`) in the repo.
- Java style rules from the workspace `CLAUDE.md`: no single-character identifiers (lambda parameters and loop
  counters included), braces on every `if`/`else`/`for`/`while`. The owner's preference (memory): logic in a few
  meaningful classes, no utility-class sprawl, no status fields.
- The image runs as a non-root user and fits the steps' current memory limit, 384Mi.
- The step pods run as ServiceAccount `load-run` with the existing Pod Identity role `eks-dev-load-run-workflow`. Its
  IAM rights already cover every call the Java code makes (EC2, SSM, S3 `reports/*`, ELB, CloudWatch). No IAM change.
- The nodes are `t3.large`, so the image is `linux/amd64`. The node role already has
  `AmazonEC2ContainerRegistryReadOnly` (`ssp-ming-exchange-terraform/infra/02-iam.tf:48`), so nodes can pull from a new
  ECR repo.
- The owner runs every commit, push, `terraform apply`, sync and GitHub setting. AI-written code needs the owner's
  review before merge.

## Approaches

Decisions in the conversation of 30/11/2026:

| Decision | Options | Chosen | Why |
|---|---|---|---|
| Where the logic lives | Java image / scripts image / Java service replacing Argo Workflows | **Java image** | The owner reads Java. A service would rebuild what Argo gives for free |
| `collect.sh`, `alb-metrics.sh` | A. Java calls them (needs AWS CLI, `jq`, `git` in the image) / **B. port to Java, keep them in publishers** / C. port and delete from publishers | **B** | No CLI tools in the image. Publishers stays as is. Cost: the logic exists twice |
| How a version reaches the cluster | **1. CI pins image tag and commit SHA in the helm repo** / 2. CI commits the tag into this repo | **1** | Template and image always from the same commit. The helm repo stays the record of what runs |
| The ConfigMap version | A. ship first, then replace / **B. go straight to Java** | **B** | One deploy fewer. Cost: the Java version's first EKS run is also the workflow's first run |
| Packaging | **A. fat jar on `eclipse-temurin:25-jre-alpine`** / B. fat jar on a `jlink` runtime / C. GraalVM native image | **A** | Simplest, the bidders' Dockerfile shape without Boot. Size and the ~1–2 s JVM start don't matter for a few runs a week. B is a later Dockerfile-only change. C needs reflection setup and long builds |

## Design

### Repo layout after the change

```
ssp-ming-workflows/
  pom.xml                          # parent: Java 25, dependency versions, plugins
  mvnw, .mvn/
  toolbox-common/                  # shared by every workflow
  load-run/                        # the load-run steps and the ported collect
  toolbox-app/                     # main class, shade plugin → toolbox.jar
  Dockerfile
  .github/workflows/release.yml
  Chart.yaml, values.yaml, .helmignore
  templates/workflow-templates.yaml
  workflows/load-run/workflow.yaml # scripts/ removed
  scripts/check.sh                 # helm render and helm-repo checks only
  CLAUDE.md, README.md, docs/
```

Removed from the uncommitted ConfigMap version: `templates/scripts-configmaps.yaml`, `workflows/load-run/scripts/`,
and the `bash -n` and `validate_form` checks in `scripts/check.sh`. `.helmignore` must also keep the Maven and Docker
files out of the chart.

### Modules

| Module | Holds | Depends on |
|---|---|---|
| `toolbox-common` | The step contract (one interface a step implements), the S3 state store, the AWS client set (SSM, EC2, S3, ELB, CloudWatch, STS), the `load-run:`-style output and failure handling, reading required and optional environment variables | AWS SDK v2 |
| `load-run` | Form validation, preflight, run, cancel, collect, the remote-script builder, the window rule, the VictoriaMetrics queries and file writers, the ALB metrics table | `toolbox-common`, Jackson |
| `toolbox-app` | `main`: reads `<workflow> <step>` from the arguments, finds the step, runs it, exits with its code. Builds `toolbox.jar` with `maven-shade-plugin` | all modules |

A new workflow is a new module plus a line in `toolbox-app`'s step registry and a `workflows/<name>/workflow.yaml`.

Libraries: AWS SDK for Java v2 with the `url-connection-client` HTTP client (not Netty or Apache, to stay small),
the JDK's `java.net.http.HttpClient` for VictoriaMetrics, Jackson for JSON, JUnit 5 and Mockito for tests. No logging
framework: output goes to stdout and stderr, which Argo shows in the step's log.

### Behaviour to keep (from the bash steps)

The Java steps must match these points. The bash in `workflows/load-run/scripts/` (git history after the owner's first
commit, or the scratchpad backup) is the reference.

**Inputs.** The same environment variables as today: `WORKFLOW_NAME`, `BASE_URL`, `RPS`, `RAMP_SECONDS`,
`STEADY_SECONDS`, `RPS_MIN`, `RPS_MAX`, `BLOCK_SECONDS`, `SEED`, `GIT_REF`, `WORKFLOW_STATUS` (collect), `VM_URL`
(collect). Constants: region `eu-central-1`, instance tag `Name=eks-dev-load-generator`, publishers repo URL, ALB name
prefix `k8s-edge-shared`, bucket `eks-dev-load-reports-<account id>` (account id from STS), state key
`reports/load-run-state/<workflow>.env`.

**Form validation** (`validate_form`, run by preflight and again by run):
- `RPS`, `RAMP_SECONDS`, `STEADY_SECONDS` required.
- Every number matches `^(0|[1-9][0-9]*)$`: no leading zeros, no signs, no words.
- `RPS_MIN` and `RPS_MAX` both or neither.
- `BASE_URL` empty, or matches `^https?://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._/-]*)?$`.
- `GIT_REF` matches `^[A-Za-z0-9._][A-Za-z0-9._/-]*$` (so `--upload-pack=x` and `main;id` fail).
- Test cases: the ten from `check.sh` (3 accepted, 7 rejected).

**State file.** `key=value` lines in S3, read and written by each step as soon as a value is known. Keys:
`instanceId`, `baseUrl`, `gitRef`, `startUtc`, `commandId`, `endUtc`, `runFolder`. The run step removes `commandId`,
`endUtc` and `runFolder` before it starts, because an Argo Retry reuses the workflow name. The format stays text, so a
person can read it with `aws s3 cp … -`.

**Preflight:** validate the form; print the AWS identity (STS); find exactly one running instance with the tag (zero
or several → fail with the message the bash gives); check SSM `PingStatus` is `Online`; send the busy check
`pgrep -u ec2-user -fl 'gatling|sbt-launch' || true` (60 s timeout, poll every 3 s) and fail if it prints anything;
resolve an empty `BASE_URL` from the first ALB whose name starts with the prefix; write `instanceId`, `baseUrl`,
`gitRef`.

**Run:** validate again; read `instanceId` and `baseUrl` (fail if missing or the URL doesn't match); build the remote
script; drop the three keys; write `startUtc`; `send-command` with document `AWS-RunShellScript`, comment
`load-run <workflow>` and `executionTimeout` = ramp + steady + 1,800 s; write `commandId` at once; poll every 30 s
until a final status (`Success`, `Failed`, `Cancelled`, `TimedOut`, `Undeliverable`, `Terminated`), counting a failed
API call as `Pending` and failing after 20 failed calls in a row; write `endUtc`; parse the last `REMOTE_RUN_FOLDER=`
and `REMOTE_RUN_EXIT=` lines from the command's output; write `runFolder`; print the last 20 output lines; fail unless
the status is `Success` and the exit is `0`.

**The remote script** stays bash, built by Java from validated values only. It must equal, character for character,
the text in `ssp-ming-exchange-helm/docs/load-run-workflow-4-step-scripts-and-ssm.md` (step 2 of "The run, link by
link") for the same inputs: ramp 180, steady 600, range 450–550, seed 7, `RUN_TIMEOUT_SECONDS` = ramp + steady + 900.
That text is the golden test. `BLOCK_SECONDS` and `SEED` lines appear only when set; the range arguments only when
set.

**Cancel:** nothing to do without `startUtc`, or with `endUtc`; otherwise cancel the SSM command if its status is
`Pending`, `InProgress` or `Delayed`; then, with or without a command id, send the kill script (SIGTERM on
`gatling|sbt-launch|remote-run.sh|scripts/run.sh`, 10 s, SIGKILL on what's left, print what's left, or
`nothing left`; 120 s timeout, poll every 3 s) and print its output.

**Collect:** skip without `startUtc`; the window ends at `endUtc`, or now if it's missing; read `profile.txt` from
`reports/<runFolder>/` if a run folder exists; write the ALB table (`alb.txt`) for the padded window and the
VictoriaMetrics files (below); upload everything to `reports/<runFolder or no-report-<workflow>>/analysis/`; exit 1 if
any part failed, after the upload. The window rule: start rounded down and end rounded up to whole minutes, at least
60 s.

**Ported `alb-metrics.sh`** → `alb.txt`: the same header line, the same eleven columns (`UTC req 2xx elb5xx tgt5xx
connErr avg p99 p99.9 max newConn`), one row per minute (`HH:MM`), response times in whole ms, `-` for a missing value,
a `total` row (sums, `.` for averages and percentiles, the window's max). Same CloudWatch queries: namespace
`AWS/ApplicationELB`, period 60 s, the statistics in `alb-metrics.sh:46–49`. The dimension is the ARN part after
`loadbalancer/`. Columns aligned with spaces; exact spacing may differ from `column -t`.

**Ported `collect.sh`** → the same seven files with the same names, headers and row format: `status-split.csv`,
`pods.csv`, `terminations.txt`, `hpa.csv`, `placement.txt`, `jvm.csv`, `summary.md`. The same PromQL queries
(`collect.sh:113–190`), namespace `production`, `query_range` with a 60 s step over the padded window. A failed query
doesn't stop the others: it gives an empty result and is listed under "## Failed queries" in `summary.md`.
VictoriaMetrics unreachable at the start → the collect part fails (bash: exit 1).

**Output and exit codes.** Progress lines start with `load-run: `; failures with `load-run: ERROR: ` on stderr. Exit
`0` on success, `1` on any failure, `2` for a wrong command line (unknown workflow or step). An uncaught exception
prints its message and exits `1`, never a silent `0`.

### Image

```
FROM eclipse-temurin:25-jdk AS build     # ./mvnw -q package (tests run here)
FROM eclipse-temurin:25-jre-alpine
non-root user, /app/toolbox.jar
ENV JDK_JAVA_OPTIONS="<JVM flags>"
```

No `ENTRYPOINT` is relied on (builder check, my call): when a step has no `command`, Argo must look up the image's
entrypoint in the registry with the controller's own credentials, and the controller has no ECR access. So every
step names `command: [java, -jar, /app/toolbox.jar]` itself. The JVM flags live in the image as `JDK_JAVA_OPTIONS`,
which only the `java` launcher reads (the same choice as the app charts), so `workflow.yaml` stays free of them.

The JVM flags must keep the process inside the 384Mi limit with room for non-heap memory. The builder picks them
(heap percentage and collector) and states why.

### WorkflowTemplate changes

- Each step's container: `image: ${TOOLBOX_IMAGE}`, `command: [java, -jar, /app/toolbox.jar]`,
  `args: [load-run, <step>]`. `command` and `args` are literals, never parameters.
- The `steps` volume and its mount go.
- `env` unchanged, except that collect no longer needs anything for the publishers clone.
- Deadlines, retries, `continueOn`, mutex, TTL and pod GC unchanged. Resources stay at 10m CPU, 128Mi request,
  384Mi limit, unless a measured run shows the JVM needs more.

`${TOOLBOX_IMAGE}` is a plain-text placeholder, not Helm or Argo syntax. `templates/workflow-templates.yaml` replaces it
with `<image.repository>:<image.tag>` from `values.yaml` (Helm's `replace` on the `.Files.Get` text), so the file
stays plain Argo YAML and Helm still never evaluates Argo's `{{ }}`. A render with an empty `image.tag` fails
(`required`), so a missing pin can't deploy `:` or `latest`.

### Deploy flow

```
push to main (ssp-ming-workflows)
  → release.yml build-push: ./mvnw package (tests) → docker build → ECR eks-dev/workflows-toolbox:0.0.<run>
  → release.yml bump-config: helm repo argocd/apps/argo-workflow-templates.yaml
        spec.source.targetRevision = <this commit's SHA>
        spec.source.helm.parameters image.tag = 0.0.<run>
  → Argo CD syncs argo-workflow-templates at that SHA with that tag
```

- `values.yaml` holds `image.repository` (the ECR URL) and an empty `image.tag`.
- Every push to `main` releases, docs-only pushes included, like the bidders. The run number makes each tag unique,
  and the ECR repo is IMMUTABLE.
- A running workflow keeps its template: Argo stores the template spec at submit time (`storedWorkflowTemplateSpec`),
  so a deploy mid-run doesn't change that run's image.

### Infra changes (Terraform, the owner applies)

- `infra/07-ecr.tf`: repo `eks-dev/workflows-toolbox`, IMMUTABLE, like `bidders`, with its output.
- `infra/08-github-oidc.tf`: add `AlexanderMinko/ssp-ming-workflows` to `var.github_repos`, and the new repo's ARN to
  the push policy's `Resource` (line 85).
- GitHub (the owner): repo variable `AWS_ROLE_ARN` and secret `CONFIG_REPO_DEPLOY_KEY` in `ssp-ming-workflows`, as in
  the bidders repo.

### Rollout order (builder check, my call; the owner runs every step)

1. Commit the uncommitted ConfigMap version as the repo's first commit (`git init`, no push needed yet). Git history
   then keeps the bash the Java must match, before the plan deletes `workflows/load-run/scripts/`.
2. Create the public GitHub repo `AlexanderMinko/ssp-ming-workflows` and push. Nothing deploys yet: no CI exists and
   the helm repo's app isn't pushed.
3. Terraform `infra/`: the ECR repo, and the repo in `var.github_repos` in its immutable-ID form
   `<owner>@<owner_id>/<repo>@<repo_id>` (`infra/00-variables.tf:47`, from
   `gh api repos/AlexanderMinko/ssp-ming-workflows/actions/oidc/customization/sub`). It needs step 2's repo.
4. GitHub: variable `AWS_ROLE_ARN`, secret `CONFIG_REPO_DEPLOY_KEY`, and the matching write deploy key on the helm repo.
5. Push the helm repo's `argo-workflow-templates.yaml` (`targetRevision: main`, no tag). Until the first bump the app
   shows a render error from `required` ("image.tag is required"). That is expected, and loud on purpose.
6. Push the Java version to `main`. CI builds the image and bumps the app, and Argo CD syncs it.

### After a cluster teardown (builder check, my call)

The ECR repos live in `infra/` with `force_delete`, so `terraform destroy` there deletes the images, and the pinned
tag points at nothing. Same as the exchange and bidders today: after a bring-up, re-run `release.yml` from the Actions
tab (`workflow_dispatch`) before the first load run. It builds a new tag and bumps the pin. The bring-up notes in the
terraform `CLAUDE.md` get this line for all three images.

### `scripts/check.sh` after the change

Keeps the render checks (adapted: no ConfigMap; the template's image equals the rendered `values.yaml` image;
no `{{` in `command`, `args`, `source`; `command` is exactly `[java, -jar, /app/toolbox.jar]` and `args` are literal
step names) and the helm-repo checks (adapted: the app pins a SHA and an `image.tag` parameter after CI's first bump;
before it, `main` and no tag; the render check sets a test tag). Java tests run with
`./mvnw verify`, not `check.sh`.

### Contract changes

- The contract with publishers shrinks to: `remote-run.sh`'s arguments, environment and output markers; the report
  folder and `profile.txt`; the repo URL.
- `collect.sh` and `alb-metrics.sh` become **ported copies**: a change to their files or queries in publishers needs
  the same change in `load-run`'s Java, and the other way round. Both `CLAUDE.md` files say so.

### Verification

- `./mvnw verify`: the form cases, the remote-script golden test, the window rule, the state store (fake S3), the
  polling loop (fake SSM: final status, 20 failures, a missing invocation), cancel's three paths, the ALB table from a
  recorded CloudWatch response, each collect file from a recorded VictoriaMetrics response.
- Locally, against the Compose VictoriaMetrics (`:8428`): the Java collect and `collect.sh` for the same window give
  the same files (same names, headers, rows; number formatting may differ only where noted).
- `scripts/check.sh`: `failures=0`.
- First EKS run (the owner): the Task 7 smoke tests of the load-run plan, now with the Java image. A 5 rps run
  succeeds and uploads `analysis/`; a bad `baseUrl` fails preflight; a missing instance fails preflight with the
  `terraform apply` hint; Stop mid-run leaves `nothing left` on the instance and still uploads `no-report-…/analysis/`.
  The step logs show the JVM's peak memory below the limit.

### Docs to update

- `ssp-ming-workflows/CLAUDE.md` and `README.md`: the Maven layout, build and test commands, the image, the deploy
  flow, the shrunken contract, the ported-copies rule. Working mode: **peer** for the Java code, **teach** for the
  image, CI and Kubernetes side (like `ssp-ming-monitoring`).
- Workspace `CLAUDE.md`: the repo row (Java toolbox, CI, ECR repo) and the Argo Workflows line.
- `ssp-ming-exchange-helm/CLAUDE.md`: the `argo-workflow-templates` app is now pinned by CI.
- `ssp-ming-exchange-terraform/CLAUDE.md` and the learning plan: the ECR repo and OIDC trust.
- `ssp-ming-publishers/CLAUDE.md`: `collect.sh` and `alb-metrics.sh` have Java copies.
- The walkthrough docs in the helm repo: a note that the steps are now Java.

## Left to the builder

- Package and class names, within "few meaningful classes".
- The step-registry mechanism in `toolbox-app` (a map is enough).
- How the AWS clients are created and injected for tests.
- JVM flags, within the 384Mi limit, with the reason.
- The exact column spacing of `alb.txt` and the placement of `placement.txt`'s two sections, as long as the content
  matches.
- Dependency versions (current stable ones).
