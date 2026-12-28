package com.mkalki.cloudtaskapi.config.role;

import com.mkalki.cloudtaskapi.scheduler.SchedulerProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * The {@code scheduler} role (promotes due jobs, reaps expired leases, reconciles the queues). It switches on
 * Spring's @Scheduled support and binds cloudtask.scheduler.*. The beans themselves live in the scheduler package.
 *
 * <p>The timers get their own thread pool. Without it, Spring picks whatever single TaskScheduler bean exists: in the
 * api role that is the WebSocket broker's {@code messageBrokerTaskScheduler} (shared with STOMP heart-beats), and in
 * a scheduler-only JVM it is Boot's default pool of one thread, where a slow reconcile delays every promote.
 */
@Configuration(proxyBeanMethods = false)
@Profile("scheduler")
@EnableScheduling
@EnableConfigurationProperties(SchedulerProperties.class)
public class SchedulerRoleConfig {

    /** One thread per timer in SchedulerTriggers: promote, reap, reconcile and schedule fires never wait for each other. */
    static final int TIMER_THREADS = 4;

    @Bean
    ThreadPoolTaskScheduler jobTimerScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(TIMER_THREADS);
        scheduler.setThreadNamePrefix("job-timer-");
        // On shutdown let a run that has started finish (each run is short and its SQL is fenced anyway).
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    @Bean
    SchedulingConfigurer jobTimersUseTheirOwnPool(@Qualifier("jobTimerScheduler") ThreadPoolTaskScheduler scheduler) {
        return registrar -> registrar.setTaskScheduler(scheduler);
    }
}
