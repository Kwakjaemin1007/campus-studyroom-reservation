package com.studyroom.control.availability.api;

import java.time.Instant;

/**
 * 입실과 이용에 따른 상태 전이 창구: 입실, 노쇼 해제, 이용 종료. 가용성 구역 안의 수신자들이 쓴다.
 * 모두 조건부 갱신이라 메시지가 늦게 오거나 두 번 와도 결과가 같다.
 */
public interface IAttendance {
    /**
     * 입실. 확정(CONFIRMED) 예약만, 시작 10분 전부터 유예가 끝나기 전까지만 된다.
     * roomId가 있으면(호실 입구 기기) 예약한 호실과 같아야 한다. null이면 호실은 보지 않는다.
     * 입실하면 노쇼 타이머를 지우고 이용 종료 타이머(슬롯 종료 시각)를 건다.
     */
    TransitionResult checkIn(String reservationId, String roomId, Instant at);

    /** 호실을 모르는 기기용. 호실 검사 없이 시각만 본다. */
    default TransitionResult checkIn(String reservationId, Instant at) {
        return checkIn(reservationId, null, at);
    }

    /** 유예 만료. 아직 CONFIRMED일 때만 노쇼로 해제한다. */
    TransitionResult expireIfNotCheckedIn(String reservationId);

    /** 이용 종료. 입실(CHECKED_IN)한 예약만 COMPLETED로 바꾼다. 종료 메시지가 두 번 와도 한 번만 바뀐다. */
    TransitionResult complete(String reservationId);
}
