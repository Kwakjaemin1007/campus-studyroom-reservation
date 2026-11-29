package com.studyroom.control.availability.api;

import com.studyroom.domain.Reservation;

import java.util.Optional;

/** 예약 취소 창구. 학생 API와 관리자 기능(시험 기간 등록)이 쓴다. */
public interface IReservationCommands {
    TransitionResult cancel(String reservationId, String reason);

    /** 학생이 아닌 쪽(관리자·규칙)이 취소할 때. message는 구성원 전원에게 가는 알림 문구 */
    TransitionResult cancel(String reservationId, String reason, String message);

    /** 취소 전에 본인 예약인지 확인할 때 쓴다. */
    Optional<Reservation> find(String reservationId);
}
