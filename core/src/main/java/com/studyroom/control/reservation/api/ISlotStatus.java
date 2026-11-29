package com.studyroom.control.reservation.api;

import com.studyroom.domain.SlotId;

/**
 * 슬롯 마감 여부 캐시. 조기 거절(409)에만 쓰는 힌트이고 정답은 DB에 있다.
 * 자리 상태는 예약 상태에서 나오므로 예약 구역이 확정 때 표시하고 취소·노쇼 때 해제한다.
 * 다른 구역은 읽기 창구(ISlotAvailability)만 받는다.
 * 캐시가 죽으면 CacheUnavailableException을 던지고, 호출자는 캐시 없이 계속 간다.
 */
public interface ISlotStatus extends ISlotAvailability {
    void markTaken(SlotId slot);

    void release(SlotId slot);
}
