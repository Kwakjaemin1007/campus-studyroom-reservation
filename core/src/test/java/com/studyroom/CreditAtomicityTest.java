package com.studyroom;

import com.studyroom.control.allocation.AllocationProcessor;
import com.studyroom.control.allocation.DeadLetterHandler;
import com.studyroom.control.credit.api.CreditHold;
import com.studyroom.control.credit.api.ICreditRepository;
import com.studyroom.control.policy.CreditBettingPolicy;
import com.studyroom.control.reservation.api.TransitionResult;
import com.studyroom.domain.ReservationRequest;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;
import com.studyroom.support.MutableClock;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 예약 상태가 바뀐 뒤 크레딧 환불·차감이 실패해도 보류가 남지 않는다.
 * 크레딧 단계는 상태 변경과 같은 트랜잭션에 outbox로 기록되고, 끝날 때까지 다시 시도한다.
 * 장부는 한 번만 반영된다(두 번 환불되지 않는다).
 */
public class CreditAtomicityTest {
    /** release(환불·정산)를 지정한 횟수만큼 실패시키는 저장소 데코레이터 */
    private static final class FlakyCreditRepository implements ICreditRepository {
        private final ICreditRepository inner;
        final AtomicInteger failures = new AtomicInteger();

        FlakyCreditRepository(ICreditRepository inner) {
            this.inner = inner;
        }

        @Override
        public void resetIfOtherPeriod(String userId, String periodId, int grant) {
            inner.resetIfOtherPeriod(userId, periodId, grant);
        }

        @Override
        public int balance(String userId) {
            return inner.balance(userId);
        }

        @Override
        public boolean holdIfAffordable(CreditHold hold) {
            return inner.holdIfAffordable(hold);
        }

        @Override
        public void release(String reservationId, ToIntFunction<CreditHold> refundOf) {
            if (failures.getAndUpdate(n -> Math.max(n - 1, 0)) > 0) throw new IllegalStateException("DB down");
            inner.release(reservationId, refundOf);
        }

        @Override
        public List<CreditHold> holdsOf(String reservationId) {
            return inner.holdsOf(reservationId);
        }

        @Override
        public int heldSum(String userId, String periodId) {
            return inner.heldSum(userId, periodId);
        }

        @Override
        public int holdCount() {
            return inner.holdCount();
        }
    }

    private static final SlotId SLOT = TestSupport.slot("R1", 9);

    private FlakyCreditRepository flaky;

    private StudyRoomSystem system(MutableClock clock) {
        SystemConfig cfg = SystemConfig.defaults().withMinPartySize(1)
                .withInitialPolicy(CreditBettingPolicy.NAME).withPricing(CreditBettingPolicy.Pricing.FIRST_PRICE);
        return new StudyRoomSystem(clock, cfg, null, null, repo -> flaky = new FlakyCreditRepository(repo)).start();
    }

    private void assertSettledOnce(StudyRoomSystem sys, int balanceA, int balanceB) {
        assertEquals("보류가 남지 않는다", 0, sys.credits.openHoldCount());
        assertEquals(balanceA, sys.credits.balance("a"));
        assertEquals(balanceB, sys.credits.balance("b"));
        // 이미 끝난 일을 다시 돌려도 장부가 바뀌지 않는다(두 번 환불 금지).
        sys.outboxRelay.relayOnce();
        assertEquals(0, sys.repository.findUnpublishedOutbox().size());
        assertEquals(balanceA, sys.credits.balance("a"));
        assertEquals(balanceB, sys.credits.balance("b"));
    }

    @Test
    public void processingFailedRejectionIsRefundedEvenIfRefundFailsOnce() throws Exception {
        try (StudyRoomSystem sys = system(new MutableClock(TestSupport.T0))) {
            String a = TestSupport.reserveAndWait(sys, "a", SLOT, "ka", 30);
            String b = TestSupport.reserveAndWait(sys, "b", SLOT, "kb", 20);
            flaky.failures.set(1);

            try {
                sys.deadLetterHandler.onSlotCloseFailed(SLOT.key());
            } catch (RuntimeException ignored) {
                // 수정 전에는 환불 예외가 그대로 올라온다.
            }
            sys.outboxRelay.relayOnce();
            sys.deadLetterHandler.onSlotCloseFailed(SLOT.key());   // 같은 DLQ 메시지가 다시 와도 같다

            assertEquals(DeadLetterHandler.PROCESSING_FAILED, sys.repository.findById(a).orElseThrow().reason());
            assertEquals(ReservationStatus.REJECTED, TestSupport.statusOf(sys, b));
            assertSettledOnce(sys, 100, 100);
        }
    }

    @Test
    public void cancelOfOpenBidIsRefundedEvenIfRefundFailsOnce() throws Exception {
        try (StudyRoomSystem sys = system(new MutableClock(TestSupport.T0))) {
            String a = TestSupport.reserveAndWait(sys, "a", SLOT, "ka", 30);
            flaky.failures.set(1);

            try {
                sys.lifecycle.cancel(a, "USER");
            } catch (RuntimeException ignored) {
                // 수정 전에는 예외가 올라온다.
            }
            sys.outboxRelay.relayOnce();

            assertEquals(ReservationStatus.CANCELED, TestSupport.statusOf(sys, a));
            assertSettledOnce(sys, 100, 100);
        }
    }

    @Test
    public void examPeriodCancelIsRefundedEvenIfRefundFailsOnce() throws Exception {
        try (StudyRoomSystem sys = system(new MutableClock(TestSupport.T0))) {
            String a = TestSupport.reserveAndWait(sys, "a", SLOT, "ka", 30);
            flaky.failures.set(1);

            try {
                sys.lifecycle.cancel(a, "EXAM_PERIOD_CANCELED", "시험 기간이 취소되어 크레딧을 돌려드립니다");
            } catch (RuntimeException ignored) {
                // 수정 전에는 예외가 올라온다.
            }
            sys.outboxRelay.relayOnce();

            assertEquals("EXAM_PERIOD_CANCELED", sys.repository.findById(a).orElseThrow().reason());
            assertSettledOnce(sys, 100, 100);
        }
    }

    @Test
    public void policyChangedRejectionIsRefundedEvenIfRefundFailsOnce() throws Exception {
        try (StudyRoomSystem sys = system(new MutableClock(TestSupport.T0))) {
            String a = TestSupport.reserveAndWait(sys, "a", SLOT, "ka", 30);
            ReservationRequest q = sys.lifecycle.heldRequests(SLOT).get(0);
            assertEquals(a, q.id());
            flaky.failures.set(1);

            try {
                sys.lifecycle.reject(q, AllocationProcessor.POLICY_CHANGED, 1, CreditBettingPolicy.NAME);
            } catch (RuntimeException ignored) {
                // 수정 전에는 예외가 올라온다.
            }
            sys.outboxRelay.relayOnce();

            assertEquals(AllocationProcessor.POLICY_CHANGED, sys.repository.findById(a).orElseThrow().reason());
            assertSettledOnce(sys, 100, 100);
        }
    }

    @Test
    public void closeTimeSettleIsAppliedEvenIfSettleFailsAndLaterCancelDoesNotRefund() throws Exception {
        MutableClock clock = new MutableClock(TestSupport.T0);
        try (StudyRoomSystem sys = system(clock)) {
            String a = TestSupport.reserveAndWait(sys, "a", SLOT, "ka", 30);
            String b = TestSupport.reserveAndWait(sys, "b", SLOT, "kb", 20);
            flaky.failures.set(2);   // 낙찰 차감과 탈락 환불이 모두 한 번씩 실패한다

            clock.advance(sys.config.collectWindow());
            try {
                sys.scheduler.tick();
            } catch (RuntimeException ignored) {
                // 수정 전에는 예외가 올라온다.
            }
            sys.awaitQuiescent(5000);
            sys.outboxRelay.relayOnce();

            assertEquals(ReservationStatus.CONFIRMED, TestSupport.statusOf(sys, a));
            assertEquals(ReservationStatus.REJECTED, TestSupport.statusOf(sys, b));
            assertEquals(30, sys.repository.findById(a).orElseThrow().chargedAmount());
            assertSettledOnce(sys, 70, 100);

            // 확정 뒤의 취소는 환불하지 않는다(규칙 그대로).
            assertEquals(TransitionResult.APPLIED, sys.lifecycle.cancel(a, "USER"));
            assertSettledOnce(sys, 70, 100);
        }
    }

    @Test
    public void cancelOfConfirmedReservationWhoseSettleIsStillPendingStillSettlesOnce() throws Exception {
        MutableClock clock = new MutableClock(TestSupport.T0);
        try (StudyRoomSystem sys = system(clock)) {
            String a = TestSupport.reserveAndWait(sys, "a", SLOT, "ka", 30);
            flaky.failures.set(1000);   // 크레딧 저장소가 계속 죽어 있다

            clock.advance(sys.config.collectWindow());
            try {
                sys.scheduler.tick();
            } catch (RuntimeException ignored) {
                // 수정 전에는 예외가 올라온다.
            }
            sys.awaitQuiescent(5000);
            assertEquals(ReservationStatus.CONFIRMED, TestSupport.statusOf(sys, a));
            assertTrue("정산은 아직 못 끝났다", sys.credits.openHoldCount() > 0);

            assertEquals(TransitionResult.APPLIED, sys.lifecycle.cancel(a, "USER"));
            flaky.failures.set(0);
            sys.outboxRelay.relayOnce();

            assertSettledOnce(sys, 70, 100);
        }
    }
}
