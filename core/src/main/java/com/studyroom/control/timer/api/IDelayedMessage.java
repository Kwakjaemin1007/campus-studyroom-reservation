package com.studyroom.control.timer.api;

import com.studyroom.domain.DelayedMessage;

import java.time.Instant;

/**
 * 1회성 지연 메시지. 풀 스캔 배치 대신 "예약마다 알람 하나"를 건다.
 * 같은 key로 다시 등록하면 성공으로 처리하고 처음 것을 유지한다(멱등).
 * 특정 업무에 속하지 않는 공용 타이머라 자기 구역(timer)에 둔다. 배정(마감 판정)과 예약(노쇼·이용 종료)이 함께 쓴다.
 */
public interface IDelayedMessage {
    void schedule(String key, Instant at, DelayedMessage payload);

    void cancel(String key);
}
