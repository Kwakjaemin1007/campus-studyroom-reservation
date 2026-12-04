package com.studyroom.control.reservation;

import com.studyroom.control.reservation.api.IReservationQuery;
import com.studyroom.control.reservation.api.IReservationRepository;
import com.studyroom.domain.Reservation;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;
import com.studyroom.support.CampusTime;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 조회 전용 서비스. 저장소를 읽기만 한다.
 * 점유 슬롯은 저장소의 findOccupiedSlots()를 받아 기간으로 거른다. 예약이 많아지면
 * 저장소에 기간 조건 조회를 추가하고 여기만 바꾼다(인터페이스는 그대로).
 */
public final class ReservationQueryService implements IReservationQuery {
    private final IReservationRepository repository;

    public ReservationQueryService(IReservationRepository repository) {
        this.repository = repository;
    }

    @Override
    public Optional<Reservation> find(String reservationId) {
        return repository.findById(reservationId);
    }

    @Override
    public int slotsUsedOnDay(String userId, LocalDate day) {
        Instant from = CampusTime.startOfDay(day);
        Instant to = CampusTime.startOfDay(day.plusDays(1));
        return (int) repository.findByMemberAndStartsBetween(userId, from, to).stream()
                .filter(ReservationQueryService::countsTowardDailyLimit)
                .count();
    }

    @Override
    public Optional<Reservation> activeAt(String userId, Instant startsAt) {
        return repository.findByMemberAndStartsBetween(userId, startsAt, startsAt.plusSeconds(1)).stream()
                .filter(r -> switch (r.status()) {
                    case REQUESTED, CONFIRMED, CHECKED_IN -> true;
                    default -> false;
                })
                .findFirst();
    }

    @Override
    public int noShowsBetween(String userId, Instant from, Instant to) {
        return (int) repository.findByMemberAndStartsBetween(userId, from, to).stream()
                .filter(ReservationQueryService::isNoShow)
                .count();
    }

    @Override
    public int pendingCount(String userId, Instant now) {
        // 예약 가능 기간(7일)보다 넉넉히 본다. 시작이 지난 확정 예약도 노쇼로 풀리기 전까지(유예 10분)는 센다.
        Instant from = now.minus(java.time.Duration.ofDays(1));
        Instant to = now.plus(java.time.Duration.ofDays(366));
        return (int) repository.findByMemberAndStartsBetween(userId, from, to).stream()
                .filter(r -> r.status() == com.studyroom.domain.ReservationStatus.REQUESTED
                        || r.status() == com.studyroom.domain.ReservationStatus.CONFIRMED)
                .count();
    }

    static boolean isNoShow(Reservation r) {
        return r.status() == com.studyroom.domain.ReservationStatus.CANCELED && "NO_SHOW".equals(r.reason());
    }

    static boolean countsTowardDailyLimit(Reservation r) {
        return switch (r.status()) {
            case REQUESTED, CONFIRMED, CHECKED_IN, COMPLETED -> true;
            case CANCELED -> "NO_SHOW".equals(r.reason());
            case REJECTED -> false;
        };
    }

    @Override
    public List<Reservation> confirmedBetween(Instant from, Instant to) {
        List<Reservation> out = new ArrayList<>();
        for (SlotId s : occupiedSlots(from, to)) {
            out.addAll(repository.findBySlotAndStatus(s, ReservationStatus.CONFIRMED));
        }
        return out;
    }

    @Override
    public List<Reservation> requestedBetween(Instant from, Instant to) {
        return repository.findByStatus(ReservationStatus.REQUESTED).stream()
                .filter(r -> !r.slot().startsAt().isBefore(from) && r.slot().startsAt().isBefore(to))
                .toList();
    }

    @Override
    public List<Reservation> requested() {
        return repository.findByStatus(ReservationStatus.REQUESTED);
    }

    @Override
    public List<SlotId> occupiedSlots(Instant from, Instant to) {
        return repository.findOccupiedSlots().stream()
                .filter(s -> !s.startsAt().isBefore(from) && s.startsAt().isBefore(to))
                .sorted(Comparator.comparing(SlotId::startsAt).thenComparing(SlotId::roomId))
                .toList();
    }
}
