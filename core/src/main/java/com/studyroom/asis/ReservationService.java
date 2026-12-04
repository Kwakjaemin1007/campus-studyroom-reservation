package com.studyroom.asis;

import com.studyroom.sim.SimulatedDb;

import java.time.Instant;
import java.util.List;

/**
 * AS-IS 예약 서비스. 순서: 재학생 확인(SSO) → 같은 방·시각 조회(SELECT) → 있으면 409 → 저장(INSERT) → 200.
 * 선착순이 코드에 박혀 있다(assignFirstCome). 배정 규칙을 바꾸려면 이 클래스를 고치고 다시 배포해야 한다.
 */
public class ReservationService {
    private final ReservationRepository repository;
    private final SsoClient sso;
    private final SimulatedDb db;
    private final boolean holdConnectionPerRequest;

    /**
     * @param holdConnectionPerRequest true면 reserve 전체가 하나의 트랜잭션처럼 연결을 쥔다(SSO 호출 동안도).
     *                                 false면 쿼리마다 연결을 빌렸다 돌려준다. 실제 AS-IS가 어느 쪽인지는 모른다(가정값)
     */
    public ReservationService(ReservationRepository repository, SsoClient sso, SimulatedDb db, boolean holdConnectionPerRequest) {
        this.repository = repository;
        this.sso = sso;
        this.db = db;
        this.holdConnectionPerRequest = holdConnectionPerRequest;
    }

    public Response reserve(String requesterId, String roomId, Instant startsAt, List<String> memberIds) {
        try {
            return holdConnectionPerRequest
                    ? db.transaction(() -> doReserve(roomId, startsAt, memberIds))
                    : doReserve(roomId, startsAt, memberIds);
        } catch (SimulatedDb.PoolTimeoutException e) {
            return new Response(503, "DB 연결 대기 초과");
        } catch (ReservationRepository.DuplicateKeyException e) {
            return new Response(409, "이미 예약된 방입니다");   // 경쟁에서 진 쪽은 INSERT에서 알게 된다
        }
    }

    private Response doReserve(String roomId, Instant startsAt, List<String> memberIds) {
        for (String m : memberIds) {
            if (!sso.isEnrolled(m)) return new Response(400, "재학생이 아닙니다: " + m);
        }
        if (repository.existsByRoomAndStartsAt(roomId, startsAt)) return new Response(409, "이미 예약된 방입니다");
        Reservation r = assignFirstCome(roomId, startsAt, memberIds);
        return new Response(200, "예약 완료 #" + r.id());
    }

    /** 선착순(먼저 INSERT에 성공한 쪽이 갖는다). 다른 규칙으로 바꾸려면 이 메서드와 reserve를 고친다. */
    private Reservation assignFirstCome(String roomId, Instant startsAt, List<String> memberIds) {
        return repository.save(roomId, startsAt, memberIds);
    }
}
