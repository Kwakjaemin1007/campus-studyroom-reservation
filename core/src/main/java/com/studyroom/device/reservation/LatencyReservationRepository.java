package com.studyroom.device.reservation;

import com.studyroom.control.reservation.api.IReservationRepository;
import com.studyroom.domain.OutboxEntry;
import com.studyroom.domain.Reservation;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;
import com.studyroom.sim.SimulatedDb;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 예약 저장소에 DB 비용(연결 풀 + 쿼리 지연)을 입히는 데코레이터. AS-IS 비교 측정에서만 쓴다(기본 조립에는 없다).
 * 메서드 호출 한 번을 쿼리 한 번으로 센다.
 */
public final class LatencyReservationRepository implements IReservationRepository {
    private final IReservationRepository inner;
    private final SimulatedDb db;

    public LatencyReservationRepository(IReservationRepository inner, SimulatedDb db) {
        this.inner = inner;
        this.db = db;
    }

    @Override
    public void saveConfirmed(Reservation reservation, List<OutboxEntry> outbox) {
        db.run(() -> inner.saveConfirmed(reservation, outbox));
    }

    @Override
    public void saveRequested(Reservation reservation) {
        db.run(() -> inner.saveRequested(reservation));
    }

    @Override
    public void saveRejected(Reservation reservation, List<OutboxEntry> outbox) {
        db.run(() -> inner.saveRejected(reservation, outbox));
    }

    @Override
    public int confirmRequested(String id, int policyVersion, String policyName, int charge, List<OutboxEntry> outbox) {
        return db.query(() -> inner.confirmRequested(id, policyVersion, policyName, charge, outbox));
    }

    @Override
    public int updateStatusIf(String id, ReservationStatus from, ReservationStatus to, String reason, List<OutboxEntry> outbox) {
        return db.query(() -> inner.updateStatusIf(id, from, to, reason, outbox));
    }

    @Override
    public Optional<Reservation> findById(String id) {
        return db.query(() -> inner.findById(id));
    }

    @Override
    public List<Reservation> findByMemberAndStartsBetween(String userId, Instant from, Instant to) {
        return db.query(() -> inner.findByMemberAndStartsBetween(userId, from, to));
    }

    @Override
    public List<Reservation> findBySlotAndStatus(SlotId slot, ReservationStatus status) {
        return db.query(() -> inner.findBySlotAndStatus(slot, status));
    }

    @Override
    public List<Reservation> findByStatus(ReservationStatus status) {
        return db.query(() -> inner.findByStatus(status));
    }

    @Override
    public List<SlotId> findOccupiedSlots() {
        return db.query(inner::findOccupiedSlots);
    }

    @Override
    public List<OutboxEntry> findUnpublishedOutbox() {
        return db.query(inner::findUnpublishedOutbox);
    }

    @Override
    public void markOutboxPublished(String outboxId) {
        db.run(() -> inner.markOutboxPublished(outboxId));
    }
}
