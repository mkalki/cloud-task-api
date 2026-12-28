package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.schedule.ScheduleFirer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Starts the promote loop, the reaper and the reconciler. Kept apart from the logic classes so tests can
 * switch the timers off (cloudtask.scheduler.enabled=false) and call the logic directly.
 * A failure is logged and the next tick tries again: Redis being down must not kill the loop.
 */
@Component
@Profile("scheduler")
@ConditionalOnProperty(prefix = "cloudtask.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SchedulerTriggers {

    private static final Logger log = LoggerFactory.getLogger(SchedulerTriggers.class);

    private final JobPromoter promoter;
    private final JobReaper reaper;
    private final QueueReconciler reconciler;

    private final ScheduleFirer scheduleFirer;

    public SchedulerTriggers(
            JobPromoter promoter, JobReaper reaper, QueueReconciler reconciler, ScheduleFirer scheduleFirer) {
        this.promoter = promoter;
        this.reaper = reaper;
        this.reconciler = reconciler;
        this.scheduleFirer = scheduleFirer;
    }

    @Scheduled(fixedDelayString = "${cloudtask.scheduler.poll-interval:PT1S}")
    void fireSchedules() {
        try {
            scheduleFirer.fireDue();
        } catch (RuntimeException e) {
            log.warn("schedule run failed, will retry: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${cloudtask.scheduler.poll-interval:PT1S}")
    void promote() {
        try {
            promoter.promoteDue();
        } catch (RuntimeException e) {
            log.warn("promote run failed, will retry: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${cloudtask.scheduler.reaper-interval:PT5S}")
    void reap() {
        try {
            reaper.reap();
        } catch (RuntimeException e) {
            log.warn("reaper run failed, will retry: {}", e.toString());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void reconcileOnStartup() {
        reconcile();
    }

    @Scheduled(
            initialDelayString = "${cloudtask.scheduler.reconcile-interval:PT60S}",
            fixedDelayString = "${cloudtask.scheduler.reconcile-interval:PT60S}")
    void reconcilePeriodically() {
        reconcile();
    }

    private void reconcile() {
        try {
            reconciler.reconcile();
        } catch (RuntimeException e) {
            log.warn("reconcile run failed, will retry: {}", e.toString());
        }
    }
}
