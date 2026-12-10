package com.example.globalnewsenginev1.stories.snapshot;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SnapshotMaintenanceSchedulingTests {
    @Test
    void maintenanceRunsWhileTheBootSchedulerIsBlockedAndOrdinaryJobsRemainSerial() {
        var probes = new ScheduledProbes();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(SchedulingEnabled.class, SnapshotMaintenanceSchedulingConfiguration.class)
                .withBean(ScheduledProbes.class, () -> probes)
                .run(context -> {
                    try {
                        assertThat(context).hasNotFailed();
                        assertThat(context.getBeansOfType(TaskScheduler.class))
                                .containsOnlyKeys("taskScheduler", "snapshotMaintenanceScheduler");
                        var ordinary = context.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
                        var maintenance = context.getBean("snapshotMaintenanceScheduler", ThreadPoolTaskScheduler.class);
                        assertThat(context.getBean(TaskScheduler.class)).isSameAs(ordinary);
                        assertThat(ordinary.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
                        assertThat(maintenance.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
                        assertThat(probes.foregroundStarted.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(probes.maintenanceDuringForeground.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(probes.ordinaryRan.getCount()).isOne();
                        assertThat(probes.maintenanceThread.get()).isNotSameAs(probes.foregroundThread.get());
                        assertThat(probes.maintenanceThread.get().getName()).startsWith("snapshot-maintenance-");
                        probes.releaseForeground.countDown();
                        assertThat(probes.ordinaryRan.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(probes.ordinaryThread.get()).isSameAs(probes.foregroundThread.get());
                    } finally {
                        probes.releaseForeground.countDown();
                    }
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulingEnabled { }

    static class ScheduledProbes {
        final CountDownLatch foregroundStarted = new CountDownLatch(1);
        final CountDownLatch releaseForeground = new CountDownLatch(1);
        final CountDownLatch maintenanceDuringForeground = new CountDownLatch(1);
        final CountDownLatch ordinaryRan = new CountDownLatch(1);
        final AtomicReference<Thread> foregroundThread = new AtomicReference<>();
        final AtomicReference<Thread> maintenanceThread = new AtomicReference<>();
        final AtomicReference<Thread> ordinaryThread = new AtomicReference<>();

        @Scheduled(fixedDelay = 60_000)
        void foreground() throws InterruptedException {
            foregroundThread.set(Thread.currentThread());
            foregroundStarted.countDown();
            releaseForeground.await();
        }

        @Scheduled(fixedDelay = 10)
        void ordinary() {
            if (foregroundStarted.getCount() == 0) {
                ordinaryThread.compareAndSet(null, Thread.currentThread());
                ordinaryRan.countDown();
            }
        }

        @Scheduled(scheduler = "snapshotMaintenanceScheduler", fixedDelay = 10)
        void maintenance() {
            if (foregroundStarted.getCount() == 0 && releaseForeground.getCount() != 0) {
                maintenanceThread.compareAndSet(null, Thread.currentThread());
                maintenanceDuringForeground.countDown();
            }
        }
    }
}
