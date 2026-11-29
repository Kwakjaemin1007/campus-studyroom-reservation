package com.studyroom.control.policy.api;

public class UnknownPolicyException extends RuntimeException {
    public UnknownPolicyException(String name) {
        super("unknown policy: " + name);
    }
}
