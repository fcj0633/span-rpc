package edu.swu.fcj.spanrpc.lifecycle;

import edu.swu.fcj.spanrpc.time.Deadline;
import java.util.Objects;

/** 首次关闭拥有者或加入同一期限的跟随者。完成操作还须检查真实对象身份。 */
public record CloseRequest(Deadline deadline, boolean owner) {
    public CloseRequest {
        Objects.requireNonNull(deadline, "deadline");
    }
}
