package com.studyroom.app.web;

import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import software.amazon.awssdk.core.exception.SdkException;

import java.util.Map;

/**
 * 컨트롤러 밖으로 새어 나온 예외를 앱의 오류 모양 {"error": 문자열}로 바꾼다.
 * 컨트롤러가 이미 돌려주는 상태 코드(코어의 ApiResponse 변환, 400)는 건드리지 않는다.
 *
 * DB·Redis·AWS SDK 장애는 500이 아니라 503이다. 화면은 503을 지수 백오프로 다시 시도한다(domain/errors.ts).
 * 스택 트레이스는 남기지 않고 한 줄만 기록한다(장애 중 로그가 폭주하지 않게).
 */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler({DataAccessException.class, TransactionException.class, RedisException.class, SdkException.class})
    ResponseEntity<Object> infrastructureFailure(RuntimeException e) {
        log.warn("인프라 장애로 503 응답: {}: {}", e.getClass().getSimpleName(), e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(Map.of("error", "일시적으로 처리할 수 없습니다. 잠시 후 다시 시도해 주세요"));
    }

    /** 본문 JSON이 깨졌거나 형식(날짜 등)이 틀린 경우. 스프링 기본도 400이라 상태 코드는 같고 본문만 맞춘다. */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Object> badRequest(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("error", "요청 형식이 올바르지 않습니다"));
    }
}
