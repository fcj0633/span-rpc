package edu.swu.fcj.spanrpc.codec;

public sealed interface PlanEntry {
    record Ready(MethodPlan plan) implements PlanEntry {}
    record Unsupported(PlanReason reason, String position) implements PlanEntry {}
}
