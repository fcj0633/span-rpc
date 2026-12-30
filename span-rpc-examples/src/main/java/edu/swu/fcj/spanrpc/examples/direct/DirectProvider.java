package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.config.LifecycleConfig;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.config.TransportConfig;
import edu.swu.fcj.spanrpc.server.DirectServer;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeoutException;

/** 示例在指定数量的响应提交并且客户端断开后退出。 */
public final class DirectProvider {
    static final int DEFAULT_PORT = 19090;
    static final TransportConfig TRANSPORT = new TransportConfig(16 * 1024, 5000);

    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? DEFAULT_PORT : Integer.parseInt(args[0]);
        int requests = args.length < 2 ? 1 : Integer.parseInt(args[1]);
        GreetingService greeting = name -> "Hello, " + name + "!";
        serve(port, requests, ServiceDefinition.prepare(Calculator.class, new CalculatorImpl()),
                ServiceDefinition.prepare(GreetingService.class, greeting));
    }

    static void serve(int port, ServiceDefinition... definitions) throws Exception {
        serve(port, 1, definitions);
    }

    static void serve(int port, int requests, ServiceDefinition... definitions) throws Exception {
        if (requests < 1) throw new IllegalArgumentException("Request count must be positive");
        try (var server = new DirectServer(new InetSocketAddress("127.0.0.1", port), TRANSPORT,
                SerializationConfig.defaults(), LifecycleConfig.defaults(), definitions)) {
            var bound = server.start();
            System.out.println("READY 127.0.0.1:" + bound.getPort());
            var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 65_000);
            // 正常示例由客户端接收完响应后断开，安全关闭无需主动排空。
            for (;;) {
                var snapshot = server.snapshot();
                if (snapshot.connectionsUsed() > 1) throw new IllegalStateException("Expected one demo connection");
                if (snapshot.responsesSubmitted() >= requests && !snapshot.connectionOpen()) break;
                if (deadline.expired()) throw new TimeoutException("Timed out waiting for the demo client");
                Thread.sleep(10);
            }
            if (!server.shutdown().complete()) throw new IllegalStateException("Provider cleanup incomplete");
        }
    }
}
