package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import edu.swu.fcj.spanrpc.server.ServiceDispatcher;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;

import java.util.concurrent.TimeUnit;

/** 启动多个本地服务，处理一次请求后退出。 */
public final class DirectProvider {
    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? DirectPeer.DEFAULT_PORT : Integer.parseInt(args[0]);
        GreetingService greeting = name -> "Hello, " + name + "!";
        serve(port, ServiceDefinition.prepare(Calculator.class, new CalculatorImpl()),
                ServiceDefinition.prepare(GreetingService.class, greeting));
    }

    static void serve(int port, ServiceDefinition... definitions) throws Exception {
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults());
             var peer = new DirectPeer(codec)) {
            var dispatcher = new ServiceDispatcher(peer.protocol, definitions);
            int boundPort = peer.listen(port);
            System.out.println("READY 127.0.0.1:" + boundPort);
            var request = peer.receive(Deadline.afterMillis(NanoClock.SYSTEM, 60_000));
            var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
            try (var frame = request.frame()) {
                var response = dispatcher.dispatch(frame, peer.capacity, deadline);
                peer.send(request.channel(), response, deadline);
            }
            // 等消费者收到结果并断开，再停止端点。队列接管本身不能证明已送达。
            request.channel().closeFuture().get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        }
    }
}
