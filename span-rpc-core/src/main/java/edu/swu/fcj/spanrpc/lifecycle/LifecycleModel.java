package edu.swu.fcj.spanrpc.lifecycle;

import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.error.Failure;
import edu.swu.fcj.spanrpc.error.FailureOrigin;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;

import java.util.Objects;
import java.util.Optional;

import static edu.swu.fcj.spanrpc.lifecycle.LifecycleState.*;
import static edu.swu.fcj.spanrpc.lifecycle.StartOutcome.Kind.*;

/**
 * 单实例基础状态模型。调用者必须在共同协调边界内序列化所有读写，
 * 包括现有状态许可与真实接纳/发布之间的操作。
 */
public final class LifecycleModel {
    private final NanoClock clock;
    private final LifecycleConfig config;

    private LifecycleState state = CREATED;
    private Deadline startDeadline;
    private StartOutcome startOutcome;
    private Deadline failureCleanupDeadline;
    private CloseRequest closeOwner;
    private CleanupReport closeReport;

    public LifecycleModel(NanoClock clock, LifecycleConfig config) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = Objects.requireNonNull(config, "config");
    }

    public LifecycleState state() { return state; }
    public Optional<StartOutcome> startOutcome() { return Optional.ofNullable(startOutcome); }
    public Optional<Deadline> failureCleanupDeadline() { return Optional.ofNullable(failureCleanupDeadline); }
    public Optional<CleanupReport> closeReport() { return Optional.ofNullable(closeReport); }

    public Deadline beginStart() {
        if (state != CREATED) {
            RpcErrorCode code = state == CLOSING || state == CLOSED ? RpcErrorCode.CLOSING : RpcErrorCode.NOT_READY;
            throw new RpcException(Failure.local(code, FailureStage.LIFECYCLE));
        }
        startDeadline = Deadline.afterMillis(clock, config.startupTimeoutMillis());
        state = STARTING;
        return startDeadline;
    }

    /**
     * failureOrNull 为拥有者确认的启动失败，null 表示必要步骤已确认成功。
     * 返回 true 表示本次实际发布 RUNNING；迟到结果不改变已确定事实。
     */
    public boolean finishStart(Deadline startIdentity, Failure failureOrNull) {
        if (startDeadline == null || startIdentity != startDeadline) {
            throw new IllegalArgumentException("Invalid startup identity");
        }
        if (state != STARTING) {
            return false;
        }
        if (failureOrNull != null && failureOrNull.origin() != FailureOrigin.LOCAL) {
            throw new IllegalArgumentException("Startup failure must be local");
        }
        long now = clock.nanoTime();
        if (startDeadline.remainingNanosAt(now) > 0 && failureOrNull == null) {
            startOutcome = new StartOutcome(SUCCESS, null);
            state = RUNNING;
            return true;
        }

        StartOutcome outcome = startDeadline.remainingNanosAt(now) == 0
                ? timedOut() : new StartOutcome(FAILED, failureOrNull);
        Deadline cleanup = Deadline.fromStart(clock, now, config.startupCleanupTimeoutMillis());
        startOutcome = outcome;
        failureCleanupDeadline = cleanup;
        state = START_FAILED;
        return false;
    }

    public CloseRequest beginClose() {
        if (closeOwner != null) {
            return new CloseRequest(closeOwner.deadline(), false);
        }
        long now = clock.nanoTime();
        CloseRequest request = new CloseRequest(Deadline.fromStart(clock, now, config.closeTimeoutMillis()), true);
        if (state == STARTING) {
            startOutcome = startDeadline.remainingNanosAt(now) == 0 ? timedOut()
                    : new StartOutcome(ABORTED, Failure.local(RpcErrorCode.CLOSING, FailureStage.LIFECYCLE));
        }
        closeOwner = request;
        state = CLOSING;
        return request;
    }

    /** 仅首个关闭请求的真实拥有者发布报告；既定报告不可改写。 */
    public CleanupReport finishClose(CloseRequest ownerIdentity, CleanupReport actualReport) {
        if (closeOwner == null || ownerIdentity != closeOwner) {
            throw new IllegalArgumentException("Invalid close owner identity");
        }
        if (state == CLOSED) {
            return closeReport;
        }
        closeReport = Objects.requireNonNull(actualReport, "actualReport");
        state = CLOSED;
        return closeReport;
    }

    private static StartOutcome timedOut() {
        return new StartOutcome(TIMED_OUT, Failure.local(RpcErrorCode.NOT_READY, FailureStage.LIFECYCLE));
    }
}
