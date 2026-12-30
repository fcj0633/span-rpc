package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import edu.swu.fcj.spanrpc.server.ServiceDispatcher;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import io.netty.channel.Channel;

import java.io.IOException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 启动多个本地服务，在一条连接上处理指定数量的请求。 */
public final class DirectProvider {
    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? DirectPeer.DEFAULT_PORT : Integer.parseInt(args[0]);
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
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults());
             var peer = new DirectPeer(codec);
             var workers = Executors.newFixedThreadPool(DirectPeer.WORKERS)) {
            var dispatcher = new ServiceDispatcher(peer.protocol, definitions);
            var completed = new ExecutorCompletionService<Void>(workers);
            int boundPort = peer.listen(port);
            System.out.println("READY 127.0.0.1:" + boundPort);
            Channel connection = null;
            int active = 0;
            for (int i = 0; i < requests; i++) {
                if (active == DirectPeer.WORKERS) {
                    awaitCompletion(completed);
                    active--;
                }
                var request = peer.receive(Deadline.afterMillis(NanoClock.SYSTEM, i == 0 ? 60_000 : 5000));
                var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
                try {
                    if (connection == null) {
                        connection = request.channel();
                        peer.attach(connection, deadline);
                    }
                    if (request.channel() != connection) throw new IOException("Expected the same connection");
                    completed.submit(() -> {
                        OutboundFrame response;
                        try (var frame = request.frame()) {
                            response = dispatcher.dispatch(frame, peer.capacity, deadline);
                        }
                        peer.send(response, deadline);
                        return null;
                    });
                    active++;
                } catch (Exception | Error failure) {
                    request.frame().close();
                    throw failure;
                }
            }
            for (int i = 0; i < active; i++) awaitCompletion(completed);
            // 等消费者收到结果并断开，再停止端点。队列接管本身不能证明已送达。
            connection.closeFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static void awaitCompletion(ExecutorCompletionService<Void> completed) throws Exception {
        var finished = completed.poll(5, TimeUnit.SECONDS);
        if (finished == null) throw new TimeoutException("Timed out waiting for a response to be sent");
        finished.get();
    }
}
