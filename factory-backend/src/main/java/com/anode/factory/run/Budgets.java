package com.anode.factory.run;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Whether a run may be dispatched now. A run reserves its budget when claimed; a finished run counts
 * for its reported cost, or for its reservation when the cost is unknown (lost worker). Work held
 * back by a budget or by the pause stays queued: it continues once the budget allows again.
 */
@Service
public class Budgets {

    /** What is decided and spent now. */
    public record State(boolean paused, BigDecimal dailyUsd, BigDecimal workOrderUsd, BigDecimal spentTodayUsd,
                        String updatedBy, Instant updatedAt) {}

    /** A work order's own budget, raised above the factory's per-work-order cap. */
    public record Raised(BigDecimal usd, String by, Instant at) {}

    /** Who paused one work order, and when. */
    public record Hold(String by, Instant at) {}

    private final FactoryStateRepository states;
    private final RunRepository runs;
    private final JdbcClient jdbc;
    private final com.anode.factory.worker.ClaudeBilling claude;
    private final Clock clock;

    Budgets(FactoryStateRepository states, RunRepository runs, JdbcClient jdbc,
            com.anode.factory.worker.ClaudeBilling claude, Clock clock) {
        this.claude = claude;
        this.states = states;
        this.runs = runs;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public State state() {
        FactoryState state = row();
        return new State(state.paused(), state.dailyUsd(), state.workOrderUsd(), spentToday(), state.updatedBy(),
                state.updatedAt());
    }

    boolean paused() {
        return row().paused();
    }

    /** Why a run reserving {@code reservation} cannot be dispatched for the work order now, if it cannot. */
    Optional<String> refusal(UUID workOrderId, BigDecimal reservation) {
        FactoryState state = row();
        if (state.paused()) {
            return Optional.of("factory paused");
        }
        if (reservation.signum() > 0) { // an agent run: it needs Claude
            Optional<Instant> exhausted = claude.exhaustedUntil();
            if (exhausted.isPresent()) {
                return Optional.of("Claude subscription quota exhausted until " + exhausted.get());
            }
        }
        Optional<Hold> hold = hold(workOrderId);
        if (hold.isPresent()) {
            return Optional.of("work order paused by " + hold.get().by());
        }
        BigDecimal cap = raised(workOrderId).map(Raised::usd).orElse(state.workOrderUsd());
        if (exceeds(cap, runs.spentBy(workOrderId), reservation)) {
            return Optional.of("work-order budget of " + cap + " USD reached");
        }
        if (exceeds(state.dailyUsd(), spentToday(), reservation)) {
            return Optional.of("daily budget of " + state.dailyUsd() + " USD reached");
        }
        return Optional.empty();
    }

    @Transactional
    public State pause(boolean paused, String by) {
        row().pause(paused, by, clock.instant());
        return state();
    }

    @Transactional
    public State budgets(BigDecimal dailyUsd, BigDecimal workOrderUsd, String by) {
        row().budgets(dailyUsd, workOrderUsd, by, clock.instant());
        return state();
    }

    /** What the work order may spend: its own raised budget, else the factory's cap (null: none). */
    public BigDecimal capOf(UUID workOrderId) {
        return raised(workOrderId).map(Raised::usd).orElse(row().workOrderUsd());
    }

    public BigDecimal spentBy(UUID workOrderId) {
        return runs.spentBy(workOrderId);
    }

    public Optional<Raised> raised(UUID workOrderId) {
        return jdbc.sql("select usd, raised_by, raised_at from work_order_budgets where work_order_id = :id")
                .param("id", workOrderId)
                .query((rs, i) -> new Raised(rs.getBigDecimal(1), rs.getString(2), rs.getTimestamp(3).toInstant()))
                .optional();
    }

    /** Gives one work order more room than the cap; a budget only goes up (lowering it would strand its runs). */
    @Transactional
    public Raised raise(UUID workOrderId, BigDecimal usd, String by) {
        BigDecimal current = capOf(workOrderId);
        if (usd == null || usd.signum() <= 0 || (current != null && usd.compareTo(current) <= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The budget only goes up" + (current == null ? "" : " (now " + current + " USD)"));
        }
        jdbc.sql("""
                insert into work_order_budgets (work_order_id, usd, raised_by, raised_at) values (:id, :usd, :by, :at)
                on conflict (work_order_id) do update set usd = excluded.usd, raised_by = excluded.raised_by,
                  raised_at = excluded.raised_at""")
                .param("id", workOrderId).param("usd", usd).param("by", by)
                .param("at", java.sql.Timestamp.from(clock.instant())).update();
        return raised(workOrderId).orElseThrow();
    }

    public Optional<Hold> hold(UUID workOrderId) {
        return jdbc.sql("select held_by, held_at from work_order_holds where work_order_id = :id")
                .param("id", workOrderId)
                .query((rs, i) -> new Hold(rs.getString(1), rs.getTimestamp(2).toInstant()))
                .optional();
    }

    /** Holds back the work order's runs (running ones finish); false if it was already held. */
    @Transactional
    public boolean hold(UUID workOrderId, String by) {
        return jdbc.sql("""
                insert into work_order_holds (work_order_id, held_by, held_at) values (:id, :by, :at)
                on conflict do nothing""")
                .param("id", workOrderId).param("by", by).param("at", java.sql.Timestamp.from(clock.instant()))
                .update() == 1;
    }

    /** False if it was not held. */
    @Transactional
    public boolean release(UUID workOrderId) {
        return jdbc.sql("delete from work_order_holds where work_order_id = :id").param("id", workOrderId).update() == 1;
    }

    private static boolean exceeds(BigDecimal cap, BigDecimal spent, BigDecimal reservation) {
        return cap != null && spent.add(reservation).compareTo(cap) > 0;
    }

    /** Since midnight in the clock's zone. */
    private BigDecimal spentToday() {
        return runs.spentSince(LocalDate.now(clock).atStartOfDay(clock.getZone()).toInstant());
    }

    private FactoryState row() {
        return states.findById(FactoryState.ID).orElseThrow();
    }
}
