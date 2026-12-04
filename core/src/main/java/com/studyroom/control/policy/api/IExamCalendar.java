package com.studyroom.control.policy.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 시험 기간 달력. 관리자가 등록·취소하고, 화면은 목록으로 예고를 띄운다. */
public interface IExamCalendar {
    /** 등록 결과. canceled는 그 기간에 이미 잡혀 있어 자동 취소한 예약 수 */
    record Registration(ExamPeriod period, int canceled) {
    }

    /**
     * 등록한다. 시작일은 내일 이후(시작일 자리는 하루 전부터 입찰을 받으므로 내일 시작이면 오늘부터 입찰이 열린다), 다른 기간과 겹치면 안 된다.
     * 정책 쓰기 락을 잡고 버전을 올리므로, 그 전에 접수돼 큐에 있던 그 날짜 신청은 새 규칙으로 판정되지 않는다.
     *
     * @throws IllegalArgumentException 날짜가 잘못됐거나 겹친다
     * @throws UnknownPolicyException   없는 정책
     */
    Registration register(LocalDate start, LocalDate end, String policy);

    /** 취소 결과. refunded는 그 기간 자리에 걸려 있던 보류 입찰 중 바로 취소하고 크레딧을 돌려준 수 */
    record Cancellation(ExamPeriod period, int refunded) {
    }

    /**
     * 취소한다. 그 기간 자리에 보류 중이던 입찰은 마감을 기다리지 않고 바로 취소하고 크레딧을 돌려준다.
     * 없으면 빈 값.
     *
     * @throws SwitchConflictException 배정이 끝나지 않아 쓰기 락을 못 잡았다
     */
    Optional<Cancellation> cancelPeriod(String id);

    /** 취소한다. 없으면 false */
    default boolean cancel(String id) {
        return cancelPeriod(id).isPresent();
    }

    /** 오늘 이후에 끝나는 기간, 시작일 순 */
    List<ExamPeriod> upcoming();
}
