package com.studyroom.device.credit;

import com.studyroom.control.credit.api.CreditHold;
import com.studyroom.control.credit.api.ICreditRepository;
import com.studyroom.sim.SimulatedDb;

import java.util.List;
import java.util.function.ToIntFunction;

/** 크레딧 저장소에 DB 비용을 입히는 데코레이터. AS-IS 비교 측정에서만 쓴다. */
public final class LatencyCreditRepository implements ICreditRepository {
    private final ICreditRepository inner;
    private final SimulatedDb db;

    public LatencyCreditRepository(ICreditRepository inner, SimulatedDb db) {
        this.inner = inner;
        this.db = db;
    }

    @Override
    public void resetIfOtherPeriod(String userId, String periodId, int grant) {
        db.run(() -> inner.resetIfOtherPeriod(userId, periodId, grant));
    }

    @Override
    public int balance(String userId) {
        return db.query(() -> inner.balance(userId));
    }

    @Override
    public boolean holdIfAffordable(CreditHold hold) {
        return db.query(() -> inner.holdIfAffordable(hold));
    }

    @Override
    public void release(String reservationId, ToIntFunction<CreditHold> refundOf) {
        db.run(() -> inner.release(reservationId, refundOf));
    }

    @Override
    public List<CreditHold> holdsOf(String reservationId) {
        return db.query(() -> inner.holdsOf(reservationId));
    }

    @Override
    public int heldSum(String userId, String periodId) {
        return db.query(() -> inner.heldSum(userId, periodId));
    }

    @Override
    public int holdCount() {
        return db.query(inner::holdCount);
    }
}
