package com.studyroom.asis;

import java.time.Instant;
import java.util.List;

/**
 * AS-IS 컨트롤러. POST /reservations 하나. 토큰을 풀고 서비스에 넘긴다.
 * setUnavailable은 재배포 중(서비스가 내려가 있는 동안)을 흉내 낸다. 그동안은 모든 요청이 503이다.
 */
public class ReservationController {
    private final ReservationService service;
    private final SsoClient sso;
    private volatile boolean unavailable;

    public ReservationController(ReservationService service, SsoClient sso) {
        this.service = service;
        this.sso = sso;
    }

    public void setUnavailable(boolean unavailable) {
        this.unavailable = unavailable;
    }

    public Response reserve(String token, String roomId, Instant startsAt, List<String> memberIds) {
        if (unavailable) return new Response(503, "서비스 점검 중(재배포)");
        String userId = sso.userIdOf(token);
        if (userId == null) return new Response(401, "로그인이 필요합니다");
        return service.reserve(userId, roomId, startsAt, memberIds);
    }
}
