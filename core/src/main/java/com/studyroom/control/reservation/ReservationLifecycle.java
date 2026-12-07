package com.studyroom.control.reservation;

import com.studyroom.control.reservation.api.CacheUnavailableException;
import com.studyroom.control.reservation.api.ISlotStatus;
import com.studyroom.control.credit.api.ICreditLedger;
import com.studyroom.control.reservation.api.DuplicateRequestException;
import com.studyroom.control.timer.api.IDelayedMessage;
import com.studyroom.control.reservation.api.IAllocationOutcome;
import com.studyroom.control.reservation.api.IAttendance;
import com.studyroom.control.reservation.api.IReservationCommands;
import com.studyroom.control.reservation.api.IReservationRepository;
import com.studyroom.control.reservation.api.SlotAlreadyTakenException;
import com.studyroom.control.reservation.api.TransitionResult;
import com.studyroom.domain.AllocationDecision;
import com.studyroom.domain.NotificationEvent;
import com.studyroom.domain.OutboxEntry;
import com.studyroom.domain.Reservation;
import com.studyroom.domain.ReservationRequest;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 예약의 라이프사이클 관리자. 상태별 규칙은 ReservationState(State 패턴)에 있고,
 * 여기서는 "현재 상태가 허용하면 조건부 갱신한다"만 한다.
 *
 * 크레딧 규칙(팀 미정이라 임시): 보류 요청이 취소·거절되면 환불, 낙찰되면 차감,
 * 확정 뒤의 취소와 노쇼는 환불하지 않는다. 환불·차감은 상태 변경과 같은 트랜잭션에 outbox(CREDIT_REFUND/CREDIT_SETTLE)로
 * 남기고 OutboxPublisher가 처리한다. 중간에 실패해도 보류가 남지 않고 Relay가 끝날 때까지 다시 한다. 함께 신청한 예약은 구성원마다 자기 몫을 보류한다.
 * 알림은 신청자뿐 아니라 등록된 구성원 전원에게 간다.
 *
 * 쓰는 쪽은 필요한 역할만 받는다(인터페이스 분리):
 *  - IAllocationOutcome   : 배정 결과 기록(보류·확정·거절)  ← 배정 구역
 *  - IAttendance          : 입실·노쇼 해제·이용 종료         ← 예약 구역의 수신자
 *  - IReservationCommands : 취소                            ← 학생 API, 정책 구역(시험 기간 등록)
 * 모든 전이는 조건부 갱신(updateStatusIf)이라 메시지가 늦게 오거나 두 번 와도 결과가 같다.
 */
public final class ReservationLifecycle implements IAllocationOutcome, IAttendance, IReservationCommands {
    /** 입실은 시작 10분 전부터 받는다(4번 회의 수정안). 끝은 노쇼 유예(grace)가 끝나기 전까지다(늦게 잡은 자리는 신청 시각 + 유예, SlotId.checkInDeadline). */
    public static final Duration CHECK_IN_OPENS_BEFORE = Duration.ofMinutes(10);

    private final IReservationRepository repository;
    private final OutboxPublisher publisher;
    private final IDelayedMessage delayed;
    private final ISlotStatus slotStatus;
    private final ICreditLedger credits;
    private final Clock clock;
    private final Duration grace;

    public ReservationLifecycle(IReservationRepository repository, OutboxPublisher publisher,
                                IDelayedMessage delayed, ISlotStatus slotStatus, ICreditLedger credits,
                                Clock clock, Duration grace) {
        this.repository = repository;
        this.publisher = publisher;
        this.delayed = delayed;
        this.slotStatus = slotStatus;
        this.credits = credits;
        this.clock = clock;
        this.grace = grace;
    }

    @Override
    public HoldResult hold(ReservationRequest q, int policyVersion, String policyName) {
        if (repository.findById(q.id()).isPresent()) return HoldResult.DUPLICATE;
        if (q.bidAmount() > 0 && !credits.reserve(q.id(), q.party())) {
            reject(q, "INSUFFICIENT_CREDIT", policyVersion, policyName);
            return HoldResult.REJECTED;
        }
        try {
            repository.saveRequested(Reservation.from(q, ReservationStatus.REQUESTED, null,
                    policyVersion, policyName, 0, clock.instant()));
            return HoldResult.HELD;
        } catch (DuplicateRequestException e) {
            return HoldResult.DUPLICATE;
        }
    }

    @Override
    public ConfirmResult confirm(ReservationRequest q, AllocationDecision d, int policyVersion, String policyName) {
        Instant now = clock.instant();
        List<OutboxEntry> outbox = new ArrayList<>();
        outbox.add(OutboxEntry.noShowTimer(q.id(), q.slot().checkInDeadline(q.requestedAt(), grace)));
        outbox.addAll(notifyMembers(q.id(), q.userId(), q.memberIds(), NotificationEvent.Type.CONFIRMED, "예약이 확정되었습니다"));
        Optional<Reservation> existing = repository.findById(q.id());
        try {
            if (existing.isPresent()) {
                if (ReservationState.of(existing.get().status()).confirm().isEmpty()) return ConfirmResult.DUPLICATE;
                // 낙찰 차감은 확정과 같은 트랜잭션에 outbox로 남긴다. 차감이 실패해도 Relay가 끝날 때까지 다시 한다.
                if (q.bidAmount() > 0) outbox.add(0, OutboxEntry.creditSettle(q.id()));
                int rows = repository.confirmRequested(q.id(), policyVersion, policyName, d.charge(), outbox);
                if (rows == 0) return ConfirmResult.DUPLICATE;
            } else {
                repository.saveConfirmed(Reservation.from(q, ReservationStatus.CONFIRMED, null,
                        policyVersion, policyName, d.charge(), now), outbox);
            }
        } catch (SlotAlreadyTakenException e) {
            // 큐·락을 통과했더라도 DB 유니크 제약이 마지막에 막는다.
            reject(q, "SLOT_TAKEN", policyVersion, policyName);
            markTakenQuietly(q.slot());
            return ConfirmResult.SLOT_TAKEN;
        } catch (DuplicateRequestException e) {
            return ConfirmResult.DUPLICATE;
        }
        publisher.publishAll(outbox);
        markTakenQuietly(q.slot());
        return ConfirmResult.CONFIRMED;
    }

    @Override
    public void reject(ReservationRequest q, String reason, int policyVersion, String policyName) {
        List<OutboxEntry> outbox = new ArrayList<>(notifyMembers(q.id(), q.userId(), q.memberIds(),
                NotificationEvent.Type.REJECTED, "예약이 거절되었습니다: " + reason));
        // 보류가 있을 수 있는 거절은 환불도 같은 트랜잭션에 남긴다(보류가 없으면 환불은 아무 일도 하지 않는다).
        if (q.bidAmount() > 0) outbox.add(0, OutboxEntry.creditRefund(q.id()));
        Optional<Reservation> existing = repository.findById(q.id());
        int rows = 0;
        if (existing.isPresent()) {
            if (ReservationState.of(existing.get().status()).reject().isPresent()) {
                rows = repository.updateStatusIf(q.id(), ReservationStatus.REQUESTED, ReservationStatus.REJECTED, reason, outbox);
            }
        } else {
            try {
                repository.saveRejected(Reservation.from(q, ReservationStatus.REJECTED, reason,
                        policyVersion, policyName, 0, clock.instant()), outbox);
                rows = 1;
            } catch (DuplicateRequestException ignored) {
                // 이미 기록된 요청이다.
            }
        }
        if (rows == 1) publisher.publishAll(outbox);
    }

    @Override
    public TransitionResult checkIn(String id, String roomId, Instant at) {
        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty()) return TransitionResult.NOT_FOUND;
        Reservation r = found.get();
        // 1) 상태: 확정 예약만 입실할 수 있다(이미 입실·취소·노쇼 해제면 NO_OP).
        Optional<ReservationStatus> next = ReservationState.of(r.status()).checkIn();
        if (next.isEmpty()) return TransitionResult.NO_OP;
        // 2) 호실: 다른 방 기기에서 찍으면 거절한다(사진 대리 체크인을 줄인다).
        if (roomId != null && !roomId.equals(r.slot().roomId())) return TransitionResult.WRONG_ROOM;
        // 3) 시각: 시작 10분 전 ~ 유예 종료 전. 아침에 오후 예약을 찍어 노쇼 타이머를 끄는 일을 막는다.
        //    유예가 끝났는데 노쇼 메시지가 아직 안 온 틈에 찍는 것도 막는다(만료와 같은 기준).
        Instant start = r.slot().startsAt();
        if (at.isBefore(start.minus(CHECK_IN_OPENS_BEFORE))) return TransitionResult.TOO_EARLY;
        if (!at.isBefore(r.slot().checkInDeadline(r.requestedAt(), grace))) return TransitionResult.TOO_LATE;
        // 4) 입실과 이용 종료 타이머를 한 트랜잭션에 기록한다(Transactional Outbox).
        List<OutboxEntry> outbox = List.of(OutboxEntry.endTimer(id, r.slot().endsAt()));
        int rows = repository.updateStatusIf(id, ReservationStatus.CONFIRMED, next.get(), null, outbox);
        if (rows == 0) return TransitionResult.NO_OP;   // 그 사이에 노쇼 해제됐다
        cancelTimerQuietly(id);
        publisher.publishAll(outbox);
        return TransitionResult.APPLIED;
    }

    @Override
    public TransitionResult cancel(String id, String reason) {
        return cancel(id, reason, "예약이 취소되었습니다");
    }

    @Override
    public TransitionResult cancel(String id, String reason, String message) {
        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty()) return TransitionResult.NOT_FOUND;
        Reservation r = found.get();
        Optional<ReservationStatus> next = ReservationState.of(r.status()).cancel();
        if (next.isEmpty()) return TransitionResult.NO_OP;
        List<OutboxEntry> outbox = new ArrayList<>(notifyMembers(id, r.userId(), r.memberIds(), NotificationEvent.Type.CANCELED, message));
        // 접수 중 취소만 환불한다(확정 뒤 취소는 환불 없음). 환불은 상태 변경과 같은 트랜잭션에 남긴다.
        if (r.status() == ReservationStatus.REQUESTED && r.bidAmount() > 0) outbox.add(0, OutboxEntry.creditRefund(id));
        int rows = repository.updateStatusIf(id, r.status(), next.get(), reason, outbox);
        if (rows == 0) return TransitionResult.NO_OP;
        if (r.status() == ReservationStatus.CONFIRMED) {
            releaseSlotQuietly(r.slot());
            cancelTimerQuietly(id);
        }
        publisher.publishAll(outbox);
        return TransitionResult.APPLIED;
    }

    @Override
    public TransitionResult expireIfNotCheckedIn(String id) {
        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty()) return TransitionResult.NOT_FOUND;
        Reservation r = found.get();
        Optional<ReservationStatus> next = ReservationState.of(r.status()).expire();
        if (next.isEmpty()) return TransitionResult.NO_OP;   // 이미 체크인했거나 취소됐다
        List<OutboxEntry> outbox = notifyMembers(id, r.userId(), r.memberIds(),
                NotificationEvent.Type.NO_SHOW_RELEASED, "미입실로 예약이 해제되었습니다");
        // 건당 PK 조건부 UPDATE 1회. 0행이면 그 사이에 체크인한 것이다.
        int rows = repository.updateStatusIf(id, ReservationStatus.CONFIRMED, next.get(), "NO_SHOW", outbox);
        if (rows == 0) return TransitionResult.NO_OP;
        releaseSlotQuietly(r.slot());
        publisher.publishAll(outbox);
        return TransitionResult.APPLIED;
    }

    @Override
    public TransitionResult complete(String id) {
        Optional<Reservation> found = repository.findById(id);
        if (found.isEmpty()) return TransitionResult.NOT_FOUND;
        Optional<ReservationStatus> next = ReservationState.of(found.get().status()).complete();
        if (next.isEmpty()) return TransitionResult.NO_OP;
        int rows = repository.updateStatusIf(id, ReservationStatus.CHECKED_IN, next.get(), null, List.of());
        if (rows == 1) releaseSlotQuietly(found.get().slot());
        return rows == 1 ? TransitionResult.APPLIED : TransitionResult.NO_OP;
    }

    @Override
    public Optional<Reservation> find(String id) {
        return repository.findById(id);
    }

    @Override
    public List<ReservationRequest> heldRequests(SlotId slot) {
        return repository.findBySlotAndStatus(slot, ReservationStatus.REQUESTED).stream()
                .sorted(Comparator.comparingLong(Reservation::sequence))
                .map(Reservation::toRequest)
                .toList();
    }

    /**
     * 등록된 구성원 전원에게 같은 알림을 보낸다(회의 결정 11/19). 동행에게는 누가 신청했는지 앞에 붙인다.
     * outbox에 함께 저장되므로 한 명에게 보내다 실패해도 OutboxRelay가 그 사람 것만 다시 보낸다.
     */
    static List<OutboxEntry> notifyMembers(String id, String requester, List<String> members,
                                           NotificationEvent.Type type, String message) {
        List<OutboxEntry> out = new ArrayList<>(members.size());
        for (String m : members) {
            String text = m.equals(requester) ? message : requester + "님이 함께 신청한 " + message;
            out.add(OutboxEntry.notify(id, m, type, text));
        }
        return out;
    }

    /** 자리 상태는 예약 상태에서 나온다. 확정되면 여기서 캐시에 표시한다. */
    private void markTakenQuietly(SlotId slot) {
        try {
            slotStatus.markTaken(slot);
        } catch (CacheUnavailableException ignored) {
            // 캐시는 힌트일 뿐이다.
        }
    }

    private void releaseSlotQuietly(SlotId slot) {
        try {
            slotStatus.release(slot);
        } catch (CacheUnavailableException ignored) {
            // 캐시는 힌트일 뿐이다. 복구 때 DB에서 다시 만든다.
        }
    }

    private void cancelTimerQuietly(String id) {
        try {
            delayed.cancel(OutboxPublisher.noShowKey(id));
        } catch (RuntimeException ignored) {
            // 타이머가 남아 울려도 조건부 갱신이 0행으로 끝난다.
        }
    }
}
