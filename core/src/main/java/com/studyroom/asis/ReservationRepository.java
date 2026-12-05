package com.studyroom.asis;

import com.studyroom.sim.SimulatedDb;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AS-IS 저장소(DB를 흉내 낸 메모리 구현). (방, 시작 시각)에 유니크 제약이 있어서 이중 예약은 DB가 막는다.
 * 쿼리 한 번은 SimulatedDb의 연결 하나와 지연을 쓴다.
 */
public class ReservationRepository {
    /** 유니크 제약 위반. 경쟁에서 진 쪽이 INSERT에서 받는다. */
    public static final class DuplicateKeyException extends RuntimeException {
        public DuplicateKeyException(String key) {
            super("duplicate key: " + key);
        }
    }

    private final SimulatedDb db;
    private final Map<String, Reservation> byKey = new HashMap<>();   // 유니크 인덱스: 방@시작시각
    private final AtomicLong ids = new AtomicLong();

    public ReservationRepository(SimulatedDb db) {
        this.db = db;
    }

    private static String key(String roomId, Instant startsAt) {
        return roomId + "@" + startsAt;
    }

    /** SELECT */
    public boolean existsByRoomAndStartsAt(String roomId, Instant startsAt) {
        return db.query(() -> {
            synchronized (this) {
                Reservation r = byKey.get(key(roomId, startsAt));
                return r != null && r.status() == ReservationStatus.RESERVED;
            }
        });
    }

    /** INSERT. 같은 (방, 시작 시각)이 이미 있으면 DuplicateKeyException. */
    public Reservation save(String roomId, Instant startsAt, List<String> memberIds) {
        return db.query(() -> {
            synchronized (this) {
                String k = key(roomId, startsAt);
                Reservation old = byKey.get(k);
                if (old != null && old.status() == ReservationStatus.RESERVED) throw new DuplicateKeyException(k);
                Reservation r = new Reservation(ids.incrementAndGet(), roomId, startsAt, List.copyOf(memberIds), ReservationStatus.RESERVED);
                byKey.put(k, r);
                return r;
            }
        });
    }

    /** 검증용 전체 조회(쿼리 비용 없음). */
    public synchronized List<Reservation> all() {
        return new ArrayList<>(byKey.values());
    }
}
