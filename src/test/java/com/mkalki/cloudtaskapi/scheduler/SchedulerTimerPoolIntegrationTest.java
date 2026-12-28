package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.config.IntegrationTestConfig;
import com.mkalki.cloudtaskapi.schedule.ScheduleFirer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * With the default api,scheduler roles the WebSocket broker brings its own TaskScheduler. The job timers must not run
 * on it, and a slow timer must not hold up the others: the reconciler and the schedule firer are both made to hang,
 * and the promoter must keep running. That only works if the pool has a thread for each of the four timers.
 *
 * <p>The beans are wrapped in spies before the timers start (a BeanPostProcessor), because stubbing a spy while other
 * threads already call it is not safe in Mockito.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "cloudtask.scheduler.enabled=true",
        "cloudtask.scheduler.poll-interval=PT0.05S",
        "cloudtask.scheduler.reconcile-interval=PT0.2S"
})
class SchedulerTimerPoolIntegrationTest extends IntegrationTestConfig {

    private static final Set<String> PROMOTER_THREADS = ConcurrentHashMap.newKeySet();
    private static final Set<String> FIRER_THREADS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger HANGING_RECONCILES = new AtomicInteger();
    private static final AtomicInteger HANGING_FIRES = new AtomicInteger();
    private static final AtomicInteger PROMOTES_WHILE_BOTH_HANG = new AtomicInteger();
    private static final CountDownLatch RELEASE = new CountDownLatch(1);

    @TestConfiguration
    static class TimerProbes {

        @Bean
        static BeanPostProcessor timerProbe() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof JobPromoter promoter) {
                        JobPromoter probe = spy(promoter);
                        doAnswer(invocation -> {
                            PROMOTER_THREADS.add(Thread.currentThread().getName());
                            if (HANGING_RECONCILES.get() > 0 && HANGING_FIRES.get() > 0) {
                                PROMOTES_WHILE_BOTH_HANG.incrementAndGet();
                            }
                            return invocation.callRealMethod();
                        }).when(probe).promoteDue();
                        return probe;
                    }
                    if (bean instanceof QueueReconciler reconciler) {
                        QueueReconciler probe = spy(reconciler);
                        doAnswer(invocation -> {
                            // Only a timer run hangs; the startup run on the main thread goes through.
                            if (Thread.currentThread().getName().startsWith("job-timer-")) {
                                HANGING_RECONCILES.incrementAndGet();
                                RELEASE.await(30, TimeUnit.SECONDS);
                            }
                            return invocation.callRealMethod();
                        }).when(probe).reconcile();
                        return probe;
                    }
                    if (bean instanceof ScheduleFirer firer) {
                        ScheduleFirer probe = spy(firer);
                        doAnswer(invocation -> {
                            FIRER_THREADS.add(Thread.currentThread().getName());
                            HANGING_FIRES.incrementAndGet();
                            RELEASE.await(30, TimeUnit.SECONDS);
                            return invocation.callRealMethod();
                        }).when(probe).fireDue();
                        return probe;
                    }
                    return bean;
                }
            };
        }
    }

    @Autowired
    @Qualifier("jobTimerScheduler")
    private TaskScheduler jobTimerScheduler;

    @Autowired
    @Qualifier("messageBrokerTaskScheduler")
    private TaskScheduler brokerScheduler;

    @AfterAll
    static void releaseTheHangingTimers() {
        RELEASE.countDown();
    }

    @Test
    void theJobTimersRunOnTheirOwnPoolAndSlowTimersDoNotStarveTheOthers() {
        assertThat(jobTimerScheduler).isNotSameAs(brokerScheduler);

        await().atMost(Duration.ofSeconds(10)).until(() -> HANGING_RECONCILES.get() > 0 && HANGING_FIRES.get() > 0);
        await().atMost(Duration.ofSeconds(10)).until(() -> PROMOTES_WHILE_BOTH_HANG.get() >= 5);

        assertThat(PROMOTER_THREADS).isNotEmpty()
                .allSatisfy(name -> assertThat(name).startsWith("job-timer-"));
        assertThat(FIRER_THREADS).isNotEmpty()
                .allSatisfy(name -> assertThat(name).startsWith("job-timer-"));
    }
}
