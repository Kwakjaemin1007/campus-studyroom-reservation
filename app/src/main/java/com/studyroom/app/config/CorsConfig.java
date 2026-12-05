package com.studyroom.app.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

/**
 * 화면(frontend)을 다른 주소에서 열었을 때(빌드한 파일을 따로 호스팅, 개발 서버에 직접 붙기 등) 브라우저가 막지 않게 한다.
 * 개발 서버(npm run dev)를 쓰면 프록시가 같은 출처로 맞춰 주므로 이 설정이 필요 없다.
 *
 * 허용 주소는 studyroom.cors.allowed-origins(쉼표로 여러 개). 기본값은 Vite 개발 서버 주소다.
 * 화면이 읽는 응답 헤더(Retry-After)와 보내는 헤더(Authorization, Idempotency-Key)를 열어 둔다.
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {
    private final String[] allowedOrigins;

    public CorsConfig(@Value("${studyroom.cors.allowed-origins:http://localhost:5173}") String allowedOrigins) {
        this.allowedOrigins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(allowedOrigins)
                .allowedMethods("GET", "POST", "DELETE", "OPTIONS")
                .allowedHeaders("Authorization", "Content-Type", "Idempotency-Key", "Accept")
                .exposedHeaders("Retry-After")
                .maxAge(3600);
    }
}
