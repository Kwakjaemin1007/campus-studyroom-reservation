package com.studyroom.control.reservation;

import com.studyroom.control.credit.api.ICreditLedger;
import com.studyroom.control.timer.api.IDelayedMessage;
import com.studyroom.control.reservation.api.INotifier;
import com.studyroom.control.reservation.api.IReservationRepository;
import com.studyroom.domain.DelayedMessage;
import com.studyroom.domain.NotificationEvent;
import com.studyroom.domain.OutboxEntry;
import com.studyroom.domain.Reservation;

import java.util.List;

/** outbox 한 줄을 실제로 내보낸다(타이머·알림·크레딧 정산). 성공하면 발행 완료로 표시하고, 실패하면 남겨 둔다. */
public final class OutboxPublisher {
    private final IReservationRepository repository;
    private final IDelayedMessage delayed;
    private final INotifier notifier;
    private final ICreditLedger credits;

    /** 크레딧 정산 줄은 처리하지 못한다(예외로 남겨 두어 Relay가 나중에 다시 시도한다). 크레딧을 쓰는 조립은 4인자를 쓴다. */
    public OutboxPublisher(IReservationRepository repository, IDelayedMessage delayed, INotifier notifier) {
        this(repository, delayed, notifier, null);
    }

    public OutboxPublisher(IReservationRepository repository, IDelayedMessage delayed, INotifier notifier,
                           ICreditLedger credits) {
        this.repository = repository;
        this.delayed = delayed;
        this.notifier = notifier;
        this.credits = credits;
    }

    public static String noShowKey(String reservationId) {
        return "noshow:" + reservationId;
    }

    public static String endKey(String reservationId) {
        return "end:" + reservationId;
    }

    /** @return 발행에 성공한 건수 */
    public int publishAll(List<OutboxEntry> entries) {
        int ok = 0;
        for (OutboxEntry e : entries) {
            try {
                publish(e);
                repository.markOutboxPublished(e.id());
                ok++;
            } catch (RuntimeException ex) {
                // 남겨 두면 OutboxRelay가 다시 시도한다.
            }
        }
        return ok;
    }

    private void publish(OutboxEntry e) {
        switch (e.kind()) {
            case SCHEDULE_NOSHOW_TIMER -> delayed.schedule(noShowKey(e.reservationId()), e.fireAt(),
                    new DelayedMessage(DelayedMessage.Type.NO_SHOW, e.reservationId()));
            case SCHEDULE_END_TIMER -> delayed.schedule(endKey(e.reservationId()), e.fireAt(),
                    new DelayedMessage(DelayedMessage.Type.SLOT_END, e.reservationId()));
            case NOTIFY -> notifier.notify(e.userId(),
                    new NotificationEvent(e.eventType(), e.reservationId(), e.message()));
            case CREDIT_REFUND -> ledger().refund(e.reservationId());
            case CREDIT_SETTLE -> {
                // 차감액은 확정과 같은 트랜잭션에 저장된 예약에서 읽는다.
                Reservation r = repository.findById(e.reservationId())
                        .orElseThrow(() -> new IllegalStateException("예약이 없어 정산할 수 없다: " + e.reservationId()));
                ledger().settle(e.reservationId(), r.chargedAmount());
            }
        }
    }

    private ICreditLedger ledger() {
        if (credits == null) throw new IllegalStateException("크레딧 장부가 연결되지 않았다");
        return credits;
    }
}
