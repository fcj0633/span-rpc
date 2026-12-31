package edu.swu.fcj.spanrpc.registry.nacos;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.RegistrySettings;
import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.Failure;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.lifecycle.CleanupReport;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.registry.ServiceDiscovery;
import edu.swu.fcj.spanrpc.registry.ServiceRegistrar;
import edu.swu.fcj.spanrpc.time.Deadline;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/** 将单个 SpanRPC 角色的服务身份与 Nacos Naming 操作连接起来。 */
public final class NacosRegistry implements ServiceRegistrar, ServiceDiscovery {
    public static final String GROUP = "SPANRPC";
    private static final String CLUSTER = "DEFAULT";
    private static final int MAX_QUEUED = 4;
    private static final int MAX_INSTANCES = 128;

    private final Properties properties;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_QUEUED + 1), task -> {
                var thread = new Thread(task, "spanrpc-nacos");
                thread.setDaemon(true);
                return thread;
            });
    private final Set<String> attempted = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;
    private volatile boolean sdkOwned;
    // 仅由 worker 访问。注册、注销和 SDK 释放依提交顺序发生。
    private NamingService naming;
    private Instance instance;

    private NacosRegistry(RegistrySettings settings, String username, String password) {
        properties = new Properties();
        properties.setProperty(PropertyKeyConst.SERVER_ADDR, settings.endpoints().stream()
                .map(endpoint -> {
                    String host = endpoint.host();
                    return (host.contains(":") ? "[" + host + "]" : host) + ":" + endpoint.port();
                }).collect(Collectors.joining(",")));
        properties.setProperty(PropertyKeyConst.NAMING_LOAD_CACHE_AT_START, "false");
        if ((username == null) != (password == null)) {
            throw new IllegalArgumentException("Nacos credentials must be supplied together");
        }
        if (username != null) {
            properties.setProperty(PropertyKeyConst.USERNAME, username);
            properties.setProperty(PropertyKeyConst.PASSWORD, password);
        }
    }

    public static ServiceRegistrar registrar(RegistrySettings settings, String username, String password) {
        return new NacosRegistry(settings, username, password);
    }

    public static ServiceDiscovery discovery(RegistrySettings settings, String username, String password) {
        return new NacosRegistry(settings, username, password);
    }

    public static String serviceName(ServiceIdentity identity) {
        return "spanrpc." + encode(identity.interfaceName()) + "." + encode(identity.group()) + "."
                + encode(identity.version());
    }

    private static String encode(String field) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(field)) {
            throw new IllegalArgumentException("Invalid service identity");
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(field.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void register(List<ServiceIdentity> services, IpEndpoint advertised, Deadline deadline) {
        perform(() -> {
            if (instance != null) throw failure(RpcErrorCode.REGISTRATION, FailureStage.REGISTRATION);
            instance = new Instance();
            instance.setIp(advertised.address().getHostAddress());
            instance.setPort(advertised.port());
            instance.setClusterName(CLUSTER);
            instance.setEphemeral(true);
            var sdk = naming();
            for (var service : services) {
                String name = serviceName(service);
                synchronized (this) {
                    checkProgress(deadline, FailureStage.REGISTRATION);
                    attempted.add(name);
                }
                sdk.registerInstance(name, GROUP, instance);
            }
            return null;
        }, deadline, FailureStage.REGISTRATION, RpcErrorCode.REGISTRATION);
    }

    @Override
    public List<IpEndpoint> discover(ServiceIdentity service, Deadline deadline) {
        return perform(() -> {
            var instances = naming().getAllInstances(serviceName(service), GROUP, false);
            if (instances.size() > MAX_INSTANCES) throw failure(RpcErrorCode.DISCOVERY, FailureStage.DISCOVERY);
            Set<IpEndpoint> targets = new LinkedHashSet<>();
            for (var candidate : instances) {
                if (!candidate.isEnabled() || !candidate.isHealthy() || !candidate.isEphemeral()) continue;
                try {
                    var target = IpEndpoint.ofLiteral(candidate.getIp(), candidate.getPort());
                    var address = target.address();
                    if (!address.isAnyLocalAddress() && !address.isMulticastAddress()
                            && !address.getHostAddress().equals("255.255.255.255")) {
                        targets.add(target);
                    }
                } catch (IllegalArgumentException | NullPointerException invalid) {
                    // 注册数据中的非法地址不能进入 TCP 连接。
                }
            }
            return targets.stream().sorted(Comparator.comparing((IpEndpoint t) -> t.address().getHostAddress())
                    .thenComparingInt(IpEndpoint::port)).toList();
        }, deadline, FailureStage.DISCOVERY, RpcErrorCode.DISCOVERY);
    }

    private NamingService naming() throws NacosException {
        if (naming == null) {
            naming = NacosFactory.createNamingService(properties);
            sdkOwned = true;
        }
        return naming;
    }

    private <T> T perform(Callable<T> action, Deadline deadline, FailureStage stage, RpcErrorCode error) {
        Future<T> result;
        synchronized (this) {
            checkProgress(deadline, stage);
            if (worker.getQueue().size() >= MAX_QUEUED) throw failure(error, stage);
            result = worker.submit(() -> {
                checkProgress(deadline, stage);
                return action.call();
            });
        }
        try {
            T value = result.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            checkProgress(deadline, stage);
            return value;
        } catch (TimeoutException expired) {
            result.cancel(false);
            throw failure(RpcErrorCode.TIMEOUT, stage);
        } catch (InterruptedException interrupted) {
            result.cancel(false);
            Thread.currentThread().interrupt();
            throw failure(RpcErrorCode.INTERRUPTED, stage);
        } catch (CancellationException closed) {
            throw failure(RpcErrorCode.CLOSING, stage);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RpcException rpc) throw rpc;
            if (deadline.expired()) throw failure(RpcErrorCode.TIMEOUT, stage);
            throw failure(error, stage);
        }
    }

    private void checkProgress(Deadline deadline, FailureStage stage) {
        if (stopping) throw failure(RpcErrorCode.CLOSING, stage);
        if (deadline.expired()) throw failure(RpcErrorCode.TIMEOUT, stage);
    }

    @Override
    public CleanupReport shutdown(Deadline deadline) {
        synchronized (this) {
            if (!stopping) {
                stopping = true;
                var discarded = new ArrayList<Runnable>();
                worker.getQueue().drainTo(discarded);
                for (var task : discarded) ((Future<?>) task).cancel(false);
                worker.execute(this::release);
                worker.shutdown();
            }
        }
        try {
            worker.awaitTermination(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return new CleanupReport(worker.isTerminated() && !sdkOwned ? 0 : 1, attempted.size());
    }

    private void release() {
        if (naming == null) return;
        for (var name : attempted) {
            try {
                naming.deregisterInstance(name, GROUP, instance);
                attempted.remove(name);
            } catch (NacosException | RuntimeException uncertain) {
                // 保留未确认的责任，SDK 释放仍继续。
            }
        }
        try {
            naming.shutDown();
            sdkOwned = false;
        } catch (NacosException | RuntimeException uncertain) {
            // 关闭报告保留 SDK 本地责任。
        }
    }

    private static RpcException failure(RpcErrorCode code, FailureStage stage) {
        var failure = Failure.local(code, stage);
        return stage == FailureStage.DISCOVERY
                ? new RpcException(failure, ExecutionSummary.empty()) : new RpcException(failure);
    }
}
