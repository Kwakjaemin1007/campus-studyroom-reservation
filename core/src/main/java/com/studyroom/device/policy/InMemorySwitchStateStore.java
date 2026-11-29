package com.studyroom.device.policy;


import com.studyroom.control.policy.api.ISwitchStateStore;
import com.studyroom.control.policy.api.SwitchPhase;
import com.studyroom.control.policy.api.SwitchStatus;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public final class InMemorySwitchStateStore implements ISwitchStateStore {
    private final AtomicReference<SwitchPhase> phase = new AtomicReference<>(SwitchPhase.ACTIVE);
    private volatile Instant leaseExpiry;
    private final Map<String, SwitchStatus> statuses = new ConcurrentHashMap<>();

    @Override
    public SwitchPhase get() {
        return phase.get();
    }

    @Override
    public boolean compareAndSet(SwitchPhase expect, SwitchPhase update) {
        return phase.compareAndSet(expect, update);
    }

    @Override
    public void setLeaseExpiry(Instant until) {
        this.leaseExpiry = until;
    }

    @Override
    public Instant leaseExpiry() {
        return leaseExpiry;
    }

    @Override
    public void saveStatus(SwitchStatus status) {
        statuses.put(status.switchId(), status);
    }

    @Override
    public Optional<SwitchStatus> findStatus(String switchId) {
        return Optional.ofNullable(statuses.get(switchId));
    }
}
