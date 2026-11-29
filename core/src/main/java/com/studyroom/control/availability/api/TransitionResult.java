package com.studyroom.control.availability.api;

/**
 * 예약 상태 전이의 결과. TOO_EARLY·TOO_LATE·WRONG_ROOM은 체크인만 돌려준다(확정 예약인데 시각·호실이 안 맞음).
 */
public enum TransitionResult { APPLIED, NO_OP, NOT_FOUND, TOO_EARLY, TOO_LATE, WRONG_ROOM }
