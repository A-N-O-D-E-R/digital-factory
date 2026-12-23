package com.anode.factory.workorder;

import java.util.Map;
import java.util.UUID;

/**
 * A built-in factory step action (push-branch, open-draft-pr, merge...). Implementations live in
 * the modules owning the integrations; they are called with the work order locked.
 */
public interface FactoryAction {

    /** Action name used in workflow definitions. */
    String name();

    Result execute(Context context);

    /** What the action knows about the work order it acts on. */
    /**
     * {@code scope}: the repositories of a work order on several (in merge-order-agnostic project order), with their
     * PRs; empty for a work order on one repository ({@code repository}, its PR in the facts).
     */
    record Context(UUID workOrderId, String repository, String branch, String title, String stepId, int visit,
                   Map<String, Object> facts, Map<String, Object> with, java.util.List<ScopedRepository> scope) {

        public Context(UUID workOrderId, String repository, String branch, String title, String stepId, int visit,
                       Map<String, Object> facts, Map<String, Object> with) {
            this(workOrderId, repository, branch, title, stepId, visit, facts, with, java.util.List.of());
        }

        /** Whether the work spans several repositories. */
        public boolean multi() {
            return scope.size() > 1;
        }
    }

    /** Proceed (with new facts), wait to be resumed, or fail the work order. */
    sealed interface Result {
        record Proceed(Map<String, Object> facts) implements Result {}

        record Wait() implements Result {}

        record Fail(String reason) implements Result {}

        static Result proceed() {
            return new Proceed(Map.of());
        }

        static Result proceed(Map<String, Object> facts) {
            return new Proceed(facts);
        }

        static Result waitForEvent() {
            return new Wait();
        }

        static Result fail(String reason) {
            return new Fail(reason);
        }
    }
}
