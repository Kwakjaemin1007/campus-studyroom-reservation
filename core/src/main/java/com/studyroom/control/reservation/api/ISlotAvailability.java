package com.studyroom.control.reservation.api;

import com.studyroom.domain.SlotId;

/**
 * 자리가 찼는지 묻는 읽기 창구. 접수·배정 구역이 조기 거절과 판정 힌트로 쓴다.
 * 표시와 해제는 예약 구역만 한다(ISlotStatus). 캐시가 죽으면 CacheUnavailableException을 던진다.
 */
public interface ISlotAvailability {
    boolean isTaken(SlotId slot);
}
