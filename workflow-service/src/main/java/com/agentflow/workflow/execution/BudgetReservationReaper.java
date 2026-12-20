package com.agentflow.workflow.execution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 预占泄漏回收（AF3-07）：进程在预占与结算之间崩溃（尤其试跑没有执行行可被看护收口）时，
 * 超时未结算的 budget_reservation 会被释放，避免额度被永久占用。
 */
@Component
public class BudgetReservationReaper {

    private static final Logger log = LoggerFactory.getLogger(BudgetReservationReaper.class);

    private final BudgetService budgets;
    private final int staleHours;
    private final int batch;

    public BudgetReservationReaper(
            BudgetService budgets,
            @Value("${agentflow.budget.reservation-stale-hours:24}") int staleHours,
            @Value("${agentflow.budget.reservation-reap-batch:200}") int batch) {
        this.budgets = budgets;
        this.staleHours = Math.max(1, staleHours);
        this.batch = Math.max(1, batch);
    }

    @Scheduled(fixedDelayString = "${agentflow.budget.reservation-reap-interval-ms:300000}",
            initialDelayString = "${agentflow.budget.reservation-reap-initial-delay-ms:60000}")
    public void reap() {
        try {
            int released = budgets.releaseStaleReservations(staleHours, batch);
            if (released > 0) {
                log.warn("released {} stale budget reservation(s) older than {}h",
                        released, staleHours);
            }
        } catch (RuntimeException e) {
            log.warn("budget reservation reap failed: {}", e.toString());
        }
    }
}