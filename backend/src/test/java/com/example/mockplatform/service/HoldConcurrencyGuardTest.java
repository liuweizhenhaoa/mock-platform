package com.example.mockplatform.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 挂起并发护栏的名额语义：限内照拿、超限拒绝（调用方跳过挂起而非排队）、end 归还名额、
 * 0 或负数 = 完全不限制（且计数不增长）。并发压测钉住「同时持有的数量绝不越限」。
 */
class HoldConcurrencyGuardTest {

    @Test
    void refusesOverLimitUntilSlotsAreReturned() {
        HoldConcurrencyGuard guard = new HoldConcurrencyGuard(2);
        assertThat(guard.limit()).isEqualTo(2);
        assertThat(guard.tryBegin()).isTrue();
        assertThat(guard.tryBegin()).isTrue();
        assertThat(guard.inFlight()).isEqualTo(2);
        assertThat(guard.tryBegin()).isFalse(); // 超限：立即拒绝，不排队

        guard.end();
        assertThat(guard.inFlight()).isEqualTo(1);
        assertThat(guard.tryBegin()).isTrue();
        assertThat(guard.inFlight()).isEqualTo(2);
    }

    @Test
    void zeroAndNegativeLimitsMeanUnlimitedWithoutCounting() {
        for (int configured : new int[]{0, -5}) {
            HoldConcurrencyGuard guard = new HoldConcurrencyGuard(configured);
            assertThat(guard.limit()).isEqualTo(0);
            for (int i = 0; i < 1000; i++) {
                assertThat(guard.tryBegin()).isTrue();
            }
            guard.end(); // 不限制模式下归还是空操作，不会把计数拉成负数
            assertThat(guard.inFlight()).isZero();
        }
    }

    @Test
    void concurrentHoldsNeverExceedTheLimit() throws Exception {
        final int limit = 8;
        HoldConcurrencyGuard guard = new HoldConcurrencyGuard(limit);
        int workers = 64;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger peak = new AtomicInteger();
        AtomicInteger held = new AtomicInteger();
        try {
            for (int i = 0; i < workers; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (guard.tryBegin()) {
                        try {
                            peak.accumulateAndGet(held.incrementAndGet(), Math::max);
                            Thread.sleep(2);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            held.decrementAndGet();
                            guard.end();
                        }
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(peak.get()).isGreaterThan(1).isLessThanOrEqualTo(limit);
        assertThat(guard.inFlight()).isZero();
    }
}
