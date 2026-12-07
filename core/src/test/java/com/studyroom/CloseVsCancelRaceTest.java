package com.studyroom;

import com.studyroom.boundary.ApiResponse;
import com.studyroom.control.reservation.api.IReservationRepository;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;
import com.studyroom.domain.Ticket;
import com.studyroom.support.MutableClock;
import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;

/**
 * 마감 판정이 보류 목록을 읽은 직후에 1등 입찰자가 취소하면, 취소된 요청이 승자로 뽑혀 확정되지 못하고
 * 나머지 입찰자는 OUTBID로 거절되어 자리가 빈 채 남는다. 취소된 요청을 빼고 다시 판정해야 한다.
 */
public class CloseVsCancelRaceTest {
    @Test
    public void winnerCanceledRightAfterTheHeldListWasReadLetsTheNextBidderWin() throws Exception {
        MutableClock clock = new MutableClock(TestSupport.T0);
        AtomicReference<StudyRoomSystem> ref = new AtomicReference<>();
        AtomicReference<String> cancelOnRead = new AtomicReference<>();
        AtomicBoolean fired = new AtomicBoolean();

        SystemConfig cfg = SystemConfig.defaults().withInitialPolicy("CREDIT_BETTING").withMinPartySize(1);
        try (StudyRoomSystem sys = new StudyRoomSystem(clock, cfg, null, repo -> hooked(repo, ref, cancelOnRead, fired), null).start()) {
            ref.set(sys);
            SlotId slot = TestSupport.slot("R1", 3);
            ApiResponse<Ticket> high = sys.studentApi.reserve("user:u1", slot, "k1", 50);
            ApiResponse<Ticket> low = sys.studentApi.reserve("user:u2", slot, "k2", 30);
            sys.awaitQuiescent(5000);
            assertEquals(ReservationStatus.REQUESTED, TestSupport.statusOf(sys, high.body().ticketId()));

            cancelOnRead.set(high.body().ticketId());
            clock.advance(Duration.ofMinutes(11));
            sys.scheduler.tick();

            assertEquals("보류 목록을 읽은 사이에 취소됨", ReservationStatus.CANCELED, TestSupport.statusOf(sys, high.body().ticketId()));
            assertEquals("다음 입찰자가 낙찰", ReservationStatus.CONFIRMED, TestSupport.statusOf(sys, low.body().ticketId()));
            assertEquals(100, sys.credits.balance("u1"));
            assertEquals(70, sys.credits.balance("u2"));
            assertEquals(0, sys.credits.openHoldCount());
        }
    }

    private static IReservationRepository hooked(IReservationRepository real, AtomicReference<StudyRoomSystem> ref,
                                                 AtomicReference<String> cancelOnRead, AtomicBoolean fired) {
        return (IReservationRepository) Proxy.newProxyInstance(IReservationRepository.class.getClassLoader(),
                new Class<?>[]{IReservationRepository.class}, (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    String target = cancelOnRead.get();
                    if (target != null && method.getName().equals("findBySlotAndStatus")
                            && args[1] == ReservationStatus.REQUESTED && fired.compareAndSet(false, true)) {
                        ref.get().lifecycle.cancel(target, "USER_CANCELED");
                    }
                    return result;
                });
    }
}
