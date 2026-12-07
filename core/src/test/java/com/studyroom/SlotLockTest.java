package com.studyroom;

import com.studyroom.device.allocation.InMemorySlotLock;
import org.junit.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 락 임대(lease)가 지난 뒤의 소유권. Redisson은 소유한 스레드만 풀 수 있다(RedissonSlotLock도 isHeldByCurrentThread로 확인). */
public class SlotLockTest {
    @Test
    public void staleOwnerCannotReleaseTheLockThatAnotherWorkerTookAfterTheLeaseExpired() throws Exception {
        InMemorySlotLock lock = new InMemorySlotLock();
        // 워커 A가 잡고 오래 걸려 임대가 지난다.
        assertTrue(lock.tryLock("R1@x", Duration.ofMillis(30)));
        Thread.sleep(60);

        // 워커 B가 임대 만료 뒤 같은 슬롯 락을 잡는다.
        AtomicBoolean bGotIt = new AtomicBoolean();
        Thread b = new Thread(() -> bGotIt.set(lock.tryLock("R1@x", Duration.ofSeconds(30))));
        b.start();
        b.join();
        assertTrue(bGotIt.get());

        // 느리던 A가 뒤늦게 unlock해도 B의 락은 그대로여야 한다. 그래야 C가 B와 동시에 들어오지 못한다.
        lock.unlock("R1@x");
        assertFalse("A의 늦은 unlock이 B의 락을 풀어 버렸다", lock.tryLock("R1@x", Duration.ofSeconds(30)));
    }

    @Test
    public void ownerCanReleaseAndLockIsReusable() {
        InMemorySlotLock lock = new InMemorySlotLock();
        assertTrue(lock.tryLock("k", Duration.ofSeconds(5)));
        assertFalse(lock.tryLock("k", Duration.ofSeconds(5)));
        lock.unlock("k");
        assertTrue(lock.tryLock("k", Duration.ofSeconds(5)));
    }
}
