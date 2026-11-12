package com.foodmate.infrastructure.coordination.redis;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.runtime.admission.AgentAdmissionService;
import com.foodmate.application.runtime.admission.impl.AgentAdmissionServiceImpl;
import com.foodmate.application.runtime.admission.port.out.AdmissionCoordinationPort;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Runs a configurable admission stress test against the Redis adapter. */
@EnabledIfSystemProperty(named = "foodmate.redis-stress", matches = "true")
class M14AdmissionLongStressTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(M14AdmissionLongStressTest.class);
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        factory = new LettuceConnectionFactory("localhost", 6380);
        factory.setPassword("foodmate-redis-change-me");
        factory.setDatabase(15);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        clearCoordinationKeys();
    }

    @AfterEach
    void tearDown() {
        clearCoordinationKeys();
        factory.destroy();
    }

    @Test
    void sustainedAdmissionReportsPercentilesAndNoGlobalLimitViolation() throws Exception {
        int seconds = Integer.getInteger("foodmate.stress.seconds", 30);
        int workers = Integer.getInteger("foodmate.stress.workers", 32);
        int users = Integer.getInteger("foodmate.stress.users", 24);
        int holdMillis = Integer.getInteger("foodmate.stress.hold-ms", 0);
        assertTrue(seconds > 0 && workers > 0 && users > 0 && holdMillis >= 0);

        AgentAdmissionService instanceA = service();
        AgentAdmissionService instanceB = service();
        ExecutorService executor =
                new ThreadPoolExecutor(
                        workers,
                        workers,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new LinkedBlockingQueue<>(workers * 2),
                        runnable -> {
                            Thread thread = new Thread(runnable, "foodmate-admission-stress");
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.CallerRunsPolicy());
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        long endNanos = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        ConcurrentLinkedQueue<Long> latencies = new ConcurrentLinkedQueue<>();
        Set<String> activeRuns = ConcurrentHashMap.newKeySet();
        Set<String> queuedRuns = ConcurrentHashMap.newKeySet();
        AtomicInteger submitted = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger queued = new AtomicInteger();
        AtomicInteger capacityRejected = new AtomicInteger();
        AtomicInteger coordinationErrors = new AtomicInteger();
        AtomicLong lastCompletedAt = new AtomicLong(System.nanoTime());
        LongAdder operations = new LongAdder();

        for (int worker = 0; worker < workers; worker++) {
            final int workerId = worker;
            executor.submit(
                    () -> {
                        ready.countDown();
                        try {
                            start.await();
                            while (System.nanoTime() < endNanos) {
                                String runId =
                                        "m14-stress-"
                                                + workerId
                                                + "-"
                                                + submitted.incrementAndGet();
                                long userId = 10000L + (workerId % users);
                                long sessionId = userId * 100 + (workerId % 2);
                                long started = System.nanoTime();
                                try {
                                    AgentAdmissionService service =
                                            (workerId & 1) == 0 ? instanceA : instanceB;
                                    AgentAdmissionService.Admission admission =
                                            service.admit(runId, userId, sessionId);
                                    latencies.add(
                                            TimeUnit.NANOSECONDS.toMicros(
                                                    System.nanoTime() - started));
                                    operations.increment();
                                    if (admission.state() == AgentAdmissionService.State.ACTIVE) {
                                        activeRuns.add(runId);
                                        int current = active.incrementAndGet();
                                        maxActive.accumulateAndGet(current, Math::max);
                                        if (holdMillis > 0) Thread.sleep(holdMillis);
                                        if (activeRuns.remove(runId)) {
                                            active.decrementAndGet();
                                            releaseAndDrain(
                                                    service,
                                                    runId,
                                                    activeRuns,
                                                    queuedRuns,
                                                    active,
                                                    maxActive,
                                                    lastCompletedAt);
                                            lastCompletedAt.set(System.nanoTime());
                                        }
                                    } else {
                                        queuedRuns.add(runId);
                                        queued.incrementAndGet();
                                    }
                                } catch (com.foodmate.shared.runtime.RuntimeException exception) {
                                    if ("RUNTIME_CAPACITY_EXCEEDED".equals(exception.code())) {
                                        capacityRejected.incrementAndGet();
                                    } else if ("RUNTIME_COORDINATION_UNAVAILABLE"
                                            .equals(exception.code())) {
                                        coordinationErrors.incrementAndGet();
                                    } else {
                                        throw exception;
                                    }
                                }
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        }
                    });
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        executor.shutdown();
        assertTrue(executor.awaitTermination(seconds + 15L, TimeUnit.SECONDS));

        for (String runId : new ArrayList<>(activeRuns)) {
            if (activeRuns.remove(runId)) {
                active.decrementAndGet();
                releaseAndDrain(
                        instanceA,
                        runId,
                        activeRuns,
                        queuedRuns,
                        active,
                        maxActive,
                        lastCompletedAt);
            }
        }
        drainPromoted(
                instanceA,
                instanceA.promoteQueued(),
                activeRuns,
                queuedRuns,
                active,
                maxActive,
                lastCompletedAt);
        AgentAdmissionService.AdmissionSnapshot snapshot = instanceA.snapshot();
        assertTrue(maxActive.get() <= 20, "Redis global active limit exceeded: " + maxActive.get());
        assertTrue(activeRuns.isEmpty(), "stress active run tracker is not empty");
        assertTrue(queuedRuns.isEmpty(), "stress queued run tracker is not empty");
        assertTrue(
                snapshot.active() <= 20,
                "Redis snapshot global limit exceeded: " + snapshot.active());
        assertTrue(
                snapshot.active() == 0,
                "Redis active permits were not drained: " + snapshot.active());
        assertTrue(
                snapshot.queued() == 0,
                "Redis queued permits were not drained: " + snapshot.queued());
        assertTrue(
                coordinationErrors.get() == 0,
                "Redis coordination errors: " + coordinationErrors.get());

        List<Long> ordered = new ArrayList<>(latencies);
        Collections.sort(ordered);
        LOGGER.info(
                "M14_STRESS seconds={} workers={} hold_ms={} operations={} active_max={} queued={} capacity_rejected={} p50_us={} p95_us={} p99_us={} last_completion_age_ms={}",
                seconds,
                workers,
                holdMillis,
                operations.sum(),
                maxActive.get(),
                queued.get(),
                capacityRejected.get(),
                percentile(ordered, 0.50),
                percentile(ordered, 0.95),
                percentile(ordered, 0.99),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastCompletedAt.get()));
    }

    private void releaseAndDrain(
            AgentAdmissionService service,
            String runId,
            Set<String> activeRuns,
            Set<String> queuedRuns,
            AtomicInteger active,
            AtomicInteger maxActive,
            AtomicLong lastCompletedAt) {
        drainPromoted(
                service,
                service.releaseAndPromote(runId),
                activeRuns,
                queuedRuns,
                active,
                maxActive,
                lastCompletedAt);
    }

    private void drainPromoted(
            AgentAdmissionService service,
            List<String> promotedRuns,
            Set<String> activeRuns,
            Set<String> queuedRuns,
            AtomicInteger active,
            AtomicInteger maxActive,
            AtomicLong lastCompletedAt) {
        List<String> pending = new ArrayList<>(promotedRuns);
        while (!pending.isEmpty()) {
            String promotedRun = pending.removeFirst();
            queuedRuns.remove(promotedRun);
            if (!activeRuns.add(promotedRun)) continue;
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            activeRuns.remove(promotedRun);
            active.decrementAndGet();
            pending.addAll(service.releaseAndPromote(promotedRun));
            lastCompletedAt.set(System.nanoTime());
        }
    }

    private AgentAdmissionService service() {
        AdmissionCoordinationPort port = new RedisAdmissionCoordinationAdapter(redis);
        ObjectProvider<AdmissionCoordinationPort> provider =
                new ObjectProvider<>() {
                    @Override
                    public AdmissionCoordinationPort getIfAvailable() {
                        return port;
                    }

                    @Override
                    public AdmissionCoordinationPort getIfUnique() {
                        return port;
                    }

                    @Override
                    public AdmissionCoordinationPort getIfAvailable(
                            java.util.function.Supplier<AdmissionCoordinationPort> s) {
                        return port;
                    }

                    @Override
                    public AdmissionCoordinationPort getIfUnique(
                            java.util.function.Supplier<AdmissionCoordinationPort> s) {
                        return port;
                    }

                    @Override
                    public AdmissionCoordinationPort getObject(Object... args) {
                        return port;
                    }

                    @Override
                    public AdmissionCoordinationPort getObject() {
                        return port;
                    }
                };
        return new AgentAdmissionServiceImpl(provider, true, 20, 2, 100, 30, 3600);
    }

    private void clearCoordinationKeys() {
        var keys = redis.keys("foodmate:agent:admission:*");
        if (keys != null && !keys.isEmpty()) redis.delete(keys);
    }

    private static long percentile(List<Long> values, double fraction) {
        if (values.isEmpty()) return 0;
        int index = Math.min(values.size() - 1, (int) Math.ceil(values.size() * fraction) - 1);
        return values.get(Math.max(0, index));
    }
}
