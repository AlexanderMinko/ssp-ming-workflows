# ssp-ming-workflows

Argo Workflows content for the SSP pet project on EKS: WorkflowTemplates as a Helm chart, and the Java toolbox image
their steps run. Argo CD deploys the chart into namespace `argo`. Argo Workflows itself is installed by
`ssp-ming-exchange-helm`.

Today there is one workflow, `load-run`. It starts a Gatling run from `ssp-ming-publishers` on the EC2 load generator
through SSM, then uploads the ALB's and the cluster's view of the run to the reports bucket. Each step runs
`java -jar /app/toolbox.jar load-run <step>` in image `eks-dev/workflows-toolbox`.

## Layout

The repo has these parts:

- `pom.xml`, `toolbox-common/`, `load-run/`, `toolbox-app/`: the Maven project (Java 25, no framework) that builds
  `toolbox.jar`.
- `Dockerfile`: the toolbox image, on `eclipse-temurin:25-jre-alpine`.
- `.github/workflows/release.yml`: CI that builds and pushes the image, then pins it in the helm repo.
- `workflows/<name>/workflow.yaml`: a WorkflowTemplate, plain Argo YAML, with `${TOOLBOX_IMAGE}` as its image.
- `templates/workflow-templates.yaml`: the chart template that emits each `workflow.yaml` with the pinned image.
- `scripts/check.sh`: the local chart checks.
- `docs/superpowers/`: the designs and plans.

## Check before a commit

Run the Java tests and the chart checks from the repo root:

```bash
./mvnw -q verify && scripts/check.sh
```

Expected: no Maven output, one `PASS` line per check, then `failures=0`.

To see what Argo CD will apply, render with a test tag:

```bash
helm template ssp-ming-workflows . -n argo --set image.tag=0.0.0-check
```

Expected: WorkflowTemplate `load-run`, every step on image `…/eks-dev/workflows-toolbox:0.0.0-check`. Without
`--set image.tag`, the render fails with `image.tag is required`.

## How it deploys

Every push to `main` runs `release.yml`. It builds `eks-dev/workflows-toolbox:0.0.<run>` (the Maven tests run inside
the Docker build) and pushes it to ECR. Then it writes this commit's SHA and that tag into the helm repo's
`argocd/apps/argo-workflow-templates.yaml`. Argo CD syncs the templates from that commit with that image. A running
workflow keeps the template it was submitted with.

After an `infra/` teardown and bring-up, the ECR images are gone. Re-run `release.yml` from the Actions tab before
the first load run.

To start `load-run`, open the Argo Workflows UI at `localhost:12746` (through `ssp-ming-mcp/scripts/eks-port-forward.sh`),
pick the template, fill the form and submit. Use Stop, not Terminate: Stop still runs the cleanup and the collection.

## History

The first commit holds a ConfigMap version: bash step scripts mounted from a ConfigMap, never deployed. The Java image
replaced it on 30/11/2026, so the owner can read and change the logic. The project uses both on purpose, to learn both
approaches.
