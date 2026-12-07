package com.studyroom.control.allocation;

import com.studyroom.control.reservation.api.CacheUnavailableException;
import com.studyroom.control.reservation.api.ISlotAvailability;
import com.studyroom.control.policy.api.PolicyHandle;
import com.studyroom.control.reservation.api.IAllocationOutcome;
import com.studyroom.domain.AllocationDecision;
import com.studyroom.domain.ReservationRequest;
import com.studyroom.domain.SlotId;
import com.studyroom.domain.SlotState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 한 슬롯의 요청들을 정책에 넘겨 판정하고, 결과대로 확정·거절을 요청한다.
 * 즉시 판정(선착순)과 마감 일괄 판정(베팅)이 같은 이 코드를 쓴다. 호출하는 쪽이 슬롯 락을 잡고 부른다.
 */
final class SlotDecider {
    private final ISlotAvailability slots;
    private final IAllocationOutcome lifecycle;

    SlotDecider(ISlotAvailability slots, IAllocationOutcome lifecycle) {
        this.slots = slots;
        this.lifecycle = lifecycle;
    }

    void decide(List<ReservationRequest> requests, SlotId slot, PolicyHandle h) {
        Map<String, ReservationRequest> byId = new HashMap<>();
        for (ReservationRequest q : requests) byId.put(q.id(), q);
        List<AllocationDecision> decisions = h.policy().allocate(requests, new SlotState(slot, isTakenOrUnknown(slot)));
        // 확정부터 기록한다. 보류 목록을 읽은 뒤 승자가 취소되는 등으로 확정되지 못했으면(DUPLICATE),
        // 그 요청을 빼고 남은 요청으로 다시 판정한다. 그대로 두면 나머지가 OUTBID로 거절되고 자리만 빈다.
        for (AllocationDecision d : decisions) {
            ReservationRequest q = byId.get(d.requestId());
            if (q == null || d.outcome() != AllocationDecision.Outcome.CONFIRM) continue;
            IAllocationOutcome.ConfirmResult result = lifecycle.confirm(q, d, h.version(), h.name()); // 자리 캐시 표시는 예약 구역이 한다
            if (result == IAllocationOutcome.ConfirmResult.DUPLICATE && requests.size() > 1) {
                decide(requests.stream().filter(r -> r != q).toList(), slot, h);
                return;
            }
        }
        for (AllocationDecision d : decisions) {
            ReservationRequest q = byId.get(d.requestId());
            if (q == null || d.outcome() == AllocationDecision.Outcome.CONFIRM) continue;
            lifecycle.reject(q, d.reason(), h.version(), h.name());
        }
    }

    /** 캐시가 죽었으면 "비어 있다"고 보고 진행한다. 틀렸다면 DB 유니크 제약이 막는다. */
    private boolean isTakenOrUnknown(SlotId slot) {
        try {
            return slots.isTaken(slot);
        } catch (CacheUnavailableException e) {
            return false;
        }
    }
}
