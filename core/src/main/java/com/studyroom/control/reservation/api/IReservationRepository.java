package com.studyroom.control.reservation.api;

import com.studyroom.domain.OutboxEntry;
import com.studyroom.domain.Reservation;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;

import java.util.List;
import java.util.Optional;

/**
 * 예약 저장소. 두 가지 유니크 제약이 최후 방어선이다.
 *  - 예약 id(= 멱등키에서 만든 값): 같은 요청은 한 번만 기록된다
 *  - 슬롯: 슬롯을 차지하는 예약(CONFIRMED, CHECKED_IN)은 슬롯당 하나뿐이다
 * 상태 변경과 outbox는 한 트랜잭션에 저장한다.
 */
public interface IReservationRepository {
    void saveConfirmed(Reservation reservation, List<OutboxEntry> outbox);

    void saveRequested(Reservation reservation);

    void saveRejected(Reservation reservation, List<OutboxEntry> outbox);

    /** REQUESTED → CONFIRMED. @return 바뀐 행 수(0이면 이미 다른 상태) */
    int confirmRequested(String id, int policyVersion, String policyName, int charge, List<OutboxEntry> outbox);

    /** PK 조건부 UPDATE: WHERE id = ? AND status = from. @return 바뀐 행 수(0 또는 1) */
    int updateStatusIf(String id, ReservationStatus from, ReservationStatus to, String reason, List<OutboxEntry> outbox);

    Optional<Reservation> findById(String id);

    /** 그 사람이 구성원(신청자 또는 동행)인 예약 중 시작 시각이 [from, to)인 것(모든 상태). 하루 한도·중복·패널티 계산에 쓴다. */
    List<Reservation> findByMemberAndStartsBetween(String userId, java.time.Instant from, java.time.Instant to);

    List<Reservation> findBySlotAndStatus(SlotId slot, ReservationStatus status);

    /** 그 상태인 예약 전부(구성원 포함). 접수 중(REQUESTED)처럼 수가 적은 상태를 읽을 때만 쓴다. */
    List<Reservation> findByStatus(ReservationStatus status);

    /** 지금 차 있는 슬롯 목록. 캐시 재구성에 쓴다. */
    List<SlotId> findOccupiedSlots();

    List<OutboxEntry> findUnpublishedOutbox();

    void markOutboxPublished(String outboxId);
}
