package edu.swu.fcj.spanrpc.examples.nacos;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.naming.NamingService;
import edu.swu.fcj.spanrpc.client.DirectClient;
import edu.swu.fcj.spanrpc.config.ClientConfig;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.RegistryEndpoint;
import edu.swu.fcj.spanrpc.config.RegistryMode;
import edu.swu.fcj.spanrpc.config.RegistrySettings;
import edu.swu.fcj.spanrpc.config.ServerConfig;
import edu.swu.fcj.spanrpc.error.FailureStage;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.examples.direct.GreetingService;
import edu.swu.fcj.spanrpc.model.ServiceIdentity;
import edu.swu.fcj.spanrpc.registry.nacos.NacosRegistry;
import edu.swu.fcj.spanrpc.server.DirectServer;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;

import java.util.List;
import java.util.Properties;

/** 在独立的本机 Nacos 上检查注册、真实 TCP 调用和注销。 */
public final class NacosSmoke {
    private NacosSmoke() {}

    public static void main(String[] args) throws Exception {
        int registryPort = args.length > 0 ? Integer.parseInt(args[0]) : 8848;
        int rpcPort = args.length > 1 ? Integer.parseInt(args[1]) : 19090;
        String host = "127.0.0.1";
        var settings = new RegistrySettings(List.of(new RegistryEndpoint(host, registryPort)));
        var endpoint = IpEndpoint.ofLiteral(host, rpcPort);
        var serverConfig = ServerConfig.create(RegistryMode.NACOS, settings, endpoint, endpoint, null);
        var clientConfig = ClientConfig.create(RegistryMode.NACOS, settings, null, null, null);
        String username = System.getenv("SPAN_RPC_NACOS_USERNAME");
        String password = System.getenv("SPAN_RPC_NACOS_PASSWORD");
        var observed = new Properties();
        observed.setProperty(PropertyKeyConst.SERVER_ADDR, host + ":" + registryPort);
        if (username != null && password != null) {
            observed.setProperty(PropertyKeyConst.USERNAME, username);
            observed.setProperty(PropertyKeyConst.PASSWORD, password);
        }

        var observer = NacosFactory.createNamingService(observed);
        try (var server = new DirectServer(serverConfig, NacosRegistry.registrar(settings, username, password),
                    serverConfig.prepareExposure(GreetingService.class, (GreetingService) name -> "Hello, " + name + "!"));
             var client = new DirectClient(clientConfig, NacosRegistry.discovery(settings, username, password))) {
            String serviceName = NacosRegistry.serviceName(ServiceIdentity.of(GreetingService.class));
            awaitRegistration(observer, serviceName, endpoint, false);
            var greeting = client.refer(GreetingService.class);
            client.start();
            expectNoInstance(greeting);
            System.out.println("NO_AVAILABLE_INSTANCE before provider startup");

            server.start();
            awaitRegistration(observer, serviceName, endpoint, true);
            System.out.println("REGISTERED " + serviceName + " " + host + ":" + rpcPort);
            String response = greeting.greet("Nacos");
            if (!"Hello, Nacos!".equals(response)) throw new IllegalStateException("Unexpected RPC response");
            System.out.println("RPC " + response);
            if (username != null && password != null) verifyDeniedDiscovery(clientConfig, password);

            if (!server.shutdown().complete()) throw new IllegalStateException("Provider cleanup incomplete");
            awaitRegistration(observer, serviceName, endpoint, false);
            expectNoInstance(greeting);
            System.out.println("DEREGISTERED " + serviceName);
            if (!client.shutdown().complete()) throw new IllegalStateException("Consumer cleanup incomplete");
        } finally {
            observer.shutDown();
        }
    }

    private static void verifyDeniedDiscovery(ClientConfig config, String password) {
        try (var client = new DirectClient(config,
                NacosRegistry.discovery(config.registry(), "spanrpc-demo-unknown-user", password))) {
            client.start();
            try {
                client.refer(GreetingService.class).greet("denied");
            } catch (RpcException failure) {
                if (failure.code() != RpcErrorCode.DISCOVERY || failure.stage() != FailureStage.DISCOVERY
                        || failure.executionSummary().orElseThrow().attempts() != 0) throw failure;
                System.out.println("DISCOVERY authentication refused");
                return;
            }
            throw new IllegalStateException("Expected Nacos authentication to refuse discovery");
        }
    }

    private static void expectNoInstance(GreetingService greeting) {
        try {
            greeting.greet("unavailable");
        } catch (RpcException failure) {
            if (failure.code() == RpcErrorCode.NO_AVAILABLE_INSTANCE && failure.stage() == FailureStage.DISCOVERY
                    && failure.executionSummary().orElseThrow().attempts() == 0) return;
            throw failure;
        }
        throw new IllegalStateException("Expected an empty discovery result");
    }

    private static void awaitRegistration(NamingService observer, String serviceName,
                                          IpEndpoint endpoint, boolean expected) throws Exception {
        var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
        do {
            var instances = observer.getAllInstances(serviceName, NacosRegistry.GROUP, false);
            boolean registered = instances.stream().anyMatch(instance -> instance.getPort() == endpoint.port()
                    && instance.getIp().equals(endpoint.address().getHostAddress()));
            if (registered == expected) return;
            Thread.sleep(50);
        } while (!deadline.expired());
        throw new IllegalStateException("Unexpected Nacos registration state");
    }
}
