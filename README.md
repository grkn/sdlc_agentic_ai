# SDLC Agent Runtime

SDLC Agent Runtime coordinates four agents through a software development task. The Product Owner defines success, the Architect chooses a design, the Developer implements it, and the Tester checks the result. When a test fails, the runtime uses evidence to decide who should investigate and whether the proposed fix can run automatically.

The project is a **Java 21 modular monolith** packaged as one executable JAR. Embedded PostgreSQL stores the event history so a later process can resume the task. The demo uses deterministic Java agents and a two-item calculation to exercise the full workflow.

[Quick start](#quick-start) · [Architecture](#architecture) · [Agent workflow](#agent-workflow) · [Implementation status](#implementation-status) · [Verification](#verification)

## Project overview

The demo starts with a simple requirement. The total of 90 and 10 must be 100. The first implementation returns 90. The runtime compares the requirement, the design and the test result, then sends the task back to the Developer. The Tester runs again and confirms the corrected result.

Three mechanisms let the runtime handle changes during a task.

- **[Event sourcing](#event-history-and-recovery)** records each step so the runtime can reconstruct the task after a restart.
- **[Resource versions](#resource-versions-and-cognitive-retries)** tell the runtime whether a decision still holds when another agent changes shared data.
- **[Structured negotiation](#structured-negotiation)** gives agents an optional way to challenge a proposal, provide evidence and reach a decision within a budget.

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
| [context](agent-runtime/context/) | Tracks resource versions and checks whether prior decisions remain valid. |
| [negotiation](agent-runtime/negotiation/) | Validates messages, enforces budgets and records consensus or escalation. |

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

## Resource versions and cognitive retries

A **cognitive retry** means running an agent again to reconsider its decision. If a concurrent edit leaves the decision valid, the scheduler can retry just the database write. Neither operation consumes a Developer rework attempt.

The stream version orders every event for a task. Each top-level shared-context key also has its own [ContextDependency](agent-runtime/domain/ContextDependency.java). Its version starts at 1 and advances only when the SHA-256 hash of its JSON value changes. Object keys are sorted before hashing. Restoring a previous value restores the hash but advances the resource version again.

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

When an agent result encounters a concurrent write, the scheduler reloads the task. If the same action is pending and its output keys are untouched, it retries the append with the original decision when dependencies still match. Otherwise, changed or incomplete inputs require a fresh execution for managed agents. These retries leave the Developer rework count unchanged. Superseded actions, conflicting output writes, unmanaged agents, and conflicts that persist after two retries surface a concurrency error.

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
engine.submit("review", architect, proposal);
var acceptance = new NegotiationMessage(UUID.randomUUID(), negotiationId, tester.getName(),
        decisionId, NegotiationMessageType.ACCEPTANCE, "The overflow test passes",
        List.of("test:overflow"), 1, Instant.now());
var session = engine.submit("review", tester, acceptance);
// session.status() == NegotiationSession.Status.ACCEPTED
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

### Limits and recovery

- The default [budget](agent-runtime/negotiation/NegotiationBudget.java) allows three rounds, 4,096 token units and five minutes. Each argument is limited to 2,048 characters with up to eight references of 256 characters each. Repeated arguments are rejected after normalizing case and whitespace.
- The local token estimate charges one unit per UTF-8 byte of argument and evidence references. Supply a model tokenizer through the engine constructor for model-specific accounting. Use the same counting and decision policies on all workers.
- Time starts at the runtime's first committed proposal timestamp. Reading a session or submitting a message checks its deadline. A host scheduler can call `engine.expireDue(taskId)` to close idle sessions. The CLI runs no background timer.
- The [ConflictResolver](agent-runtime/negotiation/ConflictResolver.java) escalates exhausted budgets by default. It can also reject. An over-budget opening proposal is refused. Later over-budget messages are excluded from the transcript.
- Accepted messages use their message UUID as the event ID. Resending the identical message returns the latest session without a second charge. Reusing the ID with changed content fails. Concurrent writers revalidate against the latest committed events after a version conflict, with up to four retries.
- `NEGOTIATION_MESSAGE` records the message, budget, cumulative cost and outcome together. `NEGOTIATION_CLOSED` records a closure without an incoming message. `engine.session(taskId, negotiationId)` reconstructs the session in stream order after a restart. The last workflow step, retry count and resource versions remain intact.

## Event history and recovery

Each [AgentEvent](agent-runtime/domain/AgentEvent.java) carries an event UUID, a task UUID, a sequence number, an [EventType](agent-runtime/domain/EventType.java), a schema version, a timestamp, and a Jackson `JsonNode` payload. New events use schema version 1. Replay stops with an explicit error on an unsupported schema version. The CLI's `version` field reports the last sequence number for the task.

### Atomic appends

[PostgreSqlEventStore](agent-runtime/state/PostgreSqlEventStore.java) writes to two [PostgreSQL tables](agent-runtime/state/EventSchema.java).

| Table | Purpose |
| --- | --- |
| `agent_event` | Stores the ordered history with a UUID primary key, JSONB payload, and unique `(task_id, sequence)` pairs. Sequences start at 1. |
| `agent_stream` | Stores the current version for each task. A new stream starts at version 0. |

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

A `RETRY_REQUESTED` event records approved rework. Each role's start event identifies pending execution. If the process stops before the result is recorded, the action can run again with the same execution ID. The demo calculations have no external side effects. When integrating external tools, use the execution ID to prevent duplicate effects.

Run only one worker per task at a time.

### Upgrading an existing PostgreSQL cluster

The CLI accepts a UUID or a case-sensitive task name such as `example-1`. It maps names to stable UUIDs using UTF-8 and the prefix `sdlc-task:`. UUIDs retain their original value.

On first access, the runtime migrates the previous `agent_events` table and initializes each stream version from its last contiguous sequence. It preserves the original table as `agent_events_legacy` for text IDs or `agent_events_uuid_legacy` for UUIDs. The archive retains the original submicrosecond timestamp data. Event IDs, sequence numbers, and payloads carry over unchanged. A sequence gap or conflicting task IDs cause the migration to roll back.

## Implementation status

| Area | Current capability | Remaining work |
| --- | --- | --- |
| Agents and execution | Four deterministic Java agents run the calculation, detect a failed assertion and complete a correction. | Connect an LLM, generate source changes, integrate with Git and run an external project's test suite. |
| Failure diagnosis and planning | Evidence rules cover six failure types. The demo exercises automatic Developer rework. | Extend diagnosis and planning beyond the calculation scenario. |
| Governance | Policy checks enforce permissions and retry limits. Rejections and approval requests pause the workflow. | Add an interface to collect approvals and resume work. [RiskAssessment](agent-runtime/policy/RiskAssessment.java) defines the data model only. Risk scoring is still pending. |
| State and recovery | PostgreSQL stores events atomically. Replay restores task state, pending work and resource snapshots. | External tools will need to handle repeated execution IDs safely. |
| Context and negotiation | The scheduler validates tracked dependencies. Agents can exchange bounded, persistent messages through the negotiation API. | Track external inputs and integrate model-specific token counting when connecting an LLM. |

## Verification

The latest recorded Maven run passed **42 tests** with zero failures, errors or skips. The separate restart check also passed.

`mvn clean verify` builds the JAR and tests the normal workflow, policy decisions, dependency invalidation, negotiation rules and budgets, concurrent writers, transaction rollback, schema upgrades, and recovery from every event boundary in the demo.

After building the JAR, run the restart check in PowerShell.

```powershell
.\scripts\verify-restart.ps1
```

The script launches separate JVM processes against a fresh PostgreSQL cluster under `target`. It verifies that the task resumes after a failed test, completes the scheduled fix, and produces no duplicate events when run again. It leaves the default data directory untouched.
