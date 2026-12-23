package edu.swu.fcj.spanrpc.lifecycle;

/** 角色的概念状态。实际接纳与状态转换必须由角色共同协调。 */
public enum LifecycleState {
    CREATED, STARTING, RUNNING, START_FAILED, CLOSING, CLOSED;

    public boolean allowsReference() {
        return this == CREATED || this == STARTING || this == RUNNING;
    }

    public boolean allowsExposureChange() {
        return this == CREATED;
    }

    public boolean allowsAdmission() {
        return this == RUNNING;
    }
}
