package com.studyroom.control.policy;

import com.studyroom.control.policy.api.IExamPeriodStore;
import com.studyroom.control.reservation.api.IReservationQuery;
import com.studyroom.support.CampusTime;

import java.util.function.BooleanSupplier;

/**
 * 평소 정책이 판정할 보류 입찰이 있는가. 정책 전환기(PolicySwitchManager)의 "마감 대기" 조건이다.
 * 시험 기간 날짜의 자리는 달력이 정하는 정책으로 판정하고 22시까지 몇 시간씩 보류될 수 있다.
 * 평소 정책을 바꿔도 영향이 없으므로 세지 않는다. 이미 시작한 자리는 항상 선착순이라 보류되지 않는다.
 */
public final class RegularPolicyHolds implements BooleanSupplier {
    private final IReservationQuery reservations;
    private final IExamPeriodStore exams;

    public RegularPolicyHolds(IReservationQuery reservations, IExamPeriodStore exams) {
        this.reservations = reservations;
        this.exams = exams;
    }

    @Override
    public boolean getAsBoolean() {
        return reservations.requested().stream()
                .anyMatch(r -> exams.on(CampusTime.dayOf(r.slot().startsAt())).isEmpty());
    }
}
