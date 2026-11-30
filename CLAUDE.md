# ssp-ming-workflows — what runs on Argo Workflows

Part of the SSP/Exchange workspace (`../CLAUDE.md` is the umbrella; read it for how the repos connect). This repo
holds Argo Workflows **content**: WorkflowTemplates, and the Java toolbox image their steps run. The engine (the
controller, the server, the CRDs) is a platform add-on in `../ssp-ming-exchange-helm` (`argocd/apps/argo-workflows.yaml`).

Working mode: **peer** for the Java code (`toolbox-common/`, `load-run/`, `toolbox-app/`). **Teach** for the image,
CI and the Kubernetes side (`Dockerfile`, `.github/`, the chart, `workflow.yaml`), like the helm and terraform repos.

Split decided 29/11/2026, the way dashboards have `ssp-ming-monitoring`: orchestration is its own concern, apart from
the load generator (`ssp-ming-publishers`) and the platform (`ssp-ming-exchange-helm`). The steps moved from bash in
ConfigMaps to a Java image on 30/11/2026 (the ConfigMap version is the repo's first commit, `fe189bc`, never deployed).
Designs and plans: `docs/superpowers/`, the image in `specs/2026-11-30-java-toolbox-design.md`.

## How it deploys

The deploy flow, from a push to a synced template:

```
git push main (this repo) → .github/workflows/release.yml
  build-push:  docker buildx (runs ./mvnw package, tests included) → ECR eks-dev/workflows-toolbox:0.0.<run>
  bump-config: helm repo argocd/apps/argo-workflow-templates.yaml
                 spec.source.targetRevision = this commit's SHA
                 spec.source.helm.parameters = [image.tag = 0.0.<run>]
→ Argo CD app argo-workflow-templates (wave 1) renders the chart at that SHA with that tag into namespace `argo`
```

- **The pin.** CI pins the commit SHA and the image tag together, so a template and its image always come from one
  commit. A later push to `main` changes nothing in the cluster until its own image is in ECR and its own bump lands.
- **Every push to `main` releases**, docs-only pushes included, like the bidders. The ECR repo is IMMUTABLE, and the
  run number makes each tag unique.
- **A running workflow keeps its template.** Argo stores the template spec at submit time
  (`storedWorkflowTemplateSpec`), so a deploy in the middle of a run doesn't change that run's image.
- **Before the first release** the app has `targetRevision: main` and no parameter. Its render then fails with
  `image.tag is required`. That is expected, and loud on purpose.
- Wave 1, after `argo-workflows` (wave 0) has installed the CRDs and created `argo`. `CreateNamespace=false`.
- Prune is on: a workflow deleted here disappears from the UI.
- CI needs, before its first run: ECR repo `eks-dev/workflows-toolbox` and the OIDC trust
  (`ssp-ming-exchange-terraform/infra/07-ecr.tf`, `08-github-oidc.tf`, `github_repos` in `00-variables.tf`), repo
  variable `AWS_ROLE_ARN`, repo secret `CONFIG_REPO_DEPLOY_KEY`, and its public half as a write deploy key on the helm
  repo. The header of `release.yml` lists them.

### Rollout order (first time)

The owner runs every step. The spec's step 1, the ConfigMap version as the first commit, is done.

2. Create the public GitHub repo `AlexanderMinko/ssp-ming-workflows` and push. Nothing deploys yet.
3. Terraform `infra/`: uncomment the `ssp-ming-workflows` entry in `github_repos` (`00-variables.tf`), fill its repo
   id from the command in the comment there, then `terraform apply`. This creates the ECR repo and the OIDC trust.
4. GitHub: variable `AWS_ROLE_ARN`, secret `CONFIG_REPO_DEPLOY_KEY`, and the matching write deploy key on the helm repo.
5. Push the helm repo's `argocd/apps/argo-workflow-templates.yaml` (`main`, no tag). It shows `image.tag is required`.
6. Push this repo's Java version to `main`. CI builds the image and bumps the app, and Argo CD syncs it.

### After a cluster teardown

`terraform destroy` in `infra/` deletes the ECR repos with their images (`force_delete`). The pinned tag then points at
nothing. After a bring-up, re-run `release.yml` from the Actions tab (`workflow_dispatch`, ref `main`) before the first
load run. It builds a new tag and bumps the pin. The exchange and the bidders need the same.

## Layout

The repo has two halves: a Maven project that builds the image, and a Helm chart that Argo CD renders.

| Path | Holds |
|---|---|
| `pom.xml`, `mvnw`, `.mvn/` | Maven parent: Java 25, pinned library versions (AWS SDK v2 BOM, Jackson, JUnit 5, Mockito, `slf4j-nop`), plugins |
| `toolbox-common/` | shared by every workflow: the `Step` contract, `StateStore` (S3), `SsmCommands`, `AwsClients`, `CallerIdentity` (one STS call per process), `Console`, `Environment`, `StepFailure` |
| `load-run/` | load-run's steps (`PreflightStep`, `RunStep`, `CancelStep`, `CollectStep`), `LoadRunForm`, `RemoteScripts`, `TimeWindow`, `SharedAlb` (finds the shared ALB for preflight and collect), `ReportsBucket` (the bucket name and every load-run key in it), `RunState` (the state file's names and who writes them), and the ported collect (`VictoriaMetrics`, `AnalysisFiles`, `AlbMetrics`) |
| `load-run/.../LoadRunSteps.java` | load-run's step registry: step name → step |
| `toolbox-app/` | `ToolboxMain` (`<workflow> <step>` → step → exit code) and the shade plugin that builds `toolbox-app/target/toolbox.jar` |
| `Dockerfile`, `.dockerignore` | the image (section "The image") |
| `.github/workflows/release.yml` | CI (section "How it deploys") |
| `Chart.yaml`, `values.yaml` | the chart; `values.yaml` holds `image.repository` and an empty `image.tag` |
| `templates/workflow-templates.yaml` | every `workflows/<folder>/workflow.yaml`, emitted as is (`.Files.Get`, so Helm never evaluates Argo's `{{ }}`), with `${TOOLBOX_IMAGE}` replaced by `<image.repository>:<image.tag>` |
| `workflows/load-run/workflow.yaml` | WorkflowTemplate `load-run`: Gatling on the EC2 load generator through SSM, then the analysis into the reports bucket |
| `scripts/check.sh` | the local chart checks (not in the chart) |
| `.helmignore` | keeps everything but `Chart.yaml`, `values.yaml`, `templates/` and `workflows/*/workflow.yaml` out of the chart. A leading `/` anchors a pattern; `target/` is unanchored on purpose, because Helm rejects the 48 MB jar as a chart file |

`.gitignore` keeps `.idea/` (IntelliJ) and `.superpowers/` (agent scratch) out of the public repo.

## Build and test

Run the unit tests from the repo root:

```bash
./mvnw -q verify
```

Expected: no output and exit 0. `-q` hides the surefire summary, so a failure is the only thing printed.

- The tests cover the form cases, the remote-script golden test, the window rule, the state store (fake S3), the SSM
  polling loop, cancel's three paths, the ALB table and each collect file from recorded responses.
- `AwsCallsTest` pins every AWS call each step makes, in order (`CallLedger` reads Mockito's record of the calls on the
  six SDK mocks). A change that adds, drops or reorders a call turns it red: update its expected list on purpose and
  say why in the commit.
- `AnalysisFilesLocalIT` writes the seven collect files from a real VictoriaMetrics, for a `diff -r` against
  `collect.sh`'s output for the same window. It runs only when `-Dlocal.vm.url` is set, and writes to
  `load-run/target/local-collect/`. **It has never run against a real VictoriaMetrics yet** (the owner's open check).

Run the local IT against the Compose VictoriaMetrics:

```bash
./mvnw -q verify -Dlocal.vm.url=http://localhost:8428 \
    -Dlocal.window.start=2026-11-30T10:00:00Z -Dlocal.window.end=2026-11-30T10:10:00Z
```

Expected: exit 0, and seven files in `load-run/target/local-collect/`.

## The image

One image for all workflows: `eks-dev/workflows-toolbox:0.0.<run>`. A step runs
`java -jar /app/toolbox.jar <workflow> <step>`.

- Base `eclipse-temurin:25-jre-alpine`, `linux/amd64` (the nodes are `t3.large`), non-root uid 1001. The jar
  `/app/toolbox.jar` is about 48 MB (the AWS SDK's EC2 model classes dominate), the image about 283 MB.
- `JDK_JAVA_OPTIONS="-XX:+UseSerialGC -XX:MaxRAMPercentage=50"`. Each step is a short, one-threaded CLI, so SerialGC
  has the smallest footprint. Half of the step's 384Mi limit for heap leaves the rest for metaspace, thread stacks and
  the AWS SDK.
- Each step's log ends with `load-run: memory: peak <N> MiB of <M> MiB` on stdout (`, no limit` when there is none).
  `ToolboxMain` reads it from the container's cgroup v2 files `/sys/fs/cgroup/memory.peak` and `memory.max`, after
  the step, on success and failure. Without those files (a laptop, cgroup v1) the line is absent.
- Only the `java` launcher reads `JDK_JAVA_OPTIONS`, so `workflow.yaml` stays free of JVM flags.
- `slf4j-nop` silences the AWS SDK's "no SLF4J binding" warning. SDK debug logs are therefore unavailable.
- The build stage is `FROM --platform=$BUILDPLATFORM`: it runs natively, and only the runtime stage is amd64. Maven
  can't unpack itself under amd64 emulation on an arm64 laptop. This needs BuildKit (`docker buildx`, Docker Desktop's
  default). Tests run in the build stage, so a red test stops the image.
- The image has an `ENTRYPOINT`, for `docker run` only. Each step in `workflow.yaml` still names
  `command: [java, -jar, /app/toolbox.jar]`, because Argo's controller can't read the entrypoint from ECR.

Build and smoke-test the image on the laptop:

```bash
docker build --platform linux/amd64 -t toolbox:local .
docker run --rm --platform linux/amd64 -m 384m toolbox:local load-run nope; echo "exit=$?"
docker run --rm --platform linux/amd64 -m 384m -e RPS=five -e RAMP_SECONDS=1 -e STEADY_SECONDS=1 -e GIT_REF=main \
    toolbox:local load-run preflight; echo "exit=$?"
```

Expected output of the two runs:

```
NOTE: Picked up JDK_JAVA_OPTIONS: -XX:+UseSerialGC -XX:MaxRAMPercentage=50
NOTE: Picked up JDK_JAVA_OPTIONS: -XX:+UseSerialGC -XX:MaxRAMPercentage=50
load-run: ERROR: unknown step 'nope'; steps: preflight, run, cancel, collect
exit=2
NOTE: Picked up JDK_JAVA_OPTIONS: -XX:+UseSerialGC -XX:MaxRAMPercentage=50
NOTE: Picked up JDK_JAVA_OPTIONS: -XX:+UseSerialGC -XX:MaxRAMPercentage=50
load-run: ERROR: RPS 'five' is not a whole number without leading zeros
exit=1
```

The second run fails on the form before any AWS call, so it needs no credentials.

## Step contract

Every step follows these rules. `ToolboxMain` and `Console` handle the output and the exit codes.

- Output: progress lines `load-run: <text>` on stdout, failures `load-run: ERROR: <text>` on stderr.
- Exit `0` on success, `1` on any failure (an uncaught exception too), `2` for an unknown workflow or step.
- Form values reach the container only as environment variables. `command` and `args` in `workflow.yaml` are literals.
- Form validation runs before any AWS call. `StateStore` resolves the bucket (STS) and the key (`WORKFLOW_NAME`)
  lazily, on first use.
- One STS call per step (`CallerIdentity`, shared by the identity line and the bucket name), and one read of the
  state file per step: `StateStore` keeps it in memory and each write is one PUT, with no GET first. That relies on
  one step at a time owning a workflow's state file (preflight, run, then the exit handler's cancel and collect).
  `AwsCallsTest` pins every step's AWS calls in order.

## Adding a workflow

- Create a Maven module `<name>/` with its steps and a registry class like `LoadRunSteps`. Add it to the parent
  `pom.xml` and to `toolbox-app`'s dependencies.
- Add one line to `ToolboxMain.registry()`.
- Create `workflows/<name>/workflow.yaml` (plain Argo YAML). Each step: `image: ${TOOLBOX_IMAGE}`,
  `command: [java, -jar, /app/toolbox.jar]`, `args: [<name>, <step>]`. The chart needs no change.
- Add the workflow and its step names to `known_steps` in `scripts/check.sh`.
- Run `./mvnw -q verify` and `scripts/check.sh`.

## `scripts/check.sh`

Read-only. Run it before every commit. It prints PASS / FAIL / SKIP per check and exits with the number of failures.
Java tests run with `./mvnw verify`, not here.

| Check | Catches |
|---|---|
| renders with a test tag (`--set image.tag=0.0.0-check`) | a chart that doesn't render |
| WorkflowTemplate rendered unchanged apart from `${TOOLBOX_IMAGE}` | Helm mangling the file or Argo's `{{ }}` |
| no `${TOOLBOX_IMAGE}` left | a placeholder the chart didn't replace |
| every container uses the pinned image | a step with a hand-written or stale image |
| `command` is `java -jar /app/toolbox.jar` | a step that relies on the image's entrypoint |
| `args` are the workflow and a known step | a typo in a step name, which would exit 2 |
| no `{{` in `command`, `args`, `source` | a form value templated into a command line |
| render without a tag fails with `image.tag is required` | a chart that would deploy `<repository>:` |
| the helm repo's app: source, wave 1, `CreateNamespace=false`, prune and selfHeal | a wrong wave, namespace or source |
| the helm repo's app is pinned (SHA and one `image.tag`) or not yet released (`main`, no tag) | a hand-edited or half-written pin |

`HELM_REPO_DIR` overrides the helm repo's location (default `../ssp-ming-exchange-helm`). The helm repo checks are
skipped when it isn't there.

## Contract with ssp-ming-publishers

`load-run` depends on these facts in `../ssp-ming-publishers`. Change them only together.

| Fact | Lives in publishers | Used by |
|---|---|---|
| `scripts/remote-run.sh <base-url> <rps> <ramp> <steady> [<rps-min> <rps-max>]`, env `RUN_TIMEOUT_SECONDS`, `RUN_LOG`, `BLOCK_SECONDS`, `SEED` | `scripts/remote-run.sh` | `RemoteScripts` (the SSM script) |
| Last output lines `REMOTE_RUN_FOLDER=` and `REMOTE_RUN_EXIT=` | `scripts/remote-run.sh` | `RunStep` |
| Repo URL, public, cloned at `gitRef` on the instance | GitHub | `RemoteScripts.REPO_URL` |
| Report folder `target/gatling/exchangeloadsimulation-*`, `profile.txt` in it | `scripts/run.sh` | `remote-run.sh`, `CollectStep` |

**Ported copies.** `scripts/collect.sh` and `scripts/alb-metrics.sh` in publishers have Java copies here:
`VictoriaMetrics` and `AnalysisFiles` (the seven `collect.sh` files), `AlbMetrics` (`alb.txt`). The workflow no
longer calls the bash. Publishers keeps it for manual runs. A change to their files, columns or queries on one side
needs the same change on the other. The analysis checklist in the publishers `CLAUDE.md` reads those files.

Other facts the Java code hard-codes: the IAM role and its scope (`ssp-ming-exchange-terraform/platform/06-argo-workflows.tf`),
the instance tag `eks-dev-load-generator` and the ALB prefix `k8s-edge-shared` (`SharedAlb`), ServiceAccount
`load-run` (helm repo `platform/argo-workflows/values.yaml`), and `vmsingle-vm.monitoring:8428` (`VM_URL` in
`workflow.yaml`).

## Gotchas

- **The step names live in two places**: the Java registry (`LoadRunSteps`) and `known_steps` in `scripts/check.sh`.
  Change both.
- **Every step log starts with two `NOTE: Picked up JDK_JAVA_OPTIONS: …` lines on stderr.** The `java` launcher
  prints them whenever the variable is set. They are normal, not an error.
- **The image is pinned per deploy, not per push.** Don't edit `targetRevision` or `image.tag` in the helm repo by
  hand: the next release overwrites them. To roll back, revert in this repo and push.
- **After an `infra/` destroy the pinned image is gone.** Re-run `release.yml` (section "After a cluster teardown").
- **A missing S3 object answers 403, not 404.** The role may `ListBucket` only with the condition
  `s3:prefix = reports/*` (`06-argo-workflows.tf`), and a GET carries no prefix. `StateStore.readIfPresent` therefore
  confirms a 403 with a listing under the key: no such key reads as empty, otherwise the 403 propagates. The state file
  and `CollectStep`'s `profile.txt` both read through it.
- A missing `WORKFLOW_NAME` surfaces as an STS or credentials error first: `StateStore` resolves the bucket before
  the key.
- `SkipDryRunOnMissingResource=true` stays on each WorkflowTemplate: on a fresh cluster both apps can sync close
  together.

## Rules

- **The owner runs `git commit` and `git push`**, and every sync, apply and GitHub setting. Never commit.
- AI-written files need the owner's review before merge. Never suggest skipping it.
- No secrets in git. The workflow's AWS access comes from Pod Identity, CI's from OIDC, never from keys.
- Java style: no single-character identifiers (lambda parameters and loop counters included); braces on every
  `if`/`else`/`for`/`while`; a few meaningful classes, no utility-class sprawl, no status fields. No Spring, no logging
  framework.
- Bash remains only in the SSM script that `RemoteScripts` builds, and in `scripts/check.sh`, which runs under
  macOS bash 3.2.
- Teach mode (image, CI, Kubernetes): explain before generating, the why and the trade-offs, then 1–3 ways to poke it.
- Dates DD/MM/YYYY, metric units.
