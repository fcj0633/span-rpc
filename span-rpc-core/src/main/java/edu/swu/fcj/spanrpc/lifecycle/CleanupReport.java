package edu.swu.fcj.spanrpc.lifecycle;

/** 报告时点的真实残余责任；由资源所有者提供计数。 */
public record CleanupReport(long remainingLocalResponsibilities, long uncertainRemoteResponsibilities) {
    public CleanupReport {
        if (remainingLocalResponsibilities < 0 || uncertainRemoteResponsibilities < 0) {
            throw new IllegalArgumentException("Remaining responsibilities must be non-negative");
        }
    }

    public boolean complete() {
        return remainingLocalResponsibilities == 0 && uncertainRemoteResponsibilities == 0;
    }
}
