package com.studyroom;

import com.studyroom.control.policy.CreditBettingPolicy;
import com.studyroom.control.policy.ExamCalendar;
import com.studyroom.control.policy.PolicyCatalog;
import com.studyroom.control.policy.PolicyRegistry;
import com.studyroom.control.policy.api.ExamPeriod;
import com.studyroom.control.policy.api.IExamPeriodStore;
import com.studyroom.device.policy.InMemoryActivePolicyStore;
import com.studyroom.device.policy.InMemoryExamPeriodStore;
import com.studyroom.support.CampusTime;
import com.studyroom.support.MutableClock;
import org.junit.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.Assert.assertEquals;

/** 두 관리자가 겹치는 시험 기간을 동시에 등록해도 하나만 들어가야 한다(겹침 검사와 저장이 같은 쓰기 락 안). */
public class ExamCalendarRaceTest {
    /** 달력을 읽는 두 호출이 서로를 만날 때까지 잠깐 붙잡아 검사와 저장 사이의 틈을 넓힌다. */
    private static final class RendezvousStore implements IExamPeriodStore {
        private final InMemoryExamPeriodStore inner = new InMemoryExamPeriodStore();
        private final CountDownLatch both = new CountDownLatch(2);

        @Override
        public List<ExamPeriod> all() {
            List<ExamPeriod> snapshot = inner.all();
            both.countDown();
            try {
                both.await(400, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return snapshot;
        }

        @Override
        public void save(ExamPeriod period) {
            inner.save(period);
        }

        @Override
        public boolean delete(String id) {
            return inner.delete(id);
        }
    }

    @Test
    public void overlappingRegistrationsAtTheSameTimeLeaveOnlyOne() throws Exception {
        MutableClock clock = new MutableClock(TestSupport.T0);
        try (StudyRoomSystem sys = new StudyRoomSystem(clock, SystemConfig.defaults())) {
            RendezvousStore store = new RendezvousStore();
            PolicyRegistry registry = new PolicyRegistry(PolicyCatalog.standard(CreditBettingPolicy.Pricing.FIRST_PRICE), "FCFS",
                    new InMemoryActivePolicyStore(), new ReentrantReadWriteLock(), store);
            ExamCalendar calendar = new ExamCalendar(registry, store, sys.reservationQuery, sys.lifecycle, clock, Duration.ofSeconds(5));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> a = pool.submit(() -> calendar.register(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 12), "CREDIT_BETTING"));
                Future<?> b = pool.submit(() -> calendar.register(LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 15), "CREDIT_BETTING"));
                int failed = 0;
                for (Future<?> f : List.of(a, b)) {
                    try {
                        f.get(5, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.ExecutionException e) {
                        if (e.getCause() instanceof IllegalArgumentException) failed++;
                        else throw e;
                    }
                }
                assertEquals("겹치는 두 번째 등록은 거절되어야 한다", 1, failed);
                assertEquals("겹치는 기간이 둘 다 저장되면 안 된다", 1, store.inner.all().size());
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
