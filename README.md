# SDLC Agent Runtime

SDLC Agent Runtime coordinates four agents through a software development task. The Product Owner defines success, the Architect chooses a design, the Developer implements it, and the Tester checks the result. When a test fails, the runtime uses evidence to decide who should investigate and whether the proposed fix can run automatically.

The project is a **Java 21 modular monolith** packaged as one executable JAR. Embedded PostgreSQL stores the event history so a later process can resume the task. The demo uses deterministic Java agents and a two-item calculation to exercise the full workflow.

[Quick start](#quick-start) · [What works today](#what-works-today) · [Missing architecture](#missing-architecture) · [Modules](#architecture) · [Reasoning workflow](#reasoning-workflow) · [Agent workflow](#agent-workflow) · [Automatic failure routing](#automatic-failure-routing) · [Verification](#verification)

## Architecture at a glance

Start with three questions. **What should happen next?** The planner proposes work. **May it run?** Policy and execution checks decide. **What actually happened?** The runtime records evidence so another process can continue.

```mermaid
flowchart TD
    User[CLI or Java application] --> Runtime
    subgraph App[One Java process]
        Runtime[Load the task] --> Planner[Choose the next action]
        Runtime -->|Optional search| Search[Compare candidate solutions using evidence]
        Search --> Review[Apply task policy and ask the decision authority]
        Review --> History
        Planner --> Gate{Permitted?}
        Gate -->|Yes| Run[Schedule and execute one role]
        Gate -->|Review or deny| History[Record the outcome]
        Run --> History
        Run -->|Failure evidence| Classify[Identify the likely cause and responsible role]
        Classify --> Planner
        Classify -->|Linked recovery action| Revise[Revise the affected branch or pause it]
        Revise --> History
        Change[Changed input] --> Impact[Trace decisions and affected work]
        Impact --> Revise
    end
    History --> DB[(PostgreSQL)]
    DB -->|Replay| Runtime
    Run -.-> Files[Local or MinIO artifacts]
    Revise -.-> Vectors[(PostgreSQL with pgvector)]
```

The CLI follows a single task. The Java API adds a **project** containing **workflows**, each owning **tasks**. A **plan** lists actions and their prerequisites. A **receipt** records the result of one attempt. An arrow from A to B in a plan means B needs A to finish first.

### What works today

**Built in** means the runtime implements the behavior. **Host driven** means the Java API provides part of the flow and the application calling it supplies the rest. **Missing** means there is no working implementation here. These labels describe the scope of this repository.

| Architectural principle | Support | Where the boundary falls |
| --- | --- | --- |
| [Modular monolith](#architecture) | Built in | Java packages share one process and deployment. No distributed service mesh or agent message broker. |
| [Event sourcing and optimistic concurrency](#event-history-and-recovery) | Built in | Replay ordered events. Reject stale writes. Recovery commands use a separate project journal. No periodic task snapshots or stream compaction. |
| [Role separation and policy checks](#agent-workflow) | Built in | Four agents, role permissions, retry limits and approval requests. Identity verification and an approval inbox are missing. |
| [Failure classification and responsibility attribution](#planning-and-failure-handling) | Built in | Six outcomes including unknown. Evidence rules cover the example vocabulary. General log diagnosis is missing. |
| [Selective replanning](#automatic-failure-routing) | Built in | Evidence can trigger a bounded branch revision. The caller dispatches the next action. |
| [Reasoning and search](#reasoning-workflow) | Host driven | The runtime controls five search strategies, validation, budgets, ranking, replay and proposal routing. The host supplies model calls, verifiers, domain authority and any simulator. |
| [Hybrid planning](#hybrid-planning-and-attempt-history) | Host driven | Plan-and-Execute and dynamic revision work on stored plans. Applications decompose goals, select local actions and supply open-ended reflection. |
| [Failure memory and loop detection](#strategy-similarity-failure-memory-and-loop-detection) | Built in | Compare failed methods in context. Require review for similar methods. This memory is scoped to a plan. |
| [Context and decision validity](#resource-versions-and-cognitive-retries) | Host driven | Track versions, hashes, provenance and transitive impact. Callers must declare external inputs. |
| [Negotiation and selective renegotiation](#structured-negotiation) | Host driven | Enforce participants, authority, consensus, deduplication, rounds, tokens and deadlines. The host supplies messages and drives replacement sessions. |
| [Artifact storage](#artifact-storage) | Built in | Store versioned outputs separately and verify their content. A MinIO deployment is optional. |
| [Execution safety](#execution-reservations-and-external-effects) | Host driven | Reservations, leases and version checks protect local writes. External destinations must enforce conditional writes and deduplication. |
| [Impact, suspension and recovery](#adaptive-recovery) | Host driven | Scope holds, escalate critical risk, delay downgrades and preserve independent work. Recovery scans need scheduler steps or a timer. |
| [Compensation and reconciliation](#recovery-actions-and-effect-receipts) | Host driven | Track intended and applied effects by step, verify unknown outcomes and order undo operations. Tool adapters perform external work. |
| [Production autonomy and operations](#missing-architecture) | Missing | No unattended end-to-end engineering pipeline, general workflow resume service or production control plane. |

### Follow a changed requirement

Suppose the accepted invoice total changes. A decision can become stale while a payment has already been sent. **Decision validity, execution cancellation and compensation have independent lifecycles.** A stale decision alone gives no evidence that money moved.

```mermaid
flowchart TD
    A[Requirement revision changes] --> B{Did this decision use it?}
    B -->|No| C[Keep the decision]
    B -->|Yes| D[Trace dependent decisions and executions]
    D --> E[Block use of stale decisions]
    D --> F{Execution state}
    F -->|Pending or reserved| G[Cancel or invalidate reservation]
    F -->|Running| H[Cancel safely or monitor completion]
    F -->|Unknown| I[Ask destination what happened]
    F -->|Completed| J[Revalidate result and effects]
    I -->|Applied| J
    J -->|Invalid effect| K[Compensate if safe or reconcile]
    D --> L[Ask relevant participants to review artifacts]
    L -->|Verified KEEP| M[Stop propagation on that path]
    L -->|Replacement needed| N[Reassess dependent work]
```

The agent declares reversibility. A dependency graph can suggest an effect. Destination evidence establishes what was applied. A critical impact suspends the workflow. A narrower hold lets independent work continue. See [decision dependencies](#decision-dependencies-and-selective-renegotiation), [stop strategies](#choosing-a-stop-strategy) and [impact review](#impact-and-review).

### Missing architecture

The following flows show gaps and possible extension points. They are outside the current implementation.

| Area | Missing flow |
| --- | --- |
| Autonomous engineering | Product brief → generated backlog → repository changes in an isolated workspace → real build and tests → pull request |
| Model infrastructure | Prompt registry → provider and model routing → structured output validation → quality evaluation and cost reporting |
| General knowledge retrieval | Ingest documents → index permission-aware chunks → retrieve supporting passages → cite sources. Current vectors compare planning strategies. |
| Continuous recovery | Background change detection → automatic participant invitations → accepted replacement → verified release of holds → general workflow resume |
| Distributed scheduling | Durable work queue → priority and capacity allocation → worker recovery → dead-letter handling. Global cost budgets, deadlock detection and circuit breakers are also missing. |
| External delivery | Transactional outbox → destination deduplication → independent delivery confirmation. A local commit cannot guarantee exactly-once external effects. |
| Operations and access | Authenticated API → tenant isolation → reviewer dashboard → end-to-end traces, metrics and alerts |
| Cross-project orchestration | A change in one project → authorized dependency lookup in another project → coordinated recovery across owners |

## Project overview

**What runs today.** The command-line demo takes a task through all four roles. The requirement says 90 plus 10 must equal 100, but the first implementation returns 90. The runtime compares the requirement, design and test evidence, classifies the failure as an implementation error and checks the retry policy. The Developer corrects the calculation and the Tester confirms 100. The task completes after 15 events and one retry. You can stop and restart the process between steps.

**What the Java API adds.** Applications can organize tasks into workflows and projects, track the inputs behind decisions, and plan recovery when an input changes.

| Capability | What it lets you do |
| --- | --- |
| [State and history](#event-history-and-recovery) | Rebuild task state from PostgreSQL events, detect concurrent writes and inspect independent project, workflow and recovery histories. |
| [Decisions and negotiation](#structured-negotiation) | Trace a decision to its inputs, evidence and participants. Bind an execution to several decisions, identify affected work and invite the relevant agents to reconsider a decision. |
| [Context](#resource-versions-and-cognitive-retries) and [artifacts](#artifact-storage) | Reuse results when tracked inputs still match. Store versioned code, documents and model output locally or in MinIO. |
| [Execution safety](#execution-reservations-and-external-effects) | Track decision validity, cancellation and compensation independently. Verify uncertain external effects before retrying. |
| [Adaptive recovery](#adaptive-recovery) | Assess impact across tasks and workflows, suspend critical work and build a versioned recovery plan. Independent branches can run in parallel while another branch waits for review. |

For example, if an API contract changes, the runtime can trace which executions consumed it. A negotiated `KEEP` decision for a verified artifact revision stops propagation along that path. A consumer with another invalid dependency still needs review.

**Integration boundary.** The demo runs without an LLM. A host application supplies model and tool adapters, negotiation messages and human approvals. Recovery scans can run before scheduler steps when enabled. Idle projects need a host timer. See [implementation status](#implementation-status) for the remaining work.

## Quick start

On 64-bit Windows, install JDK 21 and Maven, then set `JAVA_HOME` to the JDK installation directory. The build bundles PostgreSQL 18.7 for Windows x64 using [Zonky Embedded PostgreSQL](https://github.com/zonkyio/embedded-postgres). No separate PostgreSQL installation or Docker service is required. Run these commands in PowerShell from the project root.

```powershell
mvn clean verify
$java = Join-Path $env:JAVA_HOME 'bin\java.exe'
$jar = 'target\agent-runtime-0.1.0-SNAPSHOT.jar'
& $java -jar $jar demo
```

Each `demo` run creates a new task ID. The final line shows that the task completed after 15 events and one Developer rework attempt.

```text
status=COMPLETED version=15 retryCount=1 currentAgent=Tester expected=100 actual=100
```

## Run and resume a task

Use the same PowerShell session so that `$java` and `$jar` remain available. Choose a new task ID each time you repeat this example.

```powershell
& $java -jar $jar create example-1 38 4 --demo-defect
& $java -jar $jar step example-1
& $java -jar $jar show example-1
& $java -jar $jar run example-1
& $java -jar $jar show example-1
```

| Command | Behavior |
| --- | --- |
| `create <taskId> <a> <b> [--demo-defect]` | Creates a task with a unique ID. Both inputs and their sum must fit in a signed 32-bit integer. |
| `step <taskId>` | Advances one scheduling or execution step. |
| `show <taskId>` | Replays the event history and displays the current state without executing agents. |
| `run <taskId>` | Starts or resumes the task until it completes or automatic processing stops. |
| `demo [taskId]` | Runs the full 90 + 10 example. Omitting the ID generates a new one. |

The optional `--demo-defect` flag makes the Developer skip the second item on the first attempt. Omit the flag to run the correct implementation immediately. If the second item is zero, the test passes on the first attempt even with the flag enabled.

## Local PostgreSQL

The first command initializes a PostgreSQL cluster in `data/postgres`, relative to the working directory. Subsequent commands reopen that directory. Each command starts a local server on a dynamically assigned loopback port and stops it on exit. The data directory persists across restarts.

To choose another directory, include the same `-Dagent.db` setting before `-jar` in every command for that task.

```powershell
& $java "-Dagent.db=C:\data\sdlc-postgres" -jar $jar demo
```

Use a dedicated directory and run one CLI process per cluster at a time. The embedded server uses local trust authentication and binds to `127.0.0.1`. Use it on a trusted development machine. The runtime enables `fsync` and `synchronous_commit` for durable writes.

Earlier versions used a SQLite file at `data/agents.db`. The new runtime leaves existing SQLite files untouched. It does not import their contents. The `agent.db` setting now takes a directory path.

## Architecture

All modules run in the same process. The runtime coordinates work through Java interfaces, and the event store provides a durable history for each task.

| Module | Responsibility |
| --- | --- |
| [domain](agent-runtime/domain/) | Defines agents, actions, task state, events, context snapshots and transition proposals. |
| [agents](agent-runtime/agents/) | Implements the four roles and registers the agent responsible for each action. |
| [runtime](agent-runtime/runtime/) | Loads the task, advances the workflow and coordinates classification, planning and policy checks. |
| [classifier](agent-runtime/classifier/) | Examines failure evidence and recommends a responsible role when the evidence supports one. |
| [planner](agent-runtime/planner/) | Proposes the next action based on task state and any classified failure. |
| [policy](agent-runtime/policy/) | Checks permissions, action order, state version and rework limits. |
| [execution](agent-runtime/execution/) | Schedules approved work, executes agents and handles conflicting result writes. |
| [state](agent-runtime/state/) | Appends events and rebuilds task state by replaying them in order. |
| [artifact](agent-runtime/artifact/) | Stores large outputs locally or in MinIO and publishes versioned references. |
| [context](agent-runtime/context/) | Tracks resource versions and checks whether prior decisions remain valid. |
| [decision](agent-runtime/decision/) | Tracks decision provenance and dependencies, analyzes change impact, validates decisions and guards execution. |
| [recovery](agent-runtime/recovery/) | Owns project and workflow controls, impact assessment, scoped decisions, recovery plans and their execution receipts. |
| [reasoning](agent-runtime/reasoning/) | Explores, verifies and ranks alternatives for an attached task, then submits one proposal for review. |
| [sideeffect](agent-runtime/sideeffect/) | Tracks individual operations, evidence, reconciliation and compensation order. |
| [negotiation](agent-runtime/negotiation/) | Validates messages, enforces budgets and records consensus or escalation. |

## Reasoning workflow

Suppose an invoice service needs a faster calculation. The first proposal skips a line item. It is fast and wrong. A second includes both items. It passes the tests but misses a latency target. Can the service keep the correct calculation and reuse a faster lookup from another branch?

The [reasoning engine](agent-runtime/reasoning/orchestration/ReasoningEngine.java) explores that question. The model supplies candidate artifacts. The runtime controls which questions to ask next and how much to spend. Evidence determines eligibility. The authority reviews a proposal. The normal planner and scheduler still own task execution.

```mermaid
flowchart TD
    Task[Attached task and requirements] --> Snapshot[Pin inputs and decision dependencies]
    Snapshot --> Choose[Select a search strategy]
    Choose --> Queue[Choose the next branch]
    Queue --> Budget{Inputs current and budget available?}
    Budget -->|Yes| Generate[Generate, expand, repair or merge]
    Generate --> Same{Same verified inputs and content?}
    Same -->|Yes| Reuse[Reuse prior evaluation and record duplicate]
    Same -->|No| Check[Validate mandatory constraints]
    Check -->|Violation| Reject[Keep rejection and repair evidence]
    Check -->|Pass or unknown| Verify[Collect measured evidence]
    Verify -->|Incomplete| Pending[Wait for verification]
    Verify -->|Violation| Reject
    Verify -->|Verified| Rank[Rank feasible candidates]
    Rank --> Update[Update graph, costs and eligible branches]
    Reuse --> Update
    Reject --> Update
    Pending --> Update
    Update --> Stop{Stop searching?}
    Stop -->|No| Queue
    Stop -->|Yes| Result[Build result with evidence]
    Budget -->|No| Result
    Result -->|Eligible and current| Review[Check task policy and submit for review]
    Result -->|No safe selection| End[Return reason without a proposal]
```

### One search, five alternatives

These numbers illustrate a host-provided evaluation. Assume correct totals are mandatory and lower latency is preferred. All metric values are normalized so higher is better. Assume the host requests one expansion of B and allows a merge. The weights in this example are 75% speed and 25% maintainability.

| Candidate | Derived from | Evidence | What happens next |
| --- | --- | --- | --- |
| A | Initial generation | Returns 90 instead of 100 | Reject. Keep the failed assertion and ask for a repair. |
| B | Initial generation | Returns 100. Speed 0.60, maintainability 0.90 | Keep as a verified alternative with utility 0.675. |
| C | Repair of A | Returns 100. Speed 0.80, maintainability 0.40 | Keep as a verified alternative with utility 0.700. |
| B2 | Expansion of B | Same total and metrics with a compatible lookup | Keep the verified partial solution at the same depth as C. |
| D | Merge of B2 and C | Returns 100. Speed 0.85, maintainability 0.80 | Propose D with utility 0.8375 if policy permits. |

If D has only simulation evidence, it cannot win on that evidence alone. If the budget ends before D is verified, C can still be proposed. If only A exists, the search returns no selection. A proposed solution may still be rejected.

### How reasoning fits the runtime

| Existing component | How the reasoning module uses it |
| --- | --- |
| [SDLC workflow](agent-runtime/runtime/SdlcWorkflow.java) | `flow.reasoning(project, services)` shares the workflow's task store, registered roles, classifier, planner, policy and negotiation engine. The CLI continues to use the existing deterministic path. |
| [State manager](agent-runtime/state/StateManager.java) and [context manager](agent-runtime/context/ContextManager.java) | Load the task goal, capture declared values, resource versions and hashes, and detect relevant changes. Task state supplies the goal. A standalone goal service is absent. |
| [Decision revalidation](agent-runtime/decision/RevalidationEngine.java) | Recheck named parent decisions and their transitive dependencies. A changed task step, declared input, invalid decision or changed policy version invalidates the session. An unrelated resource edit can leave it usable. |
| [Recovery journal](agent-runtime/recovery/Journal.java) | Store session creation, graph checkpoints, claims, usage, evaluation history and rulings in the existing project stream. PostgreSQL and the in-memory test store use the same optimistic commit contract. |
| [Failure classifier](agent-runtime/classifier/EvidenceFailureClassifier.java) and [loop detector](agent-runtime/recovery/planning/LoopDetector.java) | Classify supplied diagnostics and stop recurring failures or oscillation. A failed mandatory check can trigger repair. Ambiguous requirements and architecture violations escalate. |
| [Policy and authority adapter](agent-runtime/reasoning/integration/PolicyEnginePort.java) | Ask the existing planner for the current transition. Check role, task version, approval requirements, bound decisions and sender permission. Route negotiation requests to the existing negotiation engine. |
| [Artifact manager](agent-runtime/artifact/ArtifactManager.java) and [execution](#execution-reservations-and-external-effects) | The host supplies immutable artifact references and uses authorized verification adapters. No generated code is executed by the search loop. External effects still require the existing execution safeguards. |

### Choosing a strategy

The **frontier** is the list of possible next operations. For example, “repair A” and “expand B” are two entries. An **iteration** processes one candidate attempt. It can take several persisted steps, each with its own reservation.

| Setting | How the search moves | Useful when |
| --- | --- | --- |
| `SEQUENTIAL` | Follow one path and preserve structured assumptions, intermediate artifacts and short rationales. | The problem is straightforward or only a few calls are affordable. |
| `TREE` | Generate siblings, compare a level, expand higher-scoring parents first and prune weak paths. | Several independent approaches are plausible. |
| `GRAPH` | Consider a merge between the leading feasible candidate and another compatible candidate at the same depth. Preserve both parent IDs and evaluate the new artifact. | Partial solutions can be combined. Matching assumption keys must agree. |
| `BEAM_TREE` | Wrap tree search with a limit of K parent candidates per level. Pending child slots are generated lazily. | Expanding every branch would cost too much. |
| `MCTS` | Select a path, expand an untried edge, ask the simulator for a reward and propagate it to ancestors. | A reliable evaluator and meaningful simulation are available. |

`AUTO` uses complexity, composability, uncertainty, budget, evaluator reliability and optional historical success rates supplied in `Problem`. The selector rejects explicit MCTS without adequate simulation support. The configured beam width also caps level-wise expansion. Register a versioned [SearchStrategy](agent-runtime/reasoning/strategy/SearchStrategy.java) or compose a [BeamSearch](agent-runtime/reasoning/strategy/BeamSearch.java) decorator before starting a session. Restoring a session requires the same named strategy.

For MCTS, the selection score is `averageReward + exploration × sqrt(log(parentVisits) / visits)`. Unvisited nodes get priority. High average reward favors paths that performed well. The second term favors less visited paths. A node records visits, accumulated reward and the separate simulation reference. The parent link supplies the parent visit count. Simulation influences exploration. Final ranking still uses verified evaluation metrics.

### What makes a candidate eligible

1. **Pin the evidence boundary.** Supply functional and non-functional requirements, hard and soft constraints, existing decision IDs, dependency keys and versioned settings. Include artifact resource keys among the inputs. The candidate and evaluation both identify the captured snapshot.
2. **Generate immutable content.** A provider returns an artifact reference, content hash, structured assumptions and a concise rationale. Expansion, repair and merge create new IDs. Keep private model reasoning out of these records.
3. **Check for duplicates.** The fingerprint includes strategy, input revisions and hashes, constraints, policy, evaluator, weights, candidate hash and assumptions. Within one snapshot, a matching completed evaluation can be reused. For near matches, `DuplicateDetector.withEmbeddings(vectorsByContentHash, threshold)` uses the recovery module's cosine and lexical scorer before evaluation. Supply previously metered embeddings from one model. Similarity alone cannot authorize reuse. A new session can use `reconsider` to verify an existing artifact again without regenerating it.
4. **Validate hard constraints.** Pure local rules run first. A failure blocks selection even with a perfect score. Unknown or missing checks require evidence. A repairable failure can produce a child. A failed parent remains in the history.
5. **Verify metrics.** The host can report unit or integration tests, security checks, static analysis, benchmarks, sandbox runs, architecture checks, historical results and semantic assessments. Semantic judgment or simulation alone is insufficient. Critical sessions require an independent verification reference. The collector must verify provenance and artifact content before labeling evidence.
6. **Rank feasible candidates.** Use `sum(weight × normalized metric)` with named weights totaling one. For cost or latency, the collector converts lower raw values to higher utility. Pareto mode removes candidates that another candidate matches on every objective and beats on at least one. Weighted utility then orders the remaining tradeoffs.

`REJECTED` means a mandatory check failed. `PRUNED` means the search stops expanding that path. A verified pruned candidate may still be the best answer. `PENDING_VERIFICATION` and `STALE` candidates cannot win. A successful path records `GENERATED → VALIDATING → FEASIBLE → EVALUATED → RANKED → SELECTED → PROPOSED`. A proposal records submission independently of the authority's ruling.

### Budget, recovery and safe stopping

```mermaid
sequenceDiagram
    participant W as Worker
    participant J as Project journal
    participant A as Provider or verifier
    W->>J: Claim one operation and reserve its ceiling
    alt Stale write or active claim
        J-->>W: Reload or report busy
    else Reservation committed
        J-->>W: Operation ID, limits and deadline
        W->>A: Invoke once with the reservation
        A-->>W: Artifact, evidence or simulation plus usage
        W->>J: Commit actual usage and next checkpoint
        Note over W,J: A write conflict retries persistence only
    end
```

The budget caps input tokens, output tokens, cost in millionths of the configured currency, model calls, tool calls, depth, attempts, branching, beam width and elapsed duration. A root has depth zero. Remaining allowance equals the limit minus consumed and reserved usage. One session admits **one outstanding operation**. Competing workers cannot spend the same allowance. Independent sessions can run concurrently.

A provider must enforce the ceiling and deadline at its destination. A failed call with unknown charges consumes its full reservation. An overrun is recorded and escalated. When a worker disappears, inspect the destination by reservation ID. `replay` reads the checkpoint without model calls, tool calls or approval delivery. A live reservation blocks automatic retry. After investigation, `abandon(sessionId, reservationId, evidence)` charges the full ceiling and closes the uncertain session for review. A new authorization can reconsider the artifact.

| Stop reason | Interpretation |
| --- | --- |
| `SUCCESS` | A verified candidate meets the utility target. |
| `CONVERGED` | Improvement stayed below the threshold for the configured patience window. |
| `BUDGET_EXHAUSTED` or `TIME_LIMIT_REACHED` | The search hit a limit. An earlier verified candidate can still be proposed. No conclusion follows about unexplored solutions. |
| `SEARCH_SPACE_EXHAUSTED` | No expansion remains under the depth, pruning and frontier rules. A verified option exists. |
| `NO_FEASIBLE_CANDIDATE` | The explored candidates failed the mandatory checks and no repair remains. |
| `STALE_CONTEXT` | Start a fresh session with current inputs. The previous selection cannot be used. |
| `ESCALATED` | Inspect missing evidence, repeated failures, policy restrictions, unresolved operations or the authority response. |
| `CANCELLED` | Stop scheduling calls. An outstanding operation still needs settlement. |

### Proposal and authority workflow

```mermaid
flowchart TD
    Best[Best verified candidate] --> Gate{Current task transition allowed?}
    Gate -->|No| Hold[Reject or escalate]
    Gate -->|Yes| Auth{Registered sender permitted?}
    Auth -->|No| Hold
    Auth -->|Yes| Review[Submit proposal with evidence and stable ID]
    Review --> Recheck{Dependencies and policy still valid?}
    Recheck -->|No| Hold
    Recheck -->|Yes| Ruling{Authority ruling}
    Ruling -->|APPROVE| Approved[Record approval for host handoff]
    Ruling -->|REJECT| Reject[Record rejection]
    Ruling -->|REQUEST_REVISION| Change[Host prepares revised inputs]
    Ruling -->|REQUEST_NEGOTIATION| Negotiation[Open a bounded negotiation]
    Ruling -->|ESCALATE| Human[Human or domain review]
```

Search success and authority approval answer different questions. Check both `result.reason()` and `result.decision()`. The [authority port](agent-runtime/reasoning/integration/DecisionAuthorityPort.java) extends the existing sender permission check with a domain ruling. The host must implement an idempotent review using the proposal ID. Approval creates no scheduler command and cannot bypass execution guards. Recheck current state before any later handoff.

### Running a search from Java

Use a task attached as shown in [adaptive recovery](#adaptive-recovery). In this example `flow`, `project` and `backend` already exist. The application supplies a model provider, pure validator, metered evidence collector and decision authority. The [integration tests](src/test/java/reasoning/ReasoningEngineTest.java) provide runnable local implementations. The package imports are omitted for brevity.

```java
flow.create("reasoning-total", 90, 10, false);
flow.recovery(project).attach(backend, "reasoning-total");
var services = new ReasoningServices(provider, validator, collector, null,
        authority, "policy-v1", new StrategySelector(), new DuplicateDetector());
var engine = flow.reasoning(project, services);
var id = UUID.randomUUID();
var requirements = new ReasoningSession.Requirements(
        List.of("Sum both items"), List.of("Minimize latency"),
        Set.of("correct-total"), List.of("Prefer readable code"), Set.of(), "constraints-v1");
var budget = new ReasoningBudget(new ReasoningBudget.Usage(12000, 6000, 500000, 12, 20),
        3, 12, 3, 2, Duration.ofMinutes(2));
var settings = new ReasoningSession.Settings("AUTO", "model-v1", "policy-v1", "checks-v1",
        "weights-v1", Map.of("speed", 0.75, "maintainability", 0.25), true,
        0.95, 0.01, 1.41, 5,
        new ReasoningBudget.Usage(1000, 500, 20000, 1, 0),
        new ReasoningBudget.Usage(0, 0, 5000, 0, 1),
        ReasoningBudget.Usage.ZERO,
        new ReasoningSession.Problem(true, true, 0.6, true, false, Map.of()));
engine.start(id, TaskIds.from("reasoning-total"), requirements,
        Set.of("first", "second"), budget, settings);
var checkpoint = engine.step(id);
var result = engine.run(id);
var history = engine.history(id);
```

After a restart, build the workflow and services against the same store and call `engine.replay(id)` for inspection or `engine.run(id)` to continue. The graph includes parents, assumptions, lifecycle, evaluations and evidence. Use `new ReasoningNodeRepository(control.read()).ancestry(id, candidateId)` to trace a merge. To recheck a previous draft, call `engine.reconsider(newId, new ReasoningSession.Origin(id, candidateId), requirements, inputs, budget, settings)` with a fresh budget and the current requirements.

### Implementation boundaries

- [Domain](agent-runtime/reasoning/domain/), [orchestration](agent-runtime/reasoning/orchestration/) and [persistence](agent-runtime/reasoning/persistence/) implement session state, claims, history and recovery. Checkpoints store the full graph. Large searches need incremental storage or compaction. In-session parallel calls and a global cross-session spending limit are absent.
- [Generation](agent-runtime/reasoning/generation/) and [evaluation](agent-runtime/reasoning/evaluation/) define trusted adapters. The project includes test doubles. A production model gateway, secure sandbox, benchmark runner, independent verifier and simulation environment must be supplied. The runtime cannot authenticate an arbitrary artifact hash or prove independence from a source label.
- [Optimization](agent-runtime/reasoning/optimization/) uses content fingerprints and optional host-supplied embeddings. There is no automatic vector index of candidate artifacts. Existing pgvector matching is for recovery strategies. Exact evaluation reuse stays within a single session.
- [Strategy selection](agent-runtime/reasoning/strategy/) and [integration ports](agent-runtime/reasoning/integration/) allow a future controller to choose a provider, search strategy and budget at session creation. Automatic model tuning, mid-session strategy switching, learned success rates and autonomous revision after a ruling remain open. The host can start a new versioned search after review.
- `SUPERSEDED` is reserved for explicit replacement. Search preserves older candidates and decisions. Existing decision replacement follows the negotiation lifecycle. A reasoning proposal does not mark an earlier decision superseded.

## Agent workflow

Every role implements the same [Agent](agent-runtime/domain/Agent.java) interface.

```java
public interface Agent {
    String getName();
    AgentResult execute(AgentContext context);
}
```

The [AgentContext](agent-runtime/domain/AgentContext.java) supplies the task ID, execution ID, state version and shared inputs. The [AgentResult](agent-runtime/domain/AgentResult.java) returns a status, a description and the outputs to record.

| Role | Responsibility |
| --- | --- |
| Product Owner | Specifies that the total must include both items and independently calculates the expected result. |
| Architect | Selects integer addition with overflow checks and verifies the reference result against the acceptance criterion. |
| Developer | Selects and runs a calculation. During rework, the Developer applies the Architect's design. |
| Tester | Runs the selected implementation independently and compares the actual result with the expected value. |

The diagram follows the demo through a failed test and shows where automatic processing can stop.

```mermaid
flowchart TD
    Start[Task created] --> PO[Product Owner]
    PO --> Architect
    Architect --> Developer
    Developer --> Tester
    Tester --> Pass{Test passed?}
    Pass -->|Yes| Completed
    Pass -->|No| Classify[Classify failure and recommend a role]
    Classify --> Plan{Can the planner propose an action?}
    Plan -->|No| Stop[Stop automatic processing]
    Plan -->|Yes| Policy{Policy decision}
    Policy -->|Approve rework| Schedule[Schedule Developer rework]
    Schedule --> Developer
    Policy -->|Require approval| Review[Pause for human review]
    Policy -->|Deny| Reject[Record rejection and pause]
```

### Planning and failure handling

[SdlcWorkflow](agent-runtime/runtime/SdlcWorkflow.java) advances the task. [AgentRuntime](agent-runtime/runtime/AgentRuntime.java) coordinates the classifier, planner, policy engine and scheduler. The planner proposes one action at a time. Before scheduling it, the policy engine checks the task ID, state version, role, action order and rework limit. The default limit is **two rework attempts per task**.

The [classifier](agent-runtime/classifier/EvidenceFailureClassifier.java) uses explicit evidence rules. It records the failure type, supporting evidence, recommended agent and confidence. In the demo, the expected value and the Architect's reference calculation agree. The Developer's result matches the failed test, which points to the implementation.

```text
Expected: 100
Actual: 90
Classification: IMPLEMENTATION_ERROR
Evidence:
  - Requirement specifies 100
  - Architecture supports 100
  - Implementation returns 90
Recommended agent: Developer
```

| Failure type | Recommended role | Runtime response |
| --- | --- | --- |
| `IMPLEMENTATION_ERROR` | Developer | Propose rework, subject to policy and the retry limit. |
| `REQUIREMENT_AMBIGUITY` | Product Owner | Request human approval before revising the requirement. |
| `ARCHITECTURE_VIOLATION` | Architect | Request human approval before revising the design. |
| `TEST_DEFECT` | Tester | Request human approval before revisiting the test. |
| `INFRASTRUCTURE_ERROR` | Unassigned | Stop automatic rework for infrastructure investigation. |
| `UNKNOWN` | Unassigned | Stop automatic rework until more evidence is available. |

## Task state

[AgentState](agent-runtime/domain/AgentState.java) contains the task UUID, the last applied sequence number (`version`), the task status, the role responsible for the current state, and the retry count. A task starts in `CREATED`. When no role is assigned, `currentAgent` is `null` and the CLI displays `-`.

| Agent | While active | Successful handoff |
| --- | --- | --- |
| Product Owner | `DEFINING_REQUIREMENTS` | `REQUIREMENTS_READY` |
| Architect | `DESIGNING` | `DESIGN_READY` |
| Developer | `RUNNING` | `CODE_READY` |
| Tester | `TESTING` | `COMPLETED` |

Both `TEST_FAILED` and `TEST_PASSED` retain `Tester` as the current agent. A failed test sets `FAILED`, and a passing test sets `COMPLETED`. Each approved retry assigns `Developer`, moves the task to `RETRY_PENDING`, and increments `retryCount` once. Starting the Developer after that request keeps the same count. For older streams without explicit retry requests, replay counts the start of each rework attempt.

## Artifact storage

Use the [ArtifactManager](agent-runtime/artifact/ArtifactManager.java) or the CLI to store large outputs. The default [LocalArtifactStore](agent-runtime/artifact/LocalArtifactStore.java) writes to `data/artifacts`. Set `ARTIFACT_DIR` to choose a different directory. The PostgreSQL location and artifact directory are independent. Keep both when moving or backing up a project.

### Store and retrieve a document

Run this example after the quick start. Each run creates a fresh task and a new destination file. The CLI refuses to overwrite an existing destination.

```powershell
$env:ARTIFACT_STORE = 'local'
$task = [guid]::NewGuid().ToString()
& $java -jar $jar create $task 90 10
& $java -jar $jar artifact-put $task project-guide DOCUMENT text/markdown README.md
& $java -jar $jar artifact-list $task
& $java -jar $jar artifact-get $task project-guide "target/$task.md" 1
```

| Command | Behavior |
| --- | --- |
| `artifact-put <taskId> <name> <type> <contentType> <source>` | Save a file under a logical name scoped to the task. |
| `artifact-list <taskId>` | List every saved revision with its type, byte count and SHA-256 digest. |
| `artifact-get <taskId> <name> <destination> [version]` | Verify and download a specific revision. Omit the version for the latest one. |

[ArtifactType](agent-runtime/artifact/ArtifactType.java) supports `LLM_OUTPUT`, `SOURCE_CODE`, `DOCUMENT`, `REQUIREMENTS`, `ARCHITECTURE`, `TEST_REPORT` and `LOG`. Agents and callers explicitly publish artifacts. Ordinary agent output fields still go into the event payload.

### Configure MinIO

The [MinIO adapter](agent-runtime/artifact/MinioArtifactStore.java) uses the Java SDK with an existing S3-compatible endpoint and bucket. The application does not start a MinIO server or create a bucket. Supply the following environment variables to the CLI process.

| Variable | Value |
| --- | --- |
| `ARTIFACT_STORE` | `minio` to enable MinIO, or `local` for the filesystem. |
| `MINIO_ENDPOINT` | S3 API endpoint, for example `http://127.0.0.1:9000` for a local server. |
| `MINIO_BUCKET` | Existing bucket. The name `local` is reserved for the filesystem. |
| `MINIO_ACCESS_KEY`, `MINIO_SECRET_KEY` | Credentials supplied by the host or a secret manager. |

Grant access to upload and read objects, look up the bucket region and remove unpublished uploads after a version conflict. Large uploads may require multipart permissions. The same CLI commands work with either adapter. Switching adapters does not migrate historical content. Use the original directory or endpoint and bucket to retrieve earlier versions.

### Publishing and recovery

The manager stages the input in a temporary file while computing its size and SHA-256, so uploads need temporary disk space proportional to the file size. It writes a UUID-keyed object before appending an `ARTIFACT_STORED` event. PostgreSQL stores the task, name, type and [ArtifactReference](agent-runtime/artifact/ArtifactReference.java). Replay restores metadata without downloading content or changing the pending workflow step.

Each name keeps a stable artifact ID. Repeating the current content, type, media type and bucket reuses the existing revision. Changes create a new object and advance the version. The manager discards an unpublished object after a confirmed stream conflict. Object storage and PostgreSQL use separate commits, so a crash or ambiguous database failure can leave an unreferenced object. Check the full event history before removing any such object.

### Java example

```java
try (var storage = ArtifactStore.configured();
     var input = Files.newInputStream(Path.of("README.md"))) {
    var artifacts = workflow.artifacts(storage);
    var saved = artifacts.save(taskId, "project-guide", ArtifactType.DOCUMENT, "text/markdown", input);
    System.out.println(saved.reference().contentHash());
}
```

The caller owns input and output streams. If `download` reports a size or hash mismatch, discard the output. The CLI writes to a temporary file and publishes it only after verification.

## Resource versions and cognitive retries

A **cognitive retry** means running an agent again to reconsider its decision. If a concurrent edit leaves the decision valid, the scheduler can retry just the database write. Neither operation consumes a Developer rework attempt.

The stream version orders every event for a task. Each top-level shared-context key also has its own [ContextDependency](agent-runtime/domain/ContextDependency.java). Its version starts at 1 and advances only when the SHA-256 hash of its JSON value changes. Object keys are sorted before hashing. Restoring a previous value restores the hash but advances the resource version again.

### Dependency-aware decision validation

[ContextManager.canReuse](agent-runtime/context/ContextManager.java) checks the task, role, declared inputs and captured versions and hashes. [SdlcWorkflow.requiresCognitiveRetry](agent-runtime/runtime/SdlcWorkflow.java) exposes the result for a saved action. The [scheduler](agent-runtime/execution/SdlcScheduler.java) applies the same check when an agent result encounters a stream conflict.

Agents can declare or read `artifact:project-guide` as a dependency. Its value is an immutable `Artifact` with a reference. Its dependency version and hash come from the stored revision and file content. Changing a different artifact leaves this dependency valid. Reading a file directly outside the managed context bypasses tracking.

The four built-in agents declare their inputs through [ContextAwareAgent](agent-runtime/domain/ContextAwareAgent.java). The [Context Manager](agent-runtime/context/ContextManager.java) also records individual keys read during execution. A result with complete coverage stores a [ContextSnapshot](agent-runtime/domain/ContextSnapshot.java) in its event payload. Replay restores the latest snapshot for each action, keeping Developer implementation and rework separate.

For example, the demo finishes at stream version 15. Updating a shared key named `frontend` brings the version to 16. The Architect depends on `first`, `second`, `expected` and `acceptanceCriterion`, so the design remains valid.

```java
var states = new StateManager(store);
var workflow = new SdlcWorkflow(store);
workflow.create("invoice", 90, 10, true);
var completed = workflow.run("invoice");
states.updateResources(completed, Map.of("frontend", "v2"));
boolean retry = workflow.requiresCognitiveRetry("invoice", Action.DESIGN); // false
```

`updateResources` appends a `CONTEXT_UPDATED` event and preserves the last workflow step. The query checks the task, agent, declared inputs, and every captured resource version and hash. A changed acceptance criterion makes the query return `true`. The query itself never schedules work or reopens a completed task.

When a local agent result encounters a concurrent write, the scheduler reloads the task. If the same action is pending and its output keys are untouched, it retries the append with the original decision when dependencies still match. Otherwise, changed or incomplete inputs require a fresh execution for managed agents. These retries leave the Developer rework count unchanged. Superseded actions, conflicting output writes, unmanaged agents, and conflicts that persist after two retries surface a concurrency error.

**Coverage limit.** Missing resources, empty declarations, whole-map scans and older results without snapshots prevent reuse. The runtime cannot detect undeclared inputs outside the managed context. An agent that relies on files, network responses, a changing model, or the stream version itself must expose those inputs as versioned resources or opt out of reuse.

## Structured negotiation

The [Negotiation Engine](agent-runtime/negotiation/NegotiationEngine.java) manages an optional discussion about one decision within a task. Each [message](agent-runtime/negotiation/NegotiationMessage.java) carries a unique ID, a negotiation ID, a decision ID, the sender's role, a message type, an argument, evidence references, a round and a creation time. Only the requested session's messages are returned to the caller. Negotiation text stays out of the agents' shared context.

For example, a reviewer can challenge a design before accepting a revised proposal.

```mermaid
sequenceDiagram
    participant A as Architect
    participant N as Negotiation Engine
    participant D as Developer
    participant T as Tester
    A->>N: PROPOSAL — Add both items
    D->>N: OBJECTION — The total could overflow
    T->>N: EVIDENCE — Boundary test fails
    A->>N: COUNTER_PROPOSAL — Use checked addition
    D->>N: ACCEPTANCE — The revision covers overflow
    N->>N: Record consensus in round 2
```

Use the same registry for the workflow and the sending agents. This example assumes an existing `EventStore store` and a new task name.

```java
var agents = AgentRegistry.standard();
var workflow = new SdlcWorkflow(store, agents, 2);
workflow.create("review", 90, 10, false);
var engine = workflow.negotiations();
var architect = agents.forAction(Action.DESIGN);
var tester = agents.forAction(Action.TEST);
var negotiationId = UUID.randomUUID();
var decisionId = UUID.randomUUID();

var proposal = new NegotiationMessage(UUID.randomUUID(), negotiationId, architect.getName(),
        decisionId, NegotiationMessageType.PROPOSAL, "Use checked integer addition",
        List.of("requirement:total"), 1, Instant.now());
var inputs = workflow.load("review");
engine.submit(inputs, architect, proposal, Set.of("first", "second"));
var acceptance = new NegotiationMessage(UUID.randomUUID(), negotiationId, tester.getName(),
        decisionId, NegotiationMessageType.ACCEPTANCE, "The overflow test passes",
        List.of("test:overflow"), 1, Instant.now());
var session = engine.submit("review", tester, acceptance);
// session.status() == NegotiationSession.Status.ACCEPTED
// session.decisionValidity() == DecisionStatus.VALID
```

| Message | Rule |
| --- | --- |
| `PROPOSAL` | Opens round 1. Each task permits one negotiation per decision ID. |
| `OBJECTION` | Another agent may raise one objection per round. |
| `COUNTER_PROPOSAL` | Starts the next round. The current author may revise after an objection. |
| `EVIDENCE` | Each agent may supply evidence once per round, including at least one new reference. |
| `ACCEPTANCE` | A distinct authorized reviewer votes on the current proposal. The default requires one approval. |
| `REJECTION` | An authorized reviewer closes the decision as rejected. |
| `ESCALATION` | An authorized agent ends the discussion for external review. |

The runtime checks the registered agent instance and the claimed sender ID. Proposal authors cannot approve or reject their own proposal. The default permits all registered agents to participate. The full engine constructor accepts a [DecisionAuthority](agent-runtime/negotiation/DecisionAuthority.java) for additional role or decision restrictions and a [ConsensusStrategy](agent-runtime/negotiation/ConsensusStrategy.java) for voting rules. The caller is responsible for authenticating remote clients before selecting a local agent. Negotiation outcomes are advisory. They never authorize an SDLC transition or grant human approval.

### Dependency-aware negotiation decision invalidation

A negotiation records what the participants agreed to. [DecisionStatus](agent-runtime/decision/DecisionStatus.java) tells a caller whether the accepted decision still applies to the current inputs. Use the task state that the author actually read when submitting a proposal. Declare every relevant context key, including versioned files such as `artifact:api-contract`. Evidence references are descriptive and do not declare dependencies.

The proposal event stores a [ContextSnapshot](agent-runtime/domain/ContextSnapshot.java) with the resource IDs, versions and SHA-256 hashes. The engine checks those inputs again when accepting a vote, including after a concurrent write. An unrelated stream update leaves the proposal usable. If an input changes before agreement, the engine refuses acceptance. A counter-proposal can refresh the snapshot using current state and a complete dependency set. It can add keys. It must retain the previous keys. A counter-proposal without a declaration inherits the previous snapshot.

Continuing the example above, a frontend change leaves the decision valid. Changing the first line item invalidates it.

```java
var states = new StateManager(store);
states.updateResources(workflow.load("review"), Map.of("frontend", "v2"));
var before = engine.decisionValidity("review", decisionId); // VALID

states.updateResources(workflow.load("review"), Map.of("first", 95));
var current = engine.session("review", negotiationId);
current.status();             // ACCEPTED
current.decisionValidity();   // INVALIDATED
current.changedResources();   // [first]
current.canReuseDecision();   // false
```

| Decision validity | Meaning |
| --- | --- |
| `VALID` | Every declared input matches the snapshot of an accepted proposal. |
| `INVALIDATED` | A direct resource input is missing or its version or hash changed. Restoring old content still advances the version. |
| `SUPERSEDED` | A newer accepted decision explicitly replaces this decision. |
| `STALE` | A prerequisite decision lost validity while direct resource inputs still match. |
| `UNVERIFIED` | An accepted decision has no dependency snapshot. This includes legacy decisions and proposals submitted without dependencies. |
| `NOT_APPLICABLE` | The negotiation is open, rejected or escalated. |

Only `VALID` decisions qualify for reuse. A returned session reflects one stream read. Query `engine.decisionValidity(taskId, decisionId)` again before relying on a previous decision. The engine derives validity from recorded events during replay, preserving the original votes, token usage and acceptance status. The validity query adds no events. A replacement decision requires a new decision ID and negotiation ID. The runtime does not automatically start another negotiation. Undeclared or external inputs remain outside this check.

### Decision dependencies and selective renegotiation

Each task has a [decision dependency graph](agent-runtime/decision/DecisionDependencyGraph.java). Declare a prerequisite with `DecisionDependencyGraph.key(parentId)` alongside ordinary resources. The reserved `decision:<UUID>` key pins the accepted event's sequence and identity. Only earlier valid decisions in the same task can serve as prerequisites. This ordering prevents cycles. The runtime reconstructs the graph from the event stream.

For example, assume an accepted design decision depends on the `contract` resource. A second decision about implementation can depend on the design. The following example uses a fresh proposal and acceptance message for the second decision.

```java
engine.submit(workflow.load(taskId), architect, implementationProposal,
        Set.of(DecisionDependencyGraph.key(designId)));
var implementation = engine.submit(taskId, tester, implementationApproval);
var guard = workflow.executionGuard();
guard.bind(taskId, Action.IMPLEMENT, implementation.decisionId());
ChangeImpactAnalyzer analyzer = engine.impactAnalyzer(taskId);
Set<UUID> affected = analyzer.findAffectedDecisions("contract");
var breakdown = engine.graph(taskId).analyze("contract");
```

[AgentDecision](agent-runtime/decision/AgentDecision.java) links each accepted decision to its [provenance](agent-runtime/decision/DecisionProvenance.java) and [dependencies](agent-runtime/decision/DecisionDependency.java). The decision retains its task, acceptance event, final participants and replacement link. Provenance records the negotiation, snapshot, parent decisions, evidence, generation metadata and acceptance time. Each dependency pins a resource ID, type, expected version and content hash.

The set-based proposal API defaults to `DATA` for resources and `HARD` for decisions. Use the map overload to specify `HARD`, `SEMANTIC`, `DATA`, `SOFT` or `PROVENANCE` explicitly, for example `engine.submit(state, author, proposal, Map.of("contract", DependencyType.SEMANTIC))`. All five labels currently use the same conservative version and hash checks. Selective renegotiation preserves the labels.

`states.resourceChanges(taskId)` derives [ResourceChangedEvent](agent-runtime/decision/ResourceChangedEvent.java) records from the event history. A new resource advances from version zero to one. Identical writes produce no change. Several resources can share a source event ID. Pass a change to `analyzer.findAffectedDecisions(change)` to look up the decisions that currently depend on that resource.

The [impact analyzer](agent-runtime/decision/ChangeImpactAnalyzer.java) reports direct and indirect dependencies for a proposed change. The [invalidation engine](agent-runtime/decision/InvalidationEngine.java) evaluates actual changes in acceptance order. In this example a contract edit makes the design `INVALIDATED` and the implementation decision `STALE`. Direct invalidation takes precedence when both apply. [Negotiation revalidation](agent-runtime/decision/RevalidationEngine.java) checks prerequisites again before allowing a vote.

[Selective renegotiation](agent-runtime/negotiation/SelectiveRenegotiation.java) starts with the affected parents. The host supplies fresh negotiation and decision IDs and sends the new proposal through the engine.

```java
var plan = engine.planRenegotiation(taskId, designId);
var reviewers = plan.participants();
engine.renegotiate(workflow.load(taskId), architect, replacementProposal, designId);
```

Only the proposal author and approving agents from the previously accepted round may participate. The host coordinates their messages. Once the replacement design is accepted, plan and renegotiate the implementation decision. The plan follows accepted replacements for stale prerequisites. The original vote and inputs remain in history. The replaced decision now reports `SUPERSEDED`.

The [execution guard](agent-runtime/decision/ExecutionGuard.java) applies to explicitly bound actions. Use `guard.bindAll(taskId, action, List.of(designId, contractId))` to pin multiple roots and their transitive prerequisites. The reservation and destination precondition carry every root version. The single-root fields remain available for older clients. Bind the accepted replacement with `guard.bind(taskId, Action.IMPLEMENT, replacementId)` before resuming. The binding survives restart. An unrelated decision cannot replace it. The scheduler checks validity before scheduling, executing and retrying a conflicting result write. A blocked action raises `IllegalStateException` and leaves the pending workflow step intact. The guard cannot undo external side effects already performed by an agent. Unbound actions continue through the usual policy checks.

### Decision provenance

Provide the actual generation details with the proposal or counter-proposal that produced the decision. The example uses placeholder identifiers.

```java
var generation = new DecisionProvenance.Generation("model-id", "prompt-v7", "policy-v3");
engine.submit(state, architect, proposal, Map.of("contract", DependencyType.SEMANTIC), generation);
engine.submit(taskId, tester, approval);
var provenance = engine.graph(taskId).require(proposal.decisionId()).provenance();
```

The accepting event stores the winning round's generation details, the active snapshot ID, direct parent decision IDs and distinct evidence references from the discussion in order of appearance. Missing model, prompt and policy identifiers remain null. Replay derives the available provenance for older acceptances from historical events. Use the generation overload of `renegotiate` to record a replacement proposal's own generation details.

### Graph traversal and persistence

The in-memory graph builds a reverse adjacency index. Breadth-first search uses a visited set to process each reachable decision once, including when paths converge or input contains a cycle. For V vertices and E edges, the worst-case traversal takes **O(V + E)** time and **O(V)** auxiliary space with constant-time hash lookups. The graph and index occupy **O(V + E)** space. Replaying the event stream to construct the graph is a separate step.

[PostgreSQL](agent-runtime/state/DecisionProjection.java) uses a recursive CTE with `UNION` to deduplicate visited decision IDs. The query follows each decision's reverse edges within one task. Actual query cost depends on the database plan and data distribution. A separate graph database is unnecessary.

### Limits and recovery

- The default [budget](agent-runtime/negotiation/NegotiationBudget.java) allows three rounds, 4,096 token units and five minutes. Each argument is limited to 2,048 characters with up to eight references of 256 characters each. Repeated arguments are rejected after normalizing case and whitespace.
- The local token estimate charges one unit per UTF-8 byte of argument and evidence references. Supply a model tokenizer through the engine constructor for model-specific accounting. Use the same counting and decision policies on all workers.
- Time starts at the runtime's first committed proposal timestamp. Reading a session or submitting a message checks its deadline. A host scheduler can call `engine.expireDue(taskId)` to close idle sessions. The CLI runs no background timer.
- The [ConflictResolver](agent-runtime/negotiation/ConflictResolver.java) escalates exhausted budgets by default. It can also reject. An over-budget opening proposal is refused. Later over-budget messages are excluded from the transcript.
- Accepted messages use their message UUID as the event ID. Resending the identical message returns the latest session without a second charge. Reusing the ID with changed content fails. Concurrent writers revalidate against the latest committed events after a version conflict, with up to four retries.
- `NEGOTIATION_MESSAGE` records the message, budget, cumulative cost and outcome together. `NEGOTIATION_CLOSED` records a closure without an incoming message. `engine.session(taskId, negotiationId)` reconstructs the session in stream order after a restart. The last workflow step, retry count and resource versions remain intact.

## Execution reservations and external effects

The [ExecutionCoordinator](agent-runtime/execution/ExecutionCoordinator.java) uses the scheduling event UUID as the logical execution ID. Each attempt gets a unique reservation ID, a monotonically increasing fencing token and a lease. The default lease is five minutes. Pass a `Duration` as the fourth argument to `SdlcWorkflow` to configure it. A retry of the same logical operation keeps its idempotency key.

1. The scheduler checks the current work item and any bound decision. It captures the acceptance version and dependencies, including the parent decisions' inputs.
2. PostgreSQL locks the task stream, checks its version and reserves the execution. A second worker cannot claim an active reservation. The transition from `RESERVED` to `RUNNING` checks ownership, expiry and stream version again.
3. The agent executes outside the database transaction. Local agents must be safe to recompute. Implement [ExternalAgent](agent-runtime/execution/ExternalAgent.java) for calls with external effects.
4. The store verifies the reservation and commits the result event, stream version and completion status together. A worker that has lost ownership cannot publish a result. Changed resource versions or a changed decision binding after an external effect require compensation assessment.

### Tool contract

The adapter receives an [ExecutionPrecondition](agent-runtime/execution/ExecutionPrecondition.java) alongside the agent context. For unbound actions the decision ID is null and the decision version is zero. Bind decision-sensitive actions through `workflow.executionGuard().bind(...)`.

The destination must atomically check the expected resource revisions and fencing token when applying the effect. Deduplicate the idempotency key durably and return the saved outcome for repeats. A fencing token is comparable within the issuing database's sequence. The destination must track the highest token per protected resource. A newer token that has not reached the destination cannot stop an older request on its own. Use target-side conditional writes or an authoritative precondition check as well.

The runtime cannot guarantee exactly-once effects at a destination that lacks these capabilities. The demo uses local agents. Tests use controlled external adapters.

### Independent lifecycles

Decision validity, execution outcome, cancellation and compensation can change independently. A completed execution can remain `SUCCEEDED` while its decision becomes `STALE` and its external effect is later compensated.

| Concern | How to inspect it | What changes it |
| --- | --- | --- |
| Decision validity | `decisionValidity(taskId, decisionId)` | Dependency changes can block future use. They preserve prior execution receipts and never request cancellation or compensation. |
| Execution outcome | `reservation.status()` | A confirmed effect that cannot be published is recorded as `APPLIED_UNCOMMITTED` for review. |
| Cancellation | `reservation.cancellationStatus()` | An explicit request moves `NONE` to `REQUESTED`, `CONFIRMED` or `TOO_LATE`. |
| Compensation | `reservation.compensation().status()` | An explicit request moves `NONE` to `REQUIRED`. Each attempt enters `RUNNING` and ends in `COMPENSATED` or `FAILED`. |

Call `workflow.cancelPending(taskId)` to fence scheduled work even before reservation, or `workflow.executions().requestCancellation(executionId)` for an existing execution. Local confirmation prevents publication without interrupting a Java thread. For an in-flight external call the host must contact the destination and reconcile the outcome. A cancellation request alone cannot stop the remote operation.

For a confirmed external effect in `SUCCEEDED` or `APPLIED_UNCOMMITTED`, first assess whether to undo it. Call `requestCompensation(executionId)` on the coordinator, then `compensate(executionId, handler)`. The handler must use the supplied stable undo key and `claim.compensation().fencingToken()` and confirm success before returning. A failed attempt or an expired lease permits a retry with a new attempt ID and fence. The original execution receipt stays intact. Neither cancellation nor compensation schedules replacement work.

### Choosing a stop strategy

Use `workflow.cancelPending(taskId)` for scheduled work without a reservation. For an existing execution, call `workflow.executions().stop(executionId, cancellation, recovery)`. The host supplies a [safe cancellation callback](agent-runtime/execution/SafeCancellation.java) and a [destination lookup](agent-runtime/execution/ReconciliationService.java). Both run outside database locks. The lower-level `requestCancellation` records the request without calling either service.

| Stage | Runtime behavior |
| --- | --- |
| Pending or reserved | Fence the work as `ABORTED`. The original worker cannot start or publish. |
| Running locally | Block publication. Local agents must keep side effects out of their computation. |
| Running externally with safe cancellation | Submit a fenced cancellation. Confirm only after definitive proof of no effect. An ambiguous reply returns `RECONCILE`. |
| Running externally without safe cancellation | Return `AWAIT_COMPLETION`. The worker can publish a valid result. If the lease expires, call `stop` again to inspect the destination. |
| Unknown or awaiting recovery | Inspect the destination before taking further action. Never issue a blind retry. |
| Completed | Recheck the decision binding, version and recorded inputs. Return `VALID` or `INVALID` for local work. A stale successful external effect or unpublished effect returns `REVIEW_EFFECT`. |

External actions default to safe completion. An adapter may override `supportsSafeCancellation(action)` when the destination can safely cancel a specific attempt. The reservation stores this capability across restarts. The callback must honor the original fence and tolerate duplicate requests. A late cancellation cannot undo an applied effect.

Use `revalidate(executionId)` for a read-only assessment. The runtime checks the recorded context snapshot when available. Otherwise it compares the original resource keys against their revisions immediately after the result, accounting for the operation's own writes. The assessment describes the observed state. It does not authorize another write. For `REVIEW_EFFECT`, verify the effect with the destination or explicitly request compensation.

### Recovery after an ambiguous call

Inspect `workflow.executions().reservation(executionId)` after a failure. The host supplies the tool-specific [reconciliation service](agent-runtime/execution/ReconciliationService.java) and [compensation handler](agent-runtime/execution/CompensationHandler.java).

| Observation or state | Recovery |
| --- | --- |
| Timeout or lost response | The execution becomes `UNKNOWN`. A crashed worker's expired external `RUNNING` lease also requires reconciliation. The scheduler blocks repeat dispatch. |
| `APPLIED` | Call `reconcile(executionId, service)` with the confirmed result. The coordinator validates the original inputs and decision before publishing it. |
| `NOT_APPLIED` | Return this only when the destination proves the original request cannot still apply. A pending cancellation becomes `CONFIRMED` and the execution becomes `ABORTED`. Otherwise the next step may claim a fresh lease. |
| Outcome still unknown | Leave the work in `RECONCILIATION_REQUIRED` and investigate again. |
| `APPLIED` after a cancellation request | Cancellation becomes `TOO_LATE`. A safely cancellable action is held as `APPLIED_UNCOMMITTED`. An irreversible action can publish if its inputs and decision remain valid. |

## Adaptive recovery

The Java API supports multiple workflows in a project. Existing task streams remain readable without migration. Attach a task once to enable hierarchy checks. Enable the scheduler scan separately on each worker that should detect context edits and artifact revisions. The CLI demo keeps its original behavior.

```java
var flow = new runtime.SdlcWorkflow(store);
var project = java.util.UUID.randomUUID();
var backend = java.util.UUID.randomUUID();
var control = flow.recovery(project);
control.write(project, journal -> {
    var hierarchy = new recovery.Hierarchy(journal);
    hierarchy.create(project, recovery.Hierarchy.Scope.PROJECT, null, "Store");
    hierarchy.create(backend, recovery.Hierarchy.Scope.WORKFLOW, project, "Backend");
    return backend;
});
flow.create("invoice", 90, 10, false);
control.attach(backend, "invoice");
var budget = new recovery.planning.RecoveryBudget(20, 3, 4, 8192,
        java.time.Duration.ofMinutes(15));
flow.enableRecovery(budget, state -> recovery.RecoveryCoordinator.Advice.defaults());
flow.step("invoice");
flow.step("invoice");
new state.StateManager(store).updateResources(flow.load("invoice"), java.util.Map.of("first", 95));
var incidents = control.scan(domain.TaskIds.from("invoice"),
        recovery.RecoveryCoordinator.Advice.defaults(), budget);
var plan = control.read().require(incidents.getFirst().plan(),
        recovery.planning.RecoveryPlan.class);
var available = plan.ready(java.time.Instant.now());
```

### Ownership, authority and suspension

Each project, workflow, task attachment and recovery subject has an independent sequence. Task progress continues to use the original task stream. A journal command commits a batch with a project-wide optimistic concurrency check. A conflict requires a fresh read. Execution fences advance on permission changes. PostgreSQL checks ownership and fences in the transaction that reserves work, starts it or publishes results. The destination must also enforce the supplied guard and decision versions. Suspension leaves child state intact and prevents new work. In-flight work still needs safe completion or a host cancellation handler.

Use `Hierarchy.dependency` for task or workflow edges. A hard cycle opens a negotiation request and stays blocked until an accepted resolution. Soft edges allow cycles. The host supplies verified condition evidence. A scoped exception requires an accepted negotiation in the parent voting task referencing the exception ID. Use `control.decisions(journal).usable(...)` when evaluating a scoped policy. The host identifies conflicts and authenticates reviewers.

`control.complete` checks attached tasks and requires all seven completion conditions. The host supplies evidence for the test, decision, negotiation, effect, artifact and Definition of Done checks. Keep, reopen, request review or create a successor through `Hierarchy.change`. Successors preserve the original workflow and identify their predecessor.

### Impact and review

[ImpactGraph](agent-runtime/recovery/ImpactGraph.java) combines decision edges, execution bindings, recorded reads, registered consumption links and effect dependencies. Record cross-workflow consumption with `control.graph(journal).link(producerId, consumerId, type, artifact)`. A null artifact represents a direct execution dependency. The graph can only trace known inputs.

An artifact review records the producer and affected consumers. The winning proposal must reference `<reviewId>/<outcome>` and the accepted snapshot must match the artifact version and hash. A verified `KEEP` prunes only that edge for this change. A different invalid dependency can still reach the same consumer. A blocked consumer receives a task hold. Use `authorizeConditional` to record a reviewer and evidence for conditional use. A verified keep releases matching holds. A rejected revision requires a negotiated replacement. The host supplies negotiation messages. Use a consensus threshold that includes all required participants.

The default [impact policy](agent-runtime/recovery/Impact.java) weights dependency type, execution status, reversibility, effect type, execution and artifact counts, business criticality, sensitivity and recovery cost. The last three inputs range from 0 to 100. The agent estimate sets a lower bound. The largest root score plus one third of the remaining distinct root scores determines the aggregate, capped at 100. Medium starts at 35, high at 60 and critical at 85. Critical loss forces critical severity. Unknown effects and failed compensation require at least high severity.

Escalation takes effect immediately. Reductions require five stable minutes by default. High severity holds affected tasks. Critical severity suspends at least the owning workflow and reaches the project for cross-workflow impact. Even after stabilization, `control.impact(journal).approve(target, reviewer, evidence)` is required to clear a critical hold. Other outstanding holds remain in force. Scanning runs on enabled steps or explicit calls. Idle projects need a host timer.

### Automatic failure routing

Imagine two tasks in the same plan. Shipping has passed. Invoice totals 90 when the requirement and design both say 100. Publishing the invoice depends on that calculation. Running shipping again would add cost without correcting the invoice.

```mermaid
flowchart LR
    A[Invoice returns 90] --> B[Compare requirement, design and actual result]
    B --> C[Implementation error]
    C --> D{Safe alternative available?}
    D -->|Yes| E[Plan v2 assigns Developer rework]
    D -->|No| F[Pause for review or escalate]
    E --> G[Next dispatch fixes and tests invoice]
    G -->|Pass| H[Publishing becomes ready]
    S[Shipping already passed] --> T[Keep original receipt in v2]
```

The failed action identifies the starting point. The runtime follows prerequisite links forward to find every action that depends on it. It changes the failed method and preserves the action ID, subject, inputs, risk and prerequisites. Dependent actions wait for fresh results. Unrelated completed and running actions keep their receipts. A new plan version keeps the original time and spending limits.

| Diagnosis | Recovery decision for evidence submitted through the Java API |
| --- | --- |
| Implementation error | Propose Developer rework against the requirement and rerun tests. |
| Test defect | Propose a Tester check against the requirement. Changing the acceptance contract still needs task policy approval. |
| Ambiguous requirement or architecture violation | Wait for review with the Product Owner or Architect recommendation. |
| Infrastructure error | Allow a budgeted retry on the same plan at lower risk. High risk requires manual handling. |
| Unknown | Wait for evidence and human review. |

Critical risk always requires review. Automatic method changes apply only to `REPLAN` and `REVALIDATE` at severity `NONE`, `LOW` or `MEDIUM`. Other kinds, including compensation, need review for an implementation or test defect. The recovery policy checks the candidate again. Repetition, similarity and loop checks can pause the branch. Exhausting the replan budget escalates the plan.

**Try the task integration** using the project, workflow and budget from [adaptive recovery](#adaptive-recovery). With the default test vector mock or a [configured vector store](#postgresql-strategy-vectors), the first dispatch below records the failed test and prepares version 2. The second dispatch runs the normal task policy, Developer and Tester. No separate call to `revise` is needed.

```java
flow.create("total", 90, 10, true);
control.attach(backend, "total");
var task = domain.TaskIds.from("total");
var planId = java.util.UUID.randomUUID();
var action = new recovery.planning.RecoveryPlan.Action(task,
        recovery.planning.RecoveryPlan.Kind.REPLAN, task, java.util.Set.of(),
        recovery.Impact.Severity.LOW, "requirement-v1");
control.write(planId, j -> control.planner(j).plan(planId, budget, java.util.List.of(action)));
var revised = flow.dispatchTask(project, planId, task);
if (revised.ready(java.time.Instant.now()).contains(revised.actions().get(task))) {
    var completed = flow.dispatchTask(project, planId, task);
}
```

**For custom handlers**, return `RecoveryCoordinator.Result.failed(context, evidenceReferences)` with a `FailureContext` from `dispatch`, `parallel` or a hybrid `step`. The runtime classifies it and chooses a route. The handler implements the selected strategy on the next dispatch. A preclassified `new Result(failureType, evidence)` retains the explicit strategy selection path through `hybrid().revise(...)`. Plain CLI tasks have no recovery plan and continue to use the single-task policy.

The recovery journal commits the receipt, failure memory, route and any revision together. Inspect `control.read().all(RecoveryPlanner.FailureRoute.class)` for the diagnosis, affected IDs, versions and outcome. Replaying the same delivery returns the current plan. Task events and external calls have separate commit boundaries. If a worker stops after a tool call, reconcile its result before recording the outstanding delivery.

### Hybrid planning and attempt history

The CLI uses the deterministic [SDLC planner](agent-runtime/planner/SdlcPlanner.java). For versioned recovery plans, use `control.hybrid()` to access the [hybrid planner](agent-runtime/planner/HybridPlanner.java). The following patterns work together.

| Approach | Role in the Java API |
| --- | --- |
| [Hierarchical planning](https://cdn.aaai.org/AIPS/2002/AIPS02-014.pdf) | Traverse the registered project, workflows and tasks. A host-provided decomposition function turns eligible tasks into actions. |
| [Plan-and-Execute](https://www.langchain.com/blog/planning-agents) | Validate and persist the action DAG before claiming work. Independent branches can run in parallel. |
| [ReAct](https://arxiv.org/abs/2210.03629) | Each call to `step` lets the host select one ready action using prior observations, act once and inspect the updated result. |
| [Reflection](https://arxiv.org/abs/2303.17651) | Inspect evidence, recurring failure signatures and actions requiring alternatives. The host or a model supplies the critique and the proposed change. |
| [Dynamic replanning](https://new.aaai.org/Papers/ICAPS/2006/ICAPS06-022.pdf) | Route evidence automatically or use `revise` for explicit alternatives. Retain unaffected receipts and spent budgets. |

The first claim starts a [PlanAttempt](agent-runtime/recovery/planning/PlanAttempt.java). The recovery journal commits attempt updates alongside action receipts. Read the history with `control.hybrid().observe(planId).reflection().attempts()`. Use a stable strategy name such as `Kafka + Saga` and supply relevant input revisions. Older actions default to their action kind.

The [fingerprints](agent-runtime/recovery/planning/PlanFingerprints.java) ignore plan versions, generated action IDs and collection order. The strategy hash captures action kinds, normalized strategy names, subjects and dependencies. The context hash includes subjects, input revisions, severity and dependency structure. Failure signatures normalize diagnostic text, UUIDs and UTC timestamps while preserving error codes. Supply evidence references separately through the three-argument `RecoveryCoordinator.Result` constructor.

Within a plan, a previous `FAILED` attempt blocks a new version with the same strategy and context. A different input revision or approach can be considered again. Transient infrastructure retries remain subject to the existing budget.

### Strategy similarity, failure memory and loop detection

The recovery planner checks individual actions as well as whole plans. Changing an action ID or revising an unrelated branch cannot hide a previously failed approach.

| Mechanism | Behavior |
| --- | --- |
| [Hybrid semantic matching](agent-runtime/recovery/planning/SemanticStrategySimilarity.java) | Compare structurally relevant failures using normalized text, token overlap and cosine similarity. An exact repeat can be blocked. A high similarity score requests review without declaring equivalence. |
| [Failure memory](agent-runtime/recovery/planning/FailureMemory.java) | The journal retains each action delivery, strategy, normalized failure signature, evidence references and outcome signal. Matching stays within one plan and considers the subject, action kind, input revision, severity and upstream dependencies. The model adapter can consume these records when proposing changes. |
| [Loop detection](agent-runtime/recovery/planning/LoopDetector.java) | Three identical failure signatures or two consecutive repetitions of a sequence such as A–B–A–B put the affected action into `WAITING_FOR_HUMAN`. Independent branches stay eligible. |

Only implementation errors and test defects count toward these loops. Infrastructure retries remain visible in memory and consume budget. Successful action results and explicit human retry or completion decisions reset the local streak. Earlier journal entries remain available for audit. Plans created before action memory was introduced retain their existing whole-plan history.

```java
var reflection = control.hybrid().observe(planId).reflection();
var observations = reflection.memory();
var waitingForReview = reflection.activeLoops(); // action ID to loop signal
```

### PostgreSQL strategy vectors

Apply [strategy-embeddings.sql](scripts/strategy-embeddings.sql) once to a PostgreSQL server with [pgvector](https://github.com/pgvector/pgvector) available. The local CLI demo and the default test suite do not require the extension. The production [PostgresEmbeddings](agent-runtime/state/PostgresEmbeddings.java) adapter requires it for recovery planning. `PostgreSqlEventStore(connection)` uses the same connection for vectors by default. Pass a separate `new PostgresEmbeddings(vectorConnection)` as the second argument to use a dedicated database. The caller owns both connections.

The bundled quantized MiniLM model generates 384-dimensional vectors locally. On Windows use a JDK 21 build with Microsoft Visual C++ runtime 14.40 or later, as described in the [LangChain4j ONNX guide](https://docs.langchain4j.dev/integrations/embedding-models/in-process/). Each row is keyed by project, model revision and SHA-256 of the normalized strategy. The cache is separate from the recovery journal. The adapter embeds missing strategies on demand and compares only eligible candidates using the pgvector cosine distance operator.

The default review policy uses 85% cosine similarity and 15% token overlap. A combined score of at least 0.72 or cosine similarity of at least 0.85 places the action in `WAITING_FOR_HUMAN`. These starting thresholds are configurable through `RecoveryPlanner.Policy.requiresReview`. The journal stores the matched delivery and both scores. Use the human review API with `RETRY` to authorize the proposed method after review.

### Recovery actions and effect receipts

[RecoveryPlanner](agent-runtime/recovery/planning/RecoveryPlanner.java) validates a DAG of required actions plus optional model additions. The default model contributes no actions. Supply a model adapter and an action policy to the coordinator constructor for custom planning. The default policy leaves reexecution and resume to explicit host commands. [ReplanningEngine](agent-runtime/recovery/planning/ReplanningEngine.java) preserves identical subgraphs, retains spent budgets and refuses to replace running work without reconciliation.

Call `control.dispatch` for one action or `control.parallel` for independent branches. Claims commit before the handlers run. The host supplies tool handlers, model calls, negotiation participants and manual decisions. A lost response requests human review. A crashed worker leaves a running claim. Inspect destination evidence before calling `control.record` with its attempt ID. Never repeat the external action just to save a receipt. After the plan completes, call `control.resolve` and recheck holds. `resumeCancelled` can schedule a fresh action for a previously aborted pending execution.

Register steps and effects using [SideEffectTracker](agent-runtime/sideeffect/SideEffectTracker.java) in a committed journal command. [EffectRuntime](agent-runtime/sideeffect/EffectRuntime.java) requires a durable `INTENDED` record before dispatch. It records `IN_PROGRESS` before tool I/O. A graph inference can only suggest an effect. Unknown results hold the affected task until destination verification or a recorded human decision. Compensation runs in reverse dependency order and keeps the original applied receipt. Use idempotent external adapters and retain the stable effect key across recovery.

The [recovery tests](src/test/java/recovery/AdaptiveRecoveryTest.java) include selective pruning, concurrent branches, partial recovery, escalation, stabilization, evidence checks and budget exhaustion. Cross-project dependencies are deferred.

## Event history and recovery

Each [AgentEvent](agent-runtime/domain/AgentEvent.java) carries an event UUID, a task UUID, a sequence number, an [EventType](agent-runtime/domain/EventType.java), a schema version, a timestamp, and a Jackson `JsonNode` payload. New events use schema version 1. Replay stops with an explicit error on an unsupported schema version. The CLI's `version` field reports the last sequence number for the task.

### Atomic appends

[PostgreSqlEventStore](agent-runtime/state/PostgreSqlEventStore.java) writes to four [PostgreSQL tables](agent-runtime/state/EventSchema.java).

| Table | Purpose |
| --- | --- |
| `agent_event` | Stores the ordered history with a UUID primary key, JSONB payload, and unique `(task_id, sequence)` pairs. Sequences start at 1. |
| `recovery_event` | Stores project, workflow, ownership, evidence and recovery events. Each subject has a sequence. A unique task attachment enforces one owner. |
| `agent_stream` | Stores the current version for each task. A new stream starts at version 0. |
| `execution_reservation` | Keeps the current owner, lease, idempotency key, fence, preconditions, outcome, cancellation status and compensation attempt for each execution. The `execution_fence` sequence allocates tokens. |
| `decision_dependency` | Stores the typed edges of accepted decisions. The key is `(task_id, decision_id, dependency_id)` and `idx_dependency_id` indexes resource lookups by dependency and task. |

The first installation of the dependency table backfills earlier acceptances from the most recent snapshot declared in each negotiation. New edge rows commit in the same transaction as the accepting vote and stream version. If projection fails, all three writes roll back.

The caller passes the version it read to `append(event, expectedVersion)`. The event sequence must equal `expectedVersion + 1`. The convenience method `append(event)` derives the expected version from the sequence.

In one transaction, the store initializes a new stream if necessary, increments the version only when the stored value matches the expected version, and inserts the event. If the update affects zero rows, the store throws `ConcurrencyConflictException`. If the insert fails, the transaction rolls back the version change and any new stream row. The scheduler handles result conflicts using the dependency checks above.

For example, if two writers both read version 15, only one can commit event 16. The other writer must reload the stream and check whether its proposed action is still valid.

`StateManager` and `StateReducer` replay events in sequence order to restore the goal, task status, current agent, shared context, resource versions, snapshots, retry count, and last workflow event. Both stores use PostgreSQL's microsecond timestamp precision.

### Demo event sequence

The demo records the following events in order.

```text
TASK_CREATED
PRODUCT_OWNER_STARTED → REQUIREMENT_DEFINED
ARCHITECT_STARTED → DESIGN_COMPLETED
DEVELOPER_STARTED → CODE_GENERATED
TEST_STARTED → TEST_FAILED
FAILURE_CLASSIFIED → RETRY_REQUESTED
DEVELOPER_STARTED → CODE_GENERATED
TEST_STARTED → TEST_PASSED
```

A `RETRY_REQUESTED` event records approved rework. Each role's start event identifies pending execution. Reservation changes do not add workflow events. Local work can resume after an expired lease. External work follows the reconciliation rules above. Startup migrates legacy execution statuses into separate fields using the available receipt data. It cannot reconstruct original lease details overwritten by older compensation attempts. Preserve the reservation table and fencing sequence alongside the event stream when restoring a database.

### Upgrading an existing PostgreSQL cluster

The CLI accepts a UUID or a case-sensitive task name such as `example-1`. It maps names to stable UUIDs using UTF-8 and the prefix `sdlc-task:`. UUIDs retain their original value.

On first access, the runtime migrates the previous `agent_events` table and initializes each stream version from its last contiguous sequence. It preserves the original table as `agent_events_legacy` for text IDs or `agent_events_uuid_legacy` for UUIDs. The archive retains the original submicrosecond timestamp data. Event IDs, sequence numbers, and payloads carry over unchanged. A sequence gap or conflicting task IDs cause the migration to roll back.

## Implementation status

| Area | Current capability | Remaining work |
| --- | --- | --- |
| Agents and execution | Four deterministic Java agents run the calculation, detect a failed assertion and complete a correction. | Connect an LLM, generate source changes, integrate with Git and run an external project's test suite. |
| Reasoning and evidence | Iterative search persists candidate ancestry, hard checks, scores, reservations and authority outcomes. | Supply production evidence adapters and model providers. See [implementation boundaries](#implementation-boundaries). |
| Failure diagnosis and planning | Evidence rules cover six outcomes. Linked failures can revise one recovery branch automatically. | Generalize evidence collection and strategy generation beyond the built-in Developer and Tester alternatives. |
| Governance and impact | Role permissions and retry limits govern task proposals. The [impact policy](agent-runtime/recovery/Impact.java) scores recovery risks, escalates immediately and delays severity reductions. A critical suspension requires human approval even after severity falls. | Connect reviewer authentication and an approval interface. General task proposal risk scoring remains separate from recovery scoring. |
| State and execution | PostgreSQL replay restores task progress and recovery records. Reservations, leases and fencing protect result publication. | External services must enforce preconditions and idempotency keys and provide evidence for reconciliation. |
| Context and negotiation | Agents exchange persistent, bounded messages. The runtime checks tracked dependencies and identifies participants for selective renegotiation. | The host must register external dependencies, coordinate messages and apply accepted replacements. Fully automatic renegotiation remains partial. |
| Recovery planning and resume | The planner checks action dependencies and budgets, preserves unaffected results during replanning and supports parallel dispatch. A completed plan can reschedule an aborted pending execution. | The host drives handlers and review decisions. General automatic workflow resumption, a background recovery worker and cross-project dependencies remain open. |

## Verification

The default suite injects a [mock strategy vector store](src/test/java/recovery/MockStrategyVectorStore.java). Other PostgreSQL tests still use the embedded server. Run the separate [pgvector integration test](src/test/java/state/PgVectorIT.java) with Docker available. Testcontainers starts a disposable `pgvector/pgvector:pg18` instance and checks the schema, deduplication, project isolation and cosine scores across two connections.

```powershell
mvn "-Dtest=PgVectorIT" test
```

The latest recorded Maven run passed **138 tests**, including **27 reasoning tests**, with zero failures, errors or skips. The separate restart check also passed.

Run `mvn "-Dtest=ReasoningEngineTest,SearchRulesTest" test` for the reasoning suite. It exercises graph merges, repair, duplicates, beam limits, MCTS feedback, authority and policy, concurrent budget claims, weighted and Pareto ranking, context changes and PostgreSQL reconnect.

`mvn clean verify` builds the JAR and tests the normal workflow, policy decisions, dependency invalidation, negotiation rules, budgets, transitive decision invalidation, selective renegotiation, execution guards, provenance, lease transfer, cancellation races, reconciliation, compensation retries, concurrent writers, transaction rollback, schema upgrades, and recovery from every event boundary in the demo.

Artifact tests cover local version history, content integrity, concurrent writes and replay of a 10 MiB document through PostgreSQL. The MinIO SDK test sends signed requests to a loopback HTTP test server. It requires no live MinIO credentials.

After building the JAR, run the restart check in PowerShell.

```powershell
.\scripts\verify-restart.ps1
```

The script launches separate JVM processes against a fresh PostgreSQL cluster under `target`. It verifies that the task resumes after a failed test, completes the scheduled fix, and produces no duplicate events when run again. It leaves the default data directory untouched.
