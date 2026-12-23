package com.anode.factory.workorder;

import com.anode.factory.project.Project;
import com.anode.factory.project.Projects;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * {@code resolve-scope}: the repositories a work order on a project works on, chosen from the project by the
 * classifier's scope (repository keys or tags). Nothing matched: {@code scope.resolved} is false, for a scope gate to
 * let a person choose. A work order on one repository has its scope already.
 */
@Component
class ScopeAction implements FactoryAction {

    private final WorkOrderRepository workOrders;
    private final ScopedRepositories scoped;
    private final Projects projects;
    private final Clock clock;

    ScopeAction(WorkOrderRepository workOrders, ScopedRepositories scoped, Projects projects, Clock clock) {
        this.workOrders = workOrders;
        this.scoped = scoped;
        this.projects = projects;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "resolve-scope";
    }

    @Override
    public Result execute(Context context) {
        WorkOrder workOrder = workOrders.findById(context.workOrderId()).orElseThrow();
        if (workOrder.project() == null || scoped.existsByWorkOrderId(workOrder.id())) {
            return Result.proceed(Map.of("scope.resolved", true));
        }
        Project project = projects.get(workOrder.project());
        List<String> scope = context.facts().get("scope") instanceof List<?> list
                ? list.stream().map(String::valueOf).toList() : List.of();
        List<Project.Member> selected = projects.select(project, scope);
        if (selected.isEmpty()) {
            return Result.proceed(Map.of("scope.resolved", false));
        }
        record(workOrder, selected, scoped, clock);
        return Result.proceed(Map.of("scope.resolved", true,
                "scope.repositories", selected.stream().map(Project.Member::repository).toList()));
    }

    /** The work order's repositories from now on, in the project's order; the first one is its own. */
    static void record(WorkOrder workOrder, List<Project.Member> selected, ScopedRepositories scoped, Clock clock) {
        for (int i = 0; i < selected.size(); i++) {
            scoped.save(new ScopedRepository(workOrder.id(), selected.get(i).repository(), i, selected.get(i).tags()));
        }
        workOrder.scoped(selected.getFirst().repository(), clock.instant());
    }
}
