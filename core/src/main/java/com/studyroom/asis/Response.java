package com.studyroom.asis;

/** AS-IS 응답. HTTP 상태 코드와 메시지만 있다. */
public record Response(int status, String message) {
}
