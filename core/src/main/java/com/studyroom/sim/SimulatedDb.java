package com.studyroom.sim;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * DB 비용을 흉내 내는 공용 부품(비교 측정 전용). 실제 DB가 아니라 두 가지 가정만 담는다.
 *  - 연결 풀: 동시에 쓸 수 있는 연결은 poolSize개. 못 얻고 timeout이 지나면 PoolTimeoutException(서버 입장에서는 503)
 *  - 쿼리 지연: 쿼리 한 번마다 연결을 쥔 채 queryLatency만큼 기다린다
 * AS-IS와 TO-BE의 저장소가 같은 값을 쓰도록 이 클래스 하나로 만든다.
 */
public final class SimulatedDb {
    /** 연결을 제한 시간 안에 얻지 못했다. */
    public static final class PoolTimeoutException extends RuntimeException {
        public PoolTimeoutException(String message) {
            super(message);
        }
    }

    private final Semaphore pool;
    private final long latencyNanos;
    private final long timeoutNanos;
    private final AtomicLong queries = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();
    private final ThreadLocal<Boolean> inTransaction = ThreadLocal.withInitial(() -> false);

    public SimulatedDb(int poolSize, long queryLatencyMillis, long acquireTimeoutMillis) {
        this.pool = new Semaphore(poolSize, true);
        this.latencyNanos = TimeUnit.MILLISECONDS.toNanos(queryLatencyMillis);
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(acquireTimeoutMillis);
    }

    /** 쿼리 한 번. 연결을 얻어 지연만큼 쥐고 있다가 work를 실행한다. 트랜잭션 안이면 이미 쥔 연결을 쓴다. */
    public <T> T query(Supplier<T> work) {
        queries.incrementAndGet();
        if (inTransaction.get()) {
            pause();
            return work.get();
        }
        acquire();
        try {
            pause();
            return work.get();
        } finally {
            pool.release();
        }
    }

    public void run(Runnable work) {
        query(() -> {
            work.run();
            return null;
        });
    }

    /** 요청 내내 연결을 쥐는 방식(@Transactional 메서드). 안에서 부른 query는 같은 연결을 쓴다. */
    public <T> T transaction(Supplier<T> body) {
        acquire();
        inTransaction.set(true);
        try {
            return body.get();
        } finally {
            inTransaction.set(false);
            pool.release();
        }
    }

    private void acquire() {
        try {
            if (!pool.tryAcquire(timeoutNanos, TimeUnit.NANOSECONDS)) {
                timeouts.incrementAndGet();
                throw new PoolTimeoutException("DB 연결을 " + TimeUnit.NANOSECONDS.toMillis(timeoutNanos) + "ms 안에 얻지 못했다");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PoolTimeoutException("interrupted");
        }
    }

    private void pause() {
        if (latencyNanos <= 0) return;
        try {
            TimeUnit.NANOSECONDS.sleep(latencyNanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public long queries() {
        return queries.get();
    }

    public long poolTimeouts() {
        return timeouts.get();
    }
}
