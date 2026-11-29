package com.studyroom.control.reservation.api;

/**
 * 예약 상태를 바꾸는 유일한 구현(ReservationLifecycle)의 전체 창구. 조립하는 곳만 이 타입을 쓴다.
 * 쓰는 쪽은 필요한 역할만 받는다(인터페이스 분리):
 *  - IAllocationOutcome   : 배정 결과 기록(보류·확정·거절)  ← 배정 구역
 *  - IAttendance          : 입실·노쇼 해제·이용 종료         ← 예약 구역의 수신자
 *  - IReservationCommands : 취소                            ← 학생 API, 정책 구역(시험 기간 등록)
 * 모든 전이는 조건부 갱신(updateStatusIf)이라 메시지가 늦게 오거나 두 번 와도 결과가 같다.
 */
public interface IReservationLifecycle extends IAllocationOutcome, IAttendance, IReservationCommands {
}
