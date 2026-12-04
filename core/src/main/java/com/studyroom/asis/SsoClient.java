package com.studyroom.asis;

import java.util.concurrent.TimeUnit;

/**
 * AS-IS가 호출하는 학사 SSO. 신청할 때마다 구성원 한 명당 한 번씩 재학생인지 물어본다.
 * 응답 시간은 가정값(생성자 인자)이고, 기본 0이다.
 */
public final class SsoClient {
    private final long latencyNanos;

    public SsoClient(long latencyMillis) {
        this.latencyNanos = TimeUnit.MILLISECONDS.toNanos(latencyMillis);
    }

    /** 토큰("user:학번")에서 학번을 꺼낸다. 형식이 틀리면 null. */
    public String userIdOf(String token) {
        if (token == null || !token.startsWith("user:") || token.length() <= 5) return null;
        return token.substring(5);
    }

    public boolean isEnrolled(String studentId) {
        if (latencyNanos > 0) {
            try {
                TimeUnit.NANOSECONDS.sleep(latencyNanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return !studentId.startsWith("000");
    }
}
