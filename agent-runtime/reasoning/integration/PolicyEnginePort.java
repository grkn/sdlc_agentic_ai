package reasoning.integration;

import agents.AgentRegistry;
import classifier.*;
import domain.*;
import negotiation.*;
import planner.Planner;
import policy.PolicyEngine;
import reasoning.domain.*;
import recovery.*;
import java.util.*;
import static reasoning.integration.DecisionAuthorityPort.*;

/** The host cannot turn a domain approval into a task transition. */
public record PolicyEnginePort(ContextManagerPort contexts, PolicyEngine policy, Planner planner,
                               AgentRegistry agents, NegotiationEngine negotiations,
                               DecisionAuthorityPort authority, String version) {
    public record Submission(Decision outcome, boolean submitted) {}
    public Submission submit(ReasoningSession session, ReasoningNode n) {
        if (!n.eligible() || !session.settings().policyVersion().equals(version)) return new Submission(Decision.REJECT,false);
        var task = session.context().snapshot().taskId();
        var states = contexts.states();
        var state = states.load(task);
        var transition = proposal(state);
        if (transition == null || !contexts.valid(session.context())) return new Submission(Decision.ESCALATE,false);
        var permission = policy.evaluate(state,transition);
        if (!permission.allowed()) return new Submission(Decision.REJECT,false);
        if (permission.requiresHumanApproval()) return new Submission(Decision.ESCALATE,false);
        var action = Action.valueOf(transition.action());
        var sender = agents.forAction(action);
        states.executionGuard().check(state,action);
        var id = Journal.key("reasoning-decision/" + session.id());
        var refs = new LinkedHashSet<String>();
        refs.add("reasoning:" + session.id() + "/" + n.id());
        n.evaluation.evidence().stream().map(EvaluationResult.Evidence::reference)
                .filter(ref -> ref.length() <= 256).limit(7).forEach(refs::add);
        var message = new NegotiationMessage(Journal.key("proposal/" + id), Journal.key("negotiation/" + id),
                sender.getName(), id, NegotiationMessageType.PROPOSAL, "Consider candidate " + n.id() +
                " for " + transition.action(), List.copyOf(refs), 1, n.candidate.createdAt());
        if (!authority.permits(sender,message)) return new Submission(Decision.REJECT,false);
        var ruling = Objects.requireNonNull(authority.submit(new Proposal(id,session,n.candidate,n.evaluation)));
        var latest = states.load(task);
        if (!contexts.valid(session.context()) || latest.agentState().version() != state.agentState().version())
            return new Submission(Decision.ESCALATE,true);
        var recheck = policy.evaluate(latest, transition);
        if (!recheck.allowed() || recheck.requiresHumanApproval() || !authority.permits(sender,message))
            return new Submission(Decision.ESCALATE,true);
        states.executionGuard().check(latest,action);
        if (ruling == Decision.REQUEST_NEGOTIATION) {
            var deps = new HashMap<String,decision.DependencyType>();
            session.context().snapshot().dependencies().forEach(d -> deps.put(d.resourceId(),decision.DependencyType.HARD));
            session.context().requirements().decisions().forEach(d -> deps.put("decision:" + d,decision.DependencyType.HARD));
            negotiations.submit(latest,sender,message,deps,new decision.DecisionProvenance.Generation(
                    session.settings().model(), session.strategyFingerprint(), version));
        }
        return new Submission(ruling,true);
    }

    private TransitionProposal proposal(AgentRuntimeState state) {
        if (state.lastEvent() == null || state.agentState().status() == TaskStatus.COMPLETED) return null;
        FailureClassification failure = null;
        if (state.lastEvent().type() == EventType.FAILURE_CLASSIFIED) {
            failure = FailureClassification.fromEvent(state.lastEvent());
        }
        var proposals = planner.createPlan(state,failure).proposals();
        return proposals.size() == 1 ? proposals.getFirst() : null;
    }
}
