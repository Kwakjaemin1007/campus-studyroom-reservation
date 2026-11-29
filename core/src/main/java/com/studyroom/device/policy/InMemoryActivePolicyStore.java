package com.studyroom.device.policy;

import com.studyroom.control.policy.api.ActivePolicy;
import com.studyroom.control.policy.api.IActivePolicyStore;


public final class InMemoryActivePolicyStore implements IActivePolicyStore {
    private volatile ActivePolicy active;

    @Override
    public ActivePolicy get() {
        return active;
    }

    @Override
    public void set(ActivePolicy active) {
        this.active = active;
    }
}
