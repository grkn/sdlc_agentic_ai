package domain;

import java.util.Set;

/** Opt in only when all decision inputs come from the managed context and fixed action metadata. */
public interface ContextAwareAgent extends Agent {
    Set<String> dependencies(Action action);
}
