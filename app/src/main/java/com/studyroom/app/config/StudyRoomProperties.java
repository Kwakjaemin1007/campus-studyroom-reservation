package com.studyroom.app.config;

import com.studyroom.control.policy.CreditBettingPolicy;
import com.studyroom.SystemConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** application.yml의 studyroom.* 값. */
@ConfigurationProperties(prefix = "studyroom")
public class StudyRoomProperties {
    private int workers = 16;
    private int graceMinutes = 10;
    private int collectWindowMinutes = 10;
    /** 시연·점검용. 정하면 graceMinutes 대신 쓴다(노쇼 해제를 몇 초 만에 보려고). */
    private Integer graceSeconds;
    /** 시연·점검용. 정하면 collectWindowMinutes 대신 쓴다. */
    private Integer collectWindowSeconds;
    private int initialCredits = 100;
    private CreditBettingPolicy.Pricing pricing = CreditBettingPolicy.Pricing.FIRST_PRICE;
    private int perUserRate = 5;
    private int globalRate = 5000;
    private String initialPolicy = "FCFS";
    private int minPartySize = 2;
    /** 이 횟수만큼 받아도 실패하면 DLQ로 간다. aws 프로필에서는 큐의 redrive 설정(Terraform max_receive_count)과 같은 값으로 맞춘다. */
    private Integer maxReceiveCount;
    private final Aws aws = new Aws();

    public SystemConfig toSystemConfig() {
        SystemConfig d = SystemConfig.defaults();
        Duration grace = graceSeconds != null ? Duration.ofSeconds(graceSeconds) : Duration.ofMinutes(graceMinutes);
        Duration collectWindow = collectWindowSeconds != null
                ? Duration.ofSeconds(collectWindowSeconds) : Duration.ofMinutes(collectWindowMinutes);
        return new SystemConfig(workers, d.lockLease(), grace,
                collectWindow, initialCredits, pricing, perUserRate, globalRate,
                maxReceiveCount != null ? maxReceiveCount : d.maxReceiveCount(), d.switchIdleWait(), d.switchLease(), initialPolicy, minPartySize);
    }

    public static class Aws {
        private String admissionQueueUrl;
        private String timerQueueUrl;
        private String admissionDlqUrl;
        private String timerDlqUrl;
        private String timerQueueArn;
        private String schedulerRoleArn;
        private String schedulerGroup = "default";
        private String redisAddress;
        // Redis 장애 때 빨리 실패해서 fail-open 경로로 넘어가게 하는 짧은 제한 시간 (Redisson 기본값은 3초 x 재시도 4회)
        private int redisTimeoutMillis = 300;
        private int redisConnectTimeoutMillis = 500;
        private int redisRetryAttempts = 1;
        private int redisRetryIntervalMillis = 100;
        // SQS·Scheduler 클라이언트의 HTTP 연결 풀 (SDK 기본은 연결 50개)
        private int httpMaxConnections = 200;
        private int httpConnectionAcquisitionTimeoutMillis = 2000;
        // timer 큐 메시지를 동시에 처리할 스레드 수
        private int timerHandlerThreads = 4;
        // 접수 큐 nack 때 다시 보이기까지 기다리는 기본 초. 수신 횟수만큼 두 배씩 늘고 최대 30초
        private int nackBackoffSeconds = 2;

        public String getAdmissionQueueUrl() { return admissionQueueUrl; }
        public void setAdmissionQueueUrl(String v) { this.admissionQueueUrl = v; }
        public String getTimerQueueUrl() { return timerQueueUrl; }
        public void setTimerQueueUrl(String v) { this.timerQueueUrl = v; }
        public String getAdmissionDlqUrl() { return admissionDlqUrl; }
        public void setAdmissionDlqUrl(String v) { this.admissionDlqUrl = v; }
        public String getTimerDlqUrl() { return timerDlqUrl; }
        public void setTimerDlqUrl(String v) { this.timerDlqUrl = v; }
        public String getTimerQueueArn() { return timerQueueArn; }
        public void setTimerQueueArn(String v) { this.timerQueueArn = v; }
        public String getSchedulerRoleArn() { return schedulerRoleArn; }
        public void setSchedulerRoleArn(String v) { this.schedulerRoleArn = v; }
        public String getSchedulerGroup() { return schedulerGroup; }
        public void setSchedulerGroup(String v) { this.schedulerGroup = v; }
        public String getRedisAddress() { return redisAddress; }
        public void setRedisAddress(String v) { this.redisAddress = v; }
        public int getRedisTimeoutMillis() { return redisTimeoutMillis; }
        public void setRedisTimeoutMillis(int v) { this.redisTimeoutMillis = v; }
        public int getRedisConnectTimeoutMillis() { return redisConnectTimeoutMillis; }
        public void setRedisConnectTimeoutMillis(int v) { this.redisConnectTimeoutMillis = v; }
        public int getRedisRetryAttempts() { return redisRetryAttempts; }
        public void setRedisRetryAttempts(int v) { this.redisRetryAttempts = v; }
        public int getRedisRetryIntervalMillis() { return redisRetryIntervalMillis; }
        public void setRedisRetryIntervalMillis(int v) { this.redisRetryIntervalMillis = v; }
        public int getHttpMaxConnections() { return httpMaxConnections; }
        public void setHttpMaxConnections(int v) { this.httpMaxConnections = v; }
        public int getHttpConnectionAcquisitionTimeoutMillis() { return httpConnectionAcquisitionTimeoutMillis; }
        public void setHttpConnectionAcquisitionTimeoutMillis(int v) { this.httpConnectionAcquisitionTimeoutMillis = v; }
        public int getTimerHandlerThreads() { return timerHandlerThreads; }
        public void setTimerHandlerThreads(int v) { this.timerHandlerThreads = v; }
        public int getNackBackoffSeconds() { return nackBackoffSeconds; }
        public void setNackBackoffSeconds(int v) { this.nackBackoffSeconds = v; }
    }

    public Aws getAws() { return aws; }
    public int getWorkers() { return workers; }
    public void setWorkers(int v) { this.workers = v; }
    public int getGraceMinutes() { return graceMinutes; }
    public void setGraceMinutes(int v) { this.graceMinutes = v; }
    public int getCollectWindowMinutes() { return collectWindowMinutes; }
    public void setCollectWindowMinutes(int v) { this.collectWindowMinutes = v; }
    public Integer getGraceSeconds() { return graceSeconds; }
    public void setGraceSeconds(Integer v) { this.graceSeconds = v; }
    public Integer getCollectWindowSeconds() { return collectWindowSeconds; }
    public void setCollectWindowSeconds(Integer v) { this.collectWindowSeconds = v; }
    public int getInitialCredits() { return initialCredits; }
    public void setInitialCredits(int v) { this.initialCredits = v; }
    public CreditBettingPolicy.Pricing getPricing() { return pricing; }
    public void setPricing(CreditBettingPolicy.Pricing v) { this.pricing = v; }
    public int getPerUserRate() { return perUserRate; }
    public void setPerUserRate(int v) { this.perUserRate = v; }
    public int getGlobalRate() { return globalRate; }
    public void setGlobalRate(int v) { this.globalRate = v; }
    public String getInitialPolicy() { return initialPolicy; }
    public void setInitialPolicy(String v) { this.initialPolicy = v; }
    public int getMinPartySize() { return minPartySize; }
    public void setMinPartySize(int v) { this.minPartySize = v; }
    public Integer getMaxReceiveCount() { return maxReceiveCount; }
    public void setMaxReceiveCount(Integer v) { this.maxReceiveCount = v; }
}
