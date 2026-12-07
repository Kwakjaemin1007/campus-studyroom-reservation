package com.studyroom.device.allocation;


import com.studyroom.control.allocation.api.ISlotLock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Redisson RLock을 흉내 낸 메모리 락. lease가 지나면 다른 쪽이 잡을 수 있다.
 * 잡은 스레드만 풀 수 있다(RedissonSlotLock의 isHeldByCurrentThread와 같다). 임대가 지나 남이 다시 잡은 락을
 * 느린 앞 주인이 뒤늦게 풀어 버리면 두 워커가 같은 슬롯을 동시에 만지게 된다.
 */
public final class InMemorySlotLock implements ISlotLock {
    private record Held(long expiryNanos, long ownerThreadId) {
    }

    private final ConcurrentHashMap<String, Held> held = new ConcurrentHashMap<>();

    @Override
    public boolean tryLock(String slotKey, Duration lease) {
        long now = System.nanoTime();
        long me = Thread.currentThread().getId();
        boolean[] acquired = {false};
        held.compute(slotKey, (k, cur) -> {
            if (cur == null || cur.expiryNanos() - now <= 0) {
                acquired[0] = true;
                return new Held(now + lease.toNanos(), me);
            }
            return cur;
        });
        return acquired[0];
    }

    @Override
    public void unlock(String slotKey) {
        long now = System.nanoTime();
        long me = Thread.currentThread().getId();
        // 내가 잡은 락이거나 이미 임대가 끝난(아무도 안 쓰는) 락만 지운다.
        held.computeIfPresent(slotKey, (k, cur) -> cur.ownerThreadId() == me || cur.expiryNanos() - now <= 0 ? null : cur);
    }
}
