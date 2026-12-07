package com.studyroom.domain;

import java.time.Instant;

/**
 * Outbox 한 줄. 예약 상태 변경과 같은 트랜잭션에 저장되고, 커밋 뒤에 따로 발행된다.
 * 발행 전에 프로세스가 죽어도 OutboxRelay가 다시 발행한다.
 */
public record OutboxEntry(String id, Kind kind, String reservationId, String userId,
                          Instant fireAt, NotificationEvent.Type eventType, String message) {
    public enum Kind { SCHEDULE_NOSHOW_TIMER, SCHEDULE_END_TIMER, NOTIFY, CREDIT_REFUND, CREDIT_SETTLE }

    public static OutboxEntry noShowTimer(String reservationId, Instant fireAt) {
        return new OutboxEntry(reservationId + ":timer", Kind.SCHEDULE_NOSHOW_TIMER, reservationId, null, fireAt, null, null);
    }

    /** 이용 종료 타이머. 입실과 같은 트랜잭션에 저장해, 입실은 됐는데 종료 타이머가 빠지는 일이 없게 한다. */
    public static OutboxEntry endTimer(String reservationId, Instant fireAt) {
        return new OutboxEntry(reservationId + ":end", Kind.SCHEDULE_END_TIMER, reservationId, null, fireAt, null, null);
    }

    /** 알림 한 건. 함께 신청한 예약은 구성원마다 한 건씩 만든다(id에 학번이 들어가 서로 겹치지 않는다). */
    public static OutboxEntry notify(String reservationId, String userId, NotificationEvent.Type type, String message) {
        return new OutboxEntry(reservationId + ":notify:" + type + ":" + userId, Kind.NOTIFY, reservationId, userId, null, type, message);
    }

    /**
     * 보류 크레딧 환불. 상태 변경과 같은 트랜잭션에 저장해, 거절·취소는 됐는데 환불이 빠지는 일이 없게 한다.
     * 환불은 보류를 지운 건수로 막혀 있어 여러 번 발행돼도 한 번만 반영된다.
     */
    public static OutboxEntry creditRefund(String reservationId) {
        return new OutboxEntry(reservationId + ":credit", Kind.CREDIT_REFUND, reservationId, null, null, null, null);
    }

    /** 낙찰 차감. 차감액은 같은 트랜잭션에 저장되는 예약의 chargedAmount를 읽어 쓴다(스키마에 금액 칸을 늘리지 않는다). */
    public static OutboxEntry creditSettle(String reservationId) {
        return new OutboxEntry(reservationId + ":credit", Kind.CREDIT_SETTLE, reservationId, null, null, null, null);
    }
}
