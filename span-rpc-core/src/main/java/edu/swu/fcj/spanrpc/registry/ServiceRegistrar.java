package edu.swu.fcj.spanrpc.registry;

import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.time.Deadline;

import java.util.List;

/** 一个提供者私有的注册适配器，负责回滚其提交的登记。 */
public interface ServiceRegistrar {
    void register(List<ServiceIdentity> services, IpEndpoint advertised, Deadline deadline);

    CleanupReport shutdown(Deadline deadline);
}
