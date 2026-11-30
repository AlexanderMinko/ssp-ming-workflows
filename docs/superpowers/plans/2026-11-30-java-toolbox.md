# Java toolbox image — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the `load-run` bash steps (and ports of `collect.sh` and `alb-metrics.sh`) with a plain-Java toolbox
image that Argo Workflows runs, built by CI and pinned with the chart's commit in the helm repo.

**Architecture:** A Maven multi-module project at the root of `ssp-ming-workflows` (`toolbox-common`, `load-run`,
`toolbox-app`) builds one shaded `toolbox.jar` on `eclipse-temurin:25-jre-alpine`. Each WorkflowTemplate step runs
`java -jar /app/toolbox.jar load-run <step>`. The chart substitutes the pinned image into `workflow.yaml`; CI pins the
image tag and the commit SHA in the helm repo's `argo-workflow-templates` app.

**Tech Stack:** Java 25, Maven 3.10 (wrapper), AWS SDK for Java v2 (`url-connection-client`), `java.net.http`,
Jackson, JUnit 5, Mockito, `maven-shade-plugin`, Docker, GitHub Actions, Helm, Terraform.

**Spec:** `ssp-ming-workflows/docs/superpowers/specs/2026-11-30-java-toolbox-design.md` (approved 30/11/2026).

## Global Constraints

- Paths are relative to the workspace root `/Users/minko/Java-workspace/learning/AWS_EKS` (not a repo).
- **Precondition:** the owner has committed the ConfigMap version as the first commit of `ssp-ming-workflows`
  (spec "Rollout order" step 1). Check `git -C ssp-ming-workflows log --oneline -1` before Task 1. No commit → stop and
  ask. The bash in that commit is the reference for every "same as bash" rule below.
- The owner runs every commit, push, `terraform` command, sync and GitHub setting. No task changes git state. Each task
  ends with the file list for review. Other repos have unrelated uncommitted work: touch only the files named here.
- Java 25 (`<maven.compiler.release>25</maven.compiler.release>`). groupId `com.ming.workflows`, packages
  `com.ming.workflows.common`, `com.ming.workflows.loadrun`, `com.ming.workflows.app`.
- No Spring, no logging framework. Libraries: AWS SDK v2 BOM with `url-connection-client` (exclude Netty and Apache
  clients), Jackson `databind`, JUnit 5, Mockito. Use the current stable versions and pin them in the parent pom.
- Java style: no single-character identifiers (lambda parameters and loop counters included); braces on every
  `if`/`else`/`for`/`while`; a few meaningful classes, no utility-class sprawl, no status fields.
- Output: progress lines `load-run: <text>` on stdout; failures `load-run: ERROR: <text>` on stderr. Exit `0` success,
  `1` failure (also for any uncaught exception), `2` unknown workflow or step.
- Form values reach the container only as environment variables. `command` and `args` in `workflow.yaml` are literals.
- Image `linux/amd64`, non-root, fits the 384Mi step limit. ECR repo `eks-dev/workflows-toolbox`, URL
  `140023370575.dkr.ecr.eu-central-1.amazonaws.com/eks-dev/workflows-toolbox`.
- Test command for the Java tasks: `./mvnw -q verify` in `ssp-ming-workflows/`. `scripts/check.sh` must end
  `failures=0` after Task 6.

## Review Focus

1. **A Prometheus or CloudWatch response with gaps** (a series missing a minute, a pod that appears mid-window): the
   CSV still has one row per present point, and `alb.txt` prints `-` for the missing cell. Test: Task 5
   `writesMissingMinuteAsDash`, Task 6 `matrixRowsSkipAbsentPoints`.
2. **SSM returns an invocation that doesn't exist yet** (`InvocationDoesNotExistException` right after
   `send-command`): counted as `Pending`, not a failure, and the 20-in-a-row cap resets on success. Test: Task 3
   `waitTreatsMissingInvocationAsPending`, `waitResetsFailureCountAfterSuccess`.
3. **The state file is missing in S3** (first step of a new workflow, `NoSuchKey`): reads as empty, writes create it.
   Test: Task 2 `missingStateFileReadsEmpty`.
4. **The remote run's output is cut at ~24,000 characters or lacks the markers** (sbt crashed early): `runFolder` is
   empty, exit is unknown, the step fails with a clear message and the exit handler still collects. Test: Task 4
   `runFailsWhenMarkersMissing`.
5. **The image is rendered without a pinned tag**: the chart render fails with `image.tag is required` instead of
   deploying `<repo>:`. Test: Task 7 check `render without a tag fails`.

---

### Task 1: Maven skeleton and the step dispatcher

**Files:**
- Create: `ssp-ming-workflows/pom.xml` (parent, `packaging pom`, modules `toolbox-common`, `load-run`, `toolbox-app`,
  dependency management, Surefire and shade versions)
- Create: `ssp-ming-workflows/mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties` (copy from `ssp-ming-bidders`)
- Create: `toolbox-common/pom.xml`, `load-run/pom.xml`, `toolbox-app/pom.xml`
- Create: `toolbox-common/src/main/java/com/ming/workflows/common/{Step.java,StepFailure.java,Console.java,Environment.java}`
- Create: `toolbox-app/src/main/java/com/ming/workflows/app/ToolboxMain.java`
- Test: `toolbox-common/src/test/java/com/ming/workflows/common/EnvironmentTest.java`,
  `toolbox-app/src/test/java/com/ming/workflows/app/ToolboxMainTest.java`
- Modify: `ssp-ming-workflows/.gitignore` (add `target/`)

**Interfaces:**
- Produces:
  - `interface Step { void run() throws Exception; }`
  - `class StepFailure extends RuntimeException` — a planned failure; its message is printed as is.
  - `final class Console(String prefix, PrintStream out, PrintStream err)` with `void say(String text)` →
    `<prefix>: <text>` on out, `void error(String text)` → `<prefix>: ERROR: <text>` on err.
  - `final class Environment(Map<String, String> variables)` with `String required(String name)` (throws
    `StepFailure("<NAME> is required")` when unset or empty), `String optional(String name)` ("" when unset).
  - `ToolboxMain.run(List<String> arguments, Map<String, Map<String, Supplier<Step>>> registry, PrintStream out,
    PrintStream err) → int` and `main(String[])` calling `System.exit(run(...))` with the real registry
    (filled in Task 7; until then `load-run` maps to an empty step map).

- [ ] **Step 1: Write the failing tests**

```java
// EnvironmentTest
@Test void requiredReturnsTheValue()      // Map.of("RPS","5") → required("RPS") == "5"
@Test void requiredFailsWhenMissing()     // assertThrows(StepFailure.class) with message "RPS is required"
@Test void requiredFailsWhenEmpty()       // Map.of("RPS","") → StepFailure "RPS is required"
@Test void optionalIsEmptyWhenMissing()   // optional("SEED") == ""

// ToolboxMainTest — registry: "demo" → {"ok": () -> () -> {}, "fails": () -> () -> { throw new StepFailure("boom"); },
//                                       "crashes": () -> () -> { throw new IllegalStateException("bug"); }}
@Test void runsTheStepAndExitsZero()          // ["demo","ok"] → 0
@Test void stepFailureExitsOneWithMessage()   // ["demo","fails"] → 1, err contains "demo: ERROR: boom"
@Test void unexpectedExceptionExitsOne()      // ["demo","crashes"] → 1, err contains "IllegalStateException" and "bug"
@Test void unknownWorkflowExitsTwo()          // ["nope","ok"] → 2, err contains "usage: toolbox <workflow> <step>"
@Test void unknownStepExitsTwo()              // ["demo","nope"] → 2, err lists "fails, ok, crashes" in any order
@Test void wrongArgumentCountExitsTwo()       // [] and ["demo"] → 2
```

- [ ] **Step 2: Run and watch them fail**

Run: `cd ssp-ming-workflows && ./mvnw -q verify`
Expected: compilation fails (classes don't exist).

- [ ] **Step 3: Implement the poms and the four common classes and `ToolboxMain`**

The `Console` prefix in `ToolboxMain` is the workflow name. `toolbox-app`'s pom shades all modules into
`toolbox-app/target/toolbox.jar` (`finalName toolbox`, `Main-Class com.ming.workflows.app.ToolboxMain`,
`ServicesResourceTransformer` so the AWS SDK's service files merge).

- [ ] **Step 4: Run the tests**

Run: `./mvnw -q verify && ls toolbox-app/target/toolbox.jar && java -jar toolbox-app/target/toolbox.jar; echo "exit=$?"`
Expected: tests pass; the jar exists; the last command prints the usage line and `exit=2`.

- [ ] **Step 5: Hand the files to the owner**

---

### Task 2: AWS clients, S3 state store, SSM command helper

**Files:**
- Create: `toolbox-common/src/main/java/com/ming/workflows/common/{AwsClients.java,StateStore.java,SsmCommands.java}`
- Test: `toolbox-common/src/test/java/com/ming/workflows/common/{StateStoreTest.java,SsmCommandsTest.java}`

**Interfaces:**
- Consumes: `StepFailure`, `Console` (Task 1).
- Produces:
  - `record AwsClients(SsmClient ssm, Ec2Client ec2, S3Client s3, ElasticLoadBalancingV2Client elb,
    CloudWatchClient cloudWatch, StsClient sts)` with `static AwsClients create()` (region `eu-central-1`,
    `UrlConnectionHttpClient`, default credentials chain = Pod Identity in the cluster).
  - `final class StateStore(S3Client s3, String bucket, String key)`: `String get(String name)` ("" when unset),
    `void put(String name, String value)`, `void drop(String... names)`. Each call reads the object first and writes the
    whole file back, format `name=value\n` per line, last value wins on read. Content type `text/plain`.
  - `static String StateStore.bucketFor(StsClient sts)` → `eks-dev-load-reports-<account id>`;
    `static String StateStore.keyFor(String workflowName)` → `reports/load-run-state/<workflowName>.env`.
  - `interface Sleeper { void sleep(Duration duration) throws InterruptedException; }` (nested in `SsmCommands`).
  - `final class SsmCommands(SsmClient ssm, Sleeper sleeper)`:
    `String send(String instanceId, String script, long timeoutSeconds, String comment)` (document
    `AWS-RunShellScript`, parameters `commands=[script]`, `executionTimeout=[timeoutSeconds]`, returns the command id);
    `CommandResult waitFor(String commandId, String instanceId, Duration pollInterval)`;
    `String status(String commandId, String instanceId)` (`"Unknown"` on any SDK error);
    `void cancel(String commandId, String instanceId)`.
  - `record CommandResult(String status, String output)`; final statuses: `Success`, `Failed`, `Cancelled`,
    `TimedOut`, `Undeliverable`, `Terminated`.

- [ ] **Step 1: Write the failing tests** (Mockito mocks of `S3Client` and `SsmClient`)

```java
// StateStoreTest
@Test void missingStateFileReadsEmpty()        // getObjectAsBytes throws NoSuchKeyException → get("startUtc") == ""
@Test void putAppendsAndReplaces()             // stored "a=1\nb=2\n", put("a","3") → written body "b=2\na=3\n"
@Test void dropRemovesOnlyTheNamedKeys()       // stored "commandId=x\nendUtc=y\ninstanceId=i\n", drop("commandId","endUtc") → "instanceId=i\n"
@Test void lastValueWinsOnRead()               // stored "a=1\na=2\n" → get("a") == "2"
@Test void valueMayContainEquals()             // put("baseUrl","http://h/?x=1") then get → "http://h/?x=1"
@Test void bucketAndKeyNames()                 // account "123" → "eks-dev-load-reports-123"; keyFor("load-run-ab") → "reports/load-run-state/load-run-ab.env"

// SsmCommandsTest (the Sleeper records requested durations and never sleeps)
@Test void sendUsesRunShellScriptWithTimeoutAndComment()   // captured SendCommandRequest: documentName, parameters, comment
@Test void waitReturnsFinalStatusAndOutput()               // InProgress, InProgress, Success("out") → CommandResult("Success","out"); slept twice for the poll interval
@Test void waitTreatsMissingInvocationAsPending()          // InvocationDoesNotExistException, then Success → Success
@Test void waitFailsAfterTwentyFailedCallsInARow()          // 20 × SdkException → StepFailure containing "failed 20 times in a row"
@Test void waitResetsFailureCountAfterSuccess()            // 19 failures, InProgress, 19 failures, Success → Success
@Test void statusIsUnknownOnError()                        // SdkException → "Unknown"
```

- [ ] **Step 2: Run and watch them fail**

Run: `./mvnw -q verify`
Expected: compilation fails.

- [ ] **Step 3: Implement `AwsClients`, `StateStore`, `SsmCommands`**

`waitFor` reads `status` and `standardOutputContent` from `GetCommandInvocation`; after a final status it returns the
output from that same response (empty string when null).

- [ ] **Step 4: Run the tests**

Run: `./mvnw -q verify`
Expected: all pass.

- [ ] **Step 5: Hand the files to the owner**

---

### Task 3: Form validation, the window rule, the remote scripts

**Files:**
- Create: `load-run/src/main/java/com/ming/workflows/loadrun/{LoadRunForm.java,TimeWindow.java,RemoteScripts.java}`
- Test: `load-run/src/test/java/com/ming/workflows/loadrun/{LoadRunFormTest.java,TimeWindowTest.java,RemoteScriptsTest.java}`

**Interfaces:**
- Consumes: `Environment`, `StepFailure` (Task 1).
- Produces:
  - `record LoadRunForm(String baseUrl, int rps, int rampSeconds, int steadySeconds, String rpsMin, String rpsMax,
    String blockSeconds, String seed, String gitRef)` with `static LoadRunForm from(Environment environment)` that
    validates (spec "Form validation") and throws `StepFailure` with the bash messages, for example
    `STEADY_SECONDS '07200' is not a whole number without leading zeros`, `rpsMin and rpsMax come together: give both
    or neither`, `baseUrl 'http://x;reboot' is not a plain http(s) URL`, `gitRef 'main;id' is not a branch or tag
    name`. Optional numbers stay strings ("" when unset). Also `static final Pattern URL_PATTERN`.
  - `record TimeWindow(Instant start, Instant end)` with `TimeWindow padded()` (start down, end up to whole minutes,
    at least 60 s), `long seconds()`, and `static Instant parseUtc(String text)` / `String TimeWindow.format(Instant)`
    → `2026-11-23T22:50:00Z`.
  - `final class RemoteScripts` with `static String run(LoadRunForm form, String baseUrl, String workflowName)`,
    `static String busyCheck()`, `static String killLeftovers()`, and the constants
    `PROCESS_PATTERN = "gatling|sbt-launch"`, `KILL_PATTERN = "gatling|sbt-launch|remote-run.sh|scripts/run.sh"`,
    `REPO_URL = "https://github.com/AlexanderMinko/ssp-ming-publishers.git"`.
  - `static long RemoteScripts.runTimeoutSeconds(LoadRunForm)` = ramp + steady + 900,
    `static long RemoteScripts.executionTimeoutSeconds(LoadRunForm)` = ramp + steady + 1,800.

- [ ] **Step 1: Write the failing tests**

```java
// LoadRunFormTest — the ten cases from the ConfigMap version's check.sh
@Test void acceptsMinimalForm()     // RPS=5 RAMP_SECONDS=10 STEADY_SECONDS=30 GIT_REF=main
@Test void acceptsFullForm()        // BASE_URL=http://k8s-edge-shared-1.eu-central-1.elb.amazonaws.com RPS=500 RAMP_SECONDS=180 STEADY_SECONDS=600 RPS_MIN=450 RPS_MAX=550 BLOCK_SECONDS=30 SEED=7 GIT_REF=feature/x
@Test void acceptsZeroRamp()        // RAMP_SECONDS=0
@ParameterizedTest void rejects(...) // http://x;reboot | RPS_MIN=450 alone | STEADY_SECONDS=07200 | RPS=five | GIT_REF=main;id | GIT_REF=--upload-pack=x | RPS missing
// each asserts StepFailure and the message fragment naming the field

// TimeWindowTest
@Test void padsToWholeMinutes()     // 22:50:17 → 22:53:02 gives 22:50:00 → 22:54:00
@Test void atLeastOneMinute()       // 22:50:00 → 22:50:00 gives 22:50:00 → 22:51:00
@Test void exactMinutesStay()       // 22:50:00 → 22:52:00 unchanged

// RemoteScriptsTest
@Test void runScriptMatchesTheWalkthrough()
// form ramp 180, steady 600, RPS 500, RPS_MIN 450, RPS_MAX 550, SEED 7, GIT_REF main, base URL
// http://k8s-edge-shared-1.elb.amazonaws.com, workflow load-run-x7k2p → equals, character for character, the block in
// ssp-ming-exchange-helm/docs/load-run-workflow-4-step-scripts-and-ssm.md lines 35–48 without the 3-space indent,
// with a trailing newline after AS_EC2_USER. Paste it into the test as a text block.
@Test void runScriptWithoutOptionalValues()   // no range, no BLOCK_SECONDS, no SEED: no export lines for them, args end at "<steady>"
@Test void runScriptWithBlockSeconds()        // BLOCK_SECONDS=30 → "export BLOCK_SECONDS=30" before SEED's line
@Test void killScriptMatchesBash()            // equals step-cancel.sh's kill_script text with KILL_PATTERN filled in
@Test void timeouts()                          // ramp 180 steady 600 → run 1680, execution 2580
```

- [ ] **Step 2: Run and watch them fail**

Run: `./mvnw -q verify`
Expected: compilation fails.

- [ ] **Step 3: Implement the three classes**

`RemoteScripts.run` builds the same text as `step-run.sh`'s heredoc: the outer `sudo -iu ec2-user bash <<'AS_EC2_USER'`,
`set -euo pipefail`, the clone/fetch/reset lines with `GIT_REF` in single quotes, `export RUN_TIMEOUT_SECONDS`,
`export RUN_LOG="$HOME/load-run/logs/<workflow>.log"`, then `export BLOCK_SECONDS` and `export SEED` when set, then
`scripts/remote-run.sh '<baseUrl>' <rps> <ramp> <steady>[ <rpsMin> <rpsMax>]`, then `AS_EC2_USER`.

- [ ] **Step 4: Run the tests**

Run: `./mvnw -q verify`
Expected: all pass.

- [ ] **Step 5: Hand the files to the owner**

---

### Task 4: The preflight, run and cancel steps

**Files:**
- Create: `load-run/src/main/java/com/ming/workflows/loadrun/{LoadRunContext.java,PreflightStep.java,RunStep.java,CancelStep.java}`
- Test: `load-run/src/test/java/com/ming/workflows/loadrun/{PreflightStepTest.java,RunStepTest.java,CancelStepTest.java}`

**Interfaces:**
- Consumes: `Step`, `StepFailure`, `Console`, `Environment` (Task 1); `AwsClients`, `StateStore`, `SsmCommands`
  (Task 2); `LoadRunForm`, `RemoteScripts`, `TimeWindow` (Task 3).
- Produces:
  - `record LoadRunContext(Environment environment, AwsClients clients, StateStore state, SsmCommands commands,
    Console console, Clock clock)` with `static LoadRunContext create(Environment environment, Console console)` (real
    clients, state at `bucketFor(sts)` / `keyFor(WORKFLOW_NAME)`, a sleeping `Sleeper`, `Clock.systemUTC()`).
  - `PreflightStep(LoadRunContext)`, `RunStep(LoadRunContext)`, `CancelStep(LoadRunContext)`, each `implements Step`.
  - Constants: instance tag `Name=eks-dev-load-generator`, ALB prefix `k8s-edge-shared`.

- [ ] **Step 1: Write the failing tests** (Mockito mocks for `Ec2Client`, `SsmClient`, `S3Client`,
  `ElasticLoadBalancingV2Client`, `StsClient`; an in-memory `StateStore` subclass or a mocked S3 that keeps the body;
  a fixed `Clock` at `2026-11-30T10:00:00Z`)

```java
// PreflightStepTest
@Test void writesInstanceBaseUrlAndGitRef()          // one running instance i-1, Online, busy check prints "" → state instanceId=i-1, baseUrl=<given>, gitRef=main
@Test void resolvesEmptyBaseUrlFromAlb()             // ALBs "other", "k8s-edge-shared-1" (DNS d.elb) → baseUrl http://d.elb
@Test void failsWithoutInstance()                    // zero instances → StepFailure containing "terraform apply in ssp-ming-exchange-terraform/load/"
@Test void failsWithTwoInstances()                   // StepFailure containing "more than one running instance"
@Test void failsWhenNotOnline()                      // PingStatus ConnectionLost → StepFailure containing "not Online"
@Test void failsWhenBusy()                           // busy-check output "123 java gatling" → StepFailure containing "already runs"
@Test void failsWithoutAlbWhenBaseUrlEmpty()         // no matching ALB → StepFailure containing "Is the cluster up?"
@Test void invalidFormFailsBeforeAnyAwsCall()        // RPS=five → StepFailure; verifyNoInteractions(ec2, ssm)

// RunStepTest
@Test void dropsOldKeysThenWritesStartCommandEndAndFolder()   // state had commandId/endUtc/runFolder from a retry; final state: startUtc, commandId=c-1, endUtc, runFolder=exchangeloadsimulation-1
@Test void writesCommandIdBeforeWaiting()                      // InOrder: put("commandId") before the first GetCommandInvocation
@Test void sendsExecutionTimeoutAndComment()                   // ramp 180 steady 600 → executionTimeout 2580, comment "load-run load-run-x7k2p"
@Test void runFailsWhenRemoteExitNonZero()                     // Success + REMOTE_RUN_EXIT=1 → StepFailure; endUtc still written
@Test void runFailsWhenMarkersMissing()                        // Failed, no marker lines → StepFailure; runFolder written as ""
@Test void usesTheLastMarkerLines()                            // two REMOTE_RUN_FOLDER lines → the last one
@Test void failsWhenPreflightLeftNoInstance()                  // empty state → StepFailure containing "preflight left no instance id"

// CancelStepTest
@Test void nothingWithoutStart()                     // no startUtc → no SSM call
@Test void nothingWhenEnded()                        // startUtc and endUtc → no SSM call
@Test void cancelsRunningCommandThenKillsLeftovers()  // status InProgress → CancelCommand, then send(kill script, 120 s)
@Test void killsByNameWithoutCommandId()             // startUtc only → no CancelCommand, kill script sent
@Test void doesNotCancelFinishedCommand()            // status Success → no CancelCommand, kill script still sent
```

- [ ] **Step 2: Run and watch them fail**

Run: `./mvnw -q verify`
Expected: compilation fails.

- [ ] **Step 3: Implement the context and the three steps**

Follow the spec's "Behaviour to keep" for each step: preflight polls the busy check every 3 s with a 60 s timeout;
run polls every 30 s and prints the last 20 output lines; cancel cancels only `Pending`, `InProgress`, `Delayed`, polls
the kill script every 3 s and prints its output. Run validates the stored `baseUrl` against `LoadRunForm.URL_PATTERN`.

- [ ] **Step 4: Run the tests**

Run: `./mvnw -q verify`
Expected: all pass.

- [ ] **Step 5: Hand the files to the owner**

---

### Task 5: The ALB metrics table (port of `alb-metrics.sh`)

**Files:**
- Create: `load-run/src/main/java/com/ming/workflows/loadrun/AlbMetrics.java`
- Test: `load-run/src/test/java/com/ming/workflows/loadrun/AlbMetricsTest.java`

**Interfaces:**
- Consumes: `AwsClients`, `StepFailure`, `TimeWindow`.
- Produces: `final class AlbMetrics(ElasticLoadBalancingV2Client elb, CloudWatchClient cloudWatch)` with
  `String dimension()` (the first ALB whose name starts with `k8s-edge-shared`; the ARN part after `loadbalancer/`;
  `StepFailure` when none) and `String table(String dimension, TimeWindow window)`.

The table (spec "Ported `alb-metrics.sh`"): first line
`ALB <dimension>, <start> → <end> (UTC, per minute; response times in ms)`; then rows, left-aligned, columns separated
by two spaces, no trailing spaces. Header `UTC req 2xx elb5xx tgt5xx connErr avg p99 p99.9 max newConn`. One row per
timestamp present in any series, sorted, `HH:MM` UTC. Counts rounded to whole numbers; `avg`, `p99`, `p99.9`, `max` are
seconds × 1,000 rounded (half up); `-` for a missing value. Last row `total`: sums of the count columns, `.` for avg,
p99 and p99.9, the window's largest `max` in ms (`-` when none). Queries: namespace `AWS/ApplicationELB`, dimension
`LoadBalancer`, period 60; ids and statistics `req RequestCount Sum`, `tgt2xx HTTPCode_Target_2XX_Count Sum`,
`elb5xx HTTPCode_ELB_5XX_Count Sum`, `tgt5xx HTTPCode_Target_5XX_Count Sum`, `connerr TargetConnectionErrorCount Sum`,
`avg TargetResponseTime Average`, `p99 TargetResponseTime p99`, `p999 TargetResponseTime p99.9`,
`max TargetResponseTime Maximum`, `newconn NewConnectionCount Sum`. Follow `NextToken` until it is null.

- [ ] **Step 1: Write the failing tests**

```java
@Test void dimensionIsTheArnTail()        // arn:aws:elasticloadbalancing:eu-central-1:1:loadbalancer/app/k8s-edge-shared-x/abc → "app/k8s-edge-shared-x/abc"
@Test void failsWithoutAlb()              // StepFailure containing "no ALB named k8s-edge-shared"
@Test void buildsTheTable()               // two minutes 22:50 and 22:51, every series filled: exact expected text, totals included
@Test void writesMissingMinuteAsDash()    // p99 missing at 22:51 → "-" in that cell only
@Test void convertsSecondsToMilliseconds() // avg 0.0125 → "13"; max 1.3694 → "1369"
@Test void requestsAllTenQueries()        // captured GetMetricDataRequest has the ten ids, period 60, the padded window
@Test void followsNextToken()             // two pages merge into one table
```

- [ ] **Step 2: Run and watch them fail** — Run: `./mvnw -q verify`. Expected: compilation fails.

- [ ] **Step 3: Implement `AlbMetrics`**

- [ ] **Step 4: Run the tests** — Run: `./mvnw -q verify`. Expected: all pass.

- [ ] **Step 5: Hand the files to the owner**

---

### Task 6: The VictoriaMetrics files (port of `collect.sh`) and the collect step

**Files:**
- Create: `load-run/src/main/java/com/ming/workflows/loadrun/{VictoriaMetrics.java,AnalysisFiles.java,CollectStep.java}`
- Test: `load-run/src/test/java/com/ming/workflows/loadrun/{VictoriaMetricsTest.java,AnalysisFilesTest.java,CollectStepTest.java,AnalysisFilesLocalIT.java}`
- Modify: `load-run/pom.xml` (Failsafe runs `*LocalIT` only with `-Dlocal.vm.url=…`; skipped otherwise)

**Interfaces:**
- Consumes: Tasks 1–3 and `AlbMetrics` (Task 5).
- Produces:
  - `final class VictoriaMetrics(URI baseUrl, HttpClient http, TimeWindow window)`: `boolean reachable()` (`/api/v1/query`
    `query=1`, 10 s); `JsonNode range(String query)` (`/api/v1/query_range`, `start`/`end` epoch seconds of the
    window, `step=60`, 30 s); `JsonNode atEnd(String query)` (`/api/v1/query`, `time=<end>`); on any failure both
    return the empty result `{"data":{"result":[]}}` and record the query; `List<String> failedQueries()`.
  - `final class AnalysisFiles(VictoriaMetrics metrics, TimeWindow given, TimeWindow queried, String vmUrl,
    String runFolder, String profileText)` with `void writeTo(Path directory)` writing the seven files.
  - `CollectStep(LoadRunContext context, VictoriaMetrics.Factory metricsFactory, AlbMetrics albMetrics)`
    `implements Step`, where `VictoriaMetrics.Factory` is `VictoriaMetrics create(TimeWindow window)` (so tests use
    a local `HttpServer`).

File formats, matching `collect.sh` (reference: `ssp-ming-publishers/scripts/collect.sh:113–222`):
- CSV rows as `jq @csv` writes them: **every field in double quotes**, an inner `"` doubled, comma-separated,
  `\n` line ends. Header lines are not quoted. Row fields: `minute_utc` (the point's epoch floored, formatted
  `2026-11-23T22:50:00Z`), the label values in the given order (`""` when absent), the metric name when given, the
  value string exactly as VictoriaMetrics returned it.
- `status-split.csv`, `pods.csv`, `hpa.csv`, `jvm.csv`: the headers and queries at `collect.sh:113–134,149–156,172–180`.
  `pods.csv`'s selector is `namespace="production", container!="", container!="POD"`.
- `terminations.txt`, `placement.txt`, `summary.md`: the exact lines at `collect.sh:136–147,158–170,182–212`.
  Restart counts are rounded to whole numbers; `placement.txt`'s pod lines are unique and sorted; `summary.md` counts
  each file's lines as `wc -l` does (newline characters) and lists failed queries as ``- `<query>` ``.
- The queried window is the padded given window (`TimeWindow.padded()`).

Collect step (spec "Collect"): reads state; no `startUtc` → `nothing to collect` and exit 0; end = `endUtc` or now;
`profile.txt` from `reports/<runFolder>/profile.txt` when `runFolder` is set (missing object → no profile);
`alb.txt` from `AlbMetrics.table(dimension(), window.padded())`, or `ALB metrics failed: <message>` in `alb.txt` and a
failure mark; VictoriaMetrics unreachable → `VictoriaMetrics at <url> unreachable` printed, no VM files, failure mark;
uploads every file in the temp directory to `reports/<runFolder or no-report-<workflow>>/analysis/<file>`; prints
`analysis: s3://<bucket>/reports/<prefix>/analysis/ (window <start> → <end>, workflow status <WORKFLOW_STATUS>)`;
throws `StepFailure` after the upload when a failure mark is set.

- [ ] **Step 1: Write the failing tests** (`AnalysisFilesTest` serves canned JSON from a `com.sun.net.httpserver.HttpServer`
  keyed by the `query` parameter)

```java
// VictoriaMetricsTest
@Test void rangeSendsWindowAndStep()        // window 2026-11-30T10:00:00Z → 10:04:00Z: server sees start=1796032800 end=1796033040 step=60 and the query
@Test void failedQueryReturnsEmptyAndIsRecorded() // HTTP 422 → empty result, failedQueries() == [query]
@Test void unreachableIsFalse()              // closed port → reachable() == false

// AnalysisFilesTest
@Test void statusSplitRows()                // one series {status:"200"} with two points → header + "\"2026-11-30T10:00:00Z\",\"200\",\"118\"" lines
@Test void matrixRowsSkipAbsentPoints()     // series A has 10:00 and 10:01, series B only 10:01 → three rows, no empty filler
@Test void podsUsesFiveMetricsInOrder()     // rows grouped cpu_cores, cpu_throttled_share, working_set_mib, memory_limit_mib, restarts
@Test void quotesInnerQuotes()              // label value a"b → "a""b"
@Test void terminationsText()               // restart value "2.0" → "  exchange-1 / exchange: 2 restart(s)"; reason line with "first seen 2026-11-30T10:00:00Z"
@Test void placementSortsUniquePods()       // duplicate pod→node pairs once, sorted
@Test void summaryListsFilesProfileAndFailedQueries() // line counts, 4-space-indented profile, "## Failed queries" only when any failed
@Test void summaryWithoutProfile()          // "No profile.txt (the run wrote no report, or none was given)."

// CollectStepTest
@Test void skipsWithoutStart()
@Test void stoppedRunUsesNowAndNoReportPrefix()   // no endUtc, no runFolder → window end = clock, prefix no-report-load-run-x
@Test void uploadsAllFilesUnderRunFolder()        // runFolder r1 → keys reports/r1/analysis/{alb.txt,status-split.csv,...,summary.md}
@Test void albFailureStillUploadsThenFails()      // AlbMetrics throws → alb.txt contains "ALB metrics failed", other files uploaded, StepFailure
@Test void unreachableVictoriaMetricsUploadsAlbThenFails()

// AnalysisFilesLocalIT (only with -Dlocal.vm.url): writes the seven files for -Dlocal.window.start/-Dlocal.window.end into target/local-collect/
```

- [ ] **Step 2: Run and watch them fail** — Run: `./mvnw -q verify`. Expected: compilation fails.

- [ ] **Step 3: Implement `VictoriaMetrics`, `AnalysisFiles`, `CollectStep`**

- [ ] **Step 4: Run the tests** — Run: `./mvnw -q verify`. Expected: all pass, the local IT skipped.

- [ ] **Step 5: Compare with `collect.sh` against the local Compose VictoriaMetrics** (only if it is running:
  `curl -sf http://localhost:8428/api/v1/query?query=1`; otherwise record "not compared" in the ledger)

```bash
VM_URL=http://localhost:8428 ssp-ming-publishers/scripts/collect.sh <start> <end> /tmp/collect-bash
cd ssp-ming-workflows && ./mvnw -q verify -Dlocal.vm.url=http://localhost:8428 -Dlocal.window.start=<start> -Dlocal.window.end=<end>
diff -r /tmp/collect-bash load-run/target/local-collect
```

Use a window of the last 10 minutes, whole minutes, written in the scratchpad instead of `/tmp`. Expected: only
`summary.md`'s "VictoriaMetrics:" line may differ. Any other difference is a bug in the port.

- [ ] **Step 6: Hand the files to the owner**

---

### Task 7: Image, step registry, WorkflowTemplate, chart and `check.sh`

**Files:**
- Create: `ssp-ming-workflows/Dockerfile`, `ssp-ming-workflows/.dockerignore` (`target/`, `.git/`, `docs/`, `workflows/`,
  `templates/`, `scripts/`)
- Create: `load-run/src/main/java/com/ming/workflows/loadrun/LoadRunSteps.java`
  (`static Map<String, Supplier<Step>> steps(Environment, Console)` → `preflight`, `run`, `cancel`, `collect`)
- Modify: `toolbox-app/.../ToolboxMain.java` (registry `load-run` → `LoadRunSteps.steps`)
- Modify: `workflows/load-run/workflow.yaml` (four containers, volumes, header comment)
- Modify: `templates/workflow-templates.yaml` (placeholder replacement, `required`)
- Modify: `values.yaml` (`image.repository`, `image.tag: ""`)
- Modify: `.helmignore` (add `/toolbox-common/`, `/load-run/`, `/toolbox-app/`, `pom.xml`, `mvnw`, `mvnw.cmd`, `.mvn/`,
  `Dockerfile`, `.dockerignore`, `.github/`, `target/`)
- Delete: `templates/scripts-configmaps.yaml`, `workflows/load-run/scripts/` (all five files)
- Modify: `scripts/check.sh`

**Interfaces:**
- Consumes: all steps (Tasks 4, 6), `ToolboxMain.run` (Task 1).
- Produces: image `toolbox:local` (local check only); chart values `image.repository`, `image.tag`.

Dockerfile: build stage `eclipse-temurin:25-jdk` (copy poms and `.mvn` first, `./mvnw -q dependency:go-offline`, then
sources, `./mvnw -q package`, tests included); runtime `eclipse-temurin:25-jre-alpine`, user `app` uid 1001,
`/app/toolbox.jar`, `ENV JDK_JAVA_OPTIONS="-XX:+UseSerialGC -XX:MaxRAMPercentage=50"` (one-threaded short CLI: the
smallest collector footprint; half of 384Mi for heap leaves the rest for metaspace, threads and the SDK),
`ENTRYPOINT ["java", "-jar", "/app/toolbox.jar"]`.

`workflow.yaml`, each of the four containers: `image: ${TOOLBOX_IMAGE}`, `command: [java, -jar, /app/toolbox.jar]`,
`args: [load-run, preflight|run|cancel|collect]`, env unchanged, no `volumeMounts`; `spec.volumes` removed; header
comment: the steps are Java in this repo's `load-run/` module.

`workflow-templates.yaml`: inside the range,
`{{ $.Files.Get $path | replace "${TOOLBOX_IMAGE}" (printf "%s:%s" $.Values.image.repository (required "image.tag is required: CI pins it in the helm repo's argo-workflow-templates app" $.Values.image.tag)) }}`.

`check.sh` render checks (render with `--set image.tag=0.0.0-check`):
- drop the bash, shellcheck, `validate_form` and ConfigMap checks;
- `WorkflowTemplate load-run rendered unchanged`: equals `workflow.yaml` with `${TOOLBOX_IMAGE}` replaced by
  `<repository>:0.0.0-check`;
- `every container uses the pinned image`; `command is java -jar /app/toolbox.jar`; `args are load-run and a known step`
  (`preflight`, `run`, `cancel`, `collect`); `no {{ in command, args or source`; `Argo expressions survive`;
- `render without a tag fails`: `helm template` without `--set` exits non-zero and prints `image.tag is required`;
- `no ${TOOLBOX_IMAGE} left in the render`.

- [ ] **Step 1: Rewrite the `check.sh` render checks as above** (the helm-repo checks change in Task 8)
- [ ] **Step 2: Run it and watch the new checks fail** — Run: `ssp-ming-workflows/scripts/check.sh`. Expected: the
  image, command and args checks FAIL.
- [ ] **Step 3: Write `LoadRunSteps`, the registry, the Dockerfile and `.dockerignore`, edit the chart files and
  `workflow.yaml`, delete the ConfigMap template and the scripts**
- [ ] **Step 4: Run the checks and the tests** — Run: `./mvnw -q verify && scripts/check.sh`. Expected: tests pass,
  `failures=0` apart from the helm-repo checks Task 8 adapts.
- [ ] **Step 5: Build and smoke-test the image, if Docker is available** (otherwise record "image not built locally")

```bash
docker build --platform linux/amd64 -t toolbox:local ssp-ming-workflows
docker run --rm --platform linux/amd64 -m 384m toolbox:local load-run nope; echo "exit=$?"
docker run --rm --platform linux/amd64 -m 384m -e RPS=five -e RAMP_SECONDS=1 -e STEADY_SECONDS=1 -e GIT_REF=main toolbox:local load-run preflight; echo "exit=$?"
```

Expected: the first prints the usage and `exit=2`; the second prints `load-run: ERROR: RPS 'five' is not a whole
number without leading zeros` and `exit=1` (the JVM starts and validates inside 384 MB, before any AWS call).

- [ ] **Step 6: Hand the files to the owner**

---

### Task 8: CI, the helm repo app, Terraform

**Files:**
- Create: `ssp-ming-workflows/.github/workflows/release.yml`
- Modify: `ssp-ming-exchange-helm/argocd/apps/argo-workflow-templates.yaml` (header comment: pinned by CI)
- Modify: `ssp-ming-exchange-terraform/infra/07-ecr.tf` (resource `workflows_toolbox`, output `workflows_toolbox_ecr_repository_url`)
- Modify: `ssp-ming-exchange-terraform/infra/08-github-oidc.tf` (push policy `Resource` adds the new ARN; Sid and comment
  mention three repos)
- Modify: `ssp-ming-exchange-terraform/infra/00-variables.tf` (a commented line in `github_repos` with the `gh api`
  command and `AlexanderMinko@60578360/ssp-ming-workflows@<repo_id>`, for the owner to fill after creating the repo)
- Modify: `ssp-ming-workflows/scripts/check.sh` (helm-repo checks)

`release.yml`: the bidders' file with `ECR_REPOSITORY: eks-dev/workflows-toolbox`, `docker build --platform
linux/amd64`, and a `bump-config` step that runs on `ssp-ming-exchange-helm`:

```bash
yq -i '.spec.source.targetRevision = strenv(SOURCE_SHA)
     | .spec.source.helm.parameters = [{"name": "image.tag", "value": strenv(VERSION)}]' argocd/apps/argo-workflow-templates.yaml
```

with `SOURCE_SHA: ${{ github.sha }}`, commit message `deploy: workflows-toolbox ${VERSION}`, add only that file.
Concurrency, permissions, OIDC and the deploy-key secret as in the bidders.

`check.sh` helm-repo checks: source URL, `path: .`, namespace `argo`, wave `"1"`, `CreateNamespace=false`, prune and
selfHeal as before, plus `pinned or not yet released`: either `targetRevision: main` and no `helm.parameters`, or a
40-hex-character SHA and exactly one parameter `image.tag` matching `^0\.0\.[0-9]+$`. Drop `old manifests removed`
and `app argo-workflows: no manifests source` (done, history now).

- [ ] **Step 1: Write the helm-repo checks** and watch `pinned or not yet released` pass (the app is at `main`, no tag)
  and a temporary copy with `targetRevision: abc` fail. Run: `scripts/check.sh`, then the copy test from the scratchpad.
- [ ] **Step 2: Write `release.yml` and edit the app comment and the Terraform files**
- [ ] **Step 3: Verify**

```bash
ruby -ryaml -e 'YAML.load_file("ssp-ming-workflows/.github/workflows/release.yml"); puts "yaml ok"'
terraform -chdir=ssp-ming-exchange-terraform/infra fmt -check -diff
ssp-ming-workflows/scripts/check.sh
```

Expected: `yaml ok`, no fmt diff, `failures=0`. Run `terraform validate` only if `infra/.terraform` already exists;
never run `terraform init`.

- [ ] **Step 4: Simulate the bump on a scratch copy of the app file** with the `yq` command above (if `yq` is installed;
  else record it) and run `check.sh`'s app check against it. Expected: PASS with SHA and tag.
- [ ] **Step 5: Hand the files to the owner**

---

### Task 9: Docs in every affected repo

**Files:**
- Modify: `ssp-ming-workflows/CLAUDE.md`, `README.md` (Maven layout, `./mvnw verify`, the local IT, the image and
  `JDK_JAVA_OPTIONS`, the deploy flow and pin, the rollout order and the re-release after a teardown, the shrunken
  contract, the ported-copies rule; working mode peer for Java, teach for image/CI/Kubernetes)
- Modify: workspace `CLAUDE.md` (repo row: Java toolbox, CI, ECR `eks-dev/workflows-toolbox`; Argo Workflows line)
- Modify: `ssp-ming-exchange-helm/CLAUDE.md` (the app is pinned by CI: SHA and `image.tag`)
- Modify: `ssp-ming-exchange-terraform/CLAUDE.md` (third ECR repo, OIDC entry, re-run `release.yml` for all three
  images after an `infra/` bring-up), `EKS_Cluster_Learning_Plan_v2.md` (load-run section)
- Modify: `ssp-ming-publishers/CLAUDE.md` (`collect.sh`, `alb-metrics.sh` have Java copies in
  `ssp-ming-workflows/load-run/`: change both)
- Modify: `ssp-ming-exchange-helm/docs/load-run-workflow-{2,3,4}-*.md` (the moved note now says the steps are Java)
- Modify: the spec's status line: "approved 30/11/2026, implemented"

- [ ] **Step 1: Write the docs**
- [ ] **Step 2: Stale-reference check**

```bash
grep -rn "load-run-scripts\|scripts-configmaps\|/steps/\|step-preflight.sh\|step-run.sh\|step-cancel.sh\|step-collect.sh\|apk add" \
  CLAUDE.md ssp-ming-workflows ssp-ming-exchange-helm/CLAUDE.md ssp-ming-exchange-helm/argocd ssp-ming-exchange-terraform/CLAUDE.md \
  ssp-ming-publishers/CLAUDE.md --include='*.md' --include='*.yaml' --include='*.sh' --include='*.java' | grep -v docs/superpowers/
```

Expected: no output (the walkthrough docs and `docs/superpowers/` are history and may keep old names).

- [ ] **Step 3: Final run** — Run: `cd ssp-ming-workflows && ./mvnw -q verify && scripts/check.sh`. Expected: tests
  pass, `failures=0`.
- [ ] **Step 4: Hand the files to the owner, with the rollout steps 2–6 from the spec and the first-run checks from
  the spec's "Verification"**
