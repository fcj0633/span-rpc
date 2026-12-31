package edu.swu.fcj.spanrpc.registry;

import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.time.Deadline;

import java.util.List;

/** 一个消费者私有的发现适配器，返回健康且启用的实例地址。 */
public interface ServiceDiscovery {
    List<IpEndpoint> discover(ServiceIdentity service, Deadline deadline);

    CleanupReport shutdown(Deadline deadline);
}
