package com.studyroom.control.availability.api;

import com.studyroom.domain.AllocationDecision;
import com.studyroom.domain.ReservationRequest;
import com.studyroom.domain.SlotId;

import java.util.List;

/**
 * 배정 결과를 예약에 기록하는 창구. 배정(성능 구역)이 쓴다.
 * 판정한 결과(보류·확정·거절)만 남길 수 있고, 입실·노쇼·취소는 이 창구로 할 수 없다.
 */
public interface IAllocationOutcome {
    enum ConfirmResult { CONFIRMED, SLOT_TAKEN, DUPLICATE }

    enum HoldResult { HELD, REJECTED, DUPLICATE }

    /** 마감형 정책의 접수: REQUESTED로 저장한다. 입찰액이 있으면 크레딧을 보류한다. */
    HoldResult hold(ReservationRequest request, int policyVersion, String policyName);

    /** 확정 트랜잭션(예산 50ms). 슬롯이 이미 찼으면 거절로 기록하고 SLOT_TAKEN을 돌려준다. */
    ConfirmResult confirm(ReservationRequest request, AllocationDecision decision, int policyVersion, String policyName);

    /** 거절로 기록한다. 보류한 크레딧은 환불하고 구성원 전원에게 알린다. */
    void reject(ReservationRequest request, String reason, int policyVersion, String policyName);

    /** 슬롯에 보류(REQUESTED) 중인 요청을 도착순으로. */
    List<ReservationRequest> heldRequests(SlotId slot);
}
