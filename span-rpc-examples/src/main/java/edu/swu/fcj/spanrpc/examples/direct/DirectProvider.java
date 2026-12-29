package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.codec.CodecFailure;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.error.ExecutionEvidence;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.protocol.OutboundFrame;
import edu.swu.fcj.spanrpc.protocol.ProtocolAssembly;
import edu.swu.fcj.spanrpc.protocol.ProtocolException;
import edu.swu.fcj.spanrpc.server.ServiceDefinition;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;
import edu.swu.fcj.spanrpc.transport.FrameLease;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 启动本机计算器，处理一次请求后退出。 */
public final class DirectProvider {
    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? DirectPeer.DEFAULT_PORT : Integer.parseInt(args[0]);
        Calculator calculator = (dividend, divisor) -> dividend / divisor;
        var definition = ServiceDefinition.prepare(Calculator.class, calculator);
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults());
             var peer = new DirectPeer(true, definition.catalog(), codec)) {
            int boundPort = peer.listen(port);
            System.out.println("READY 127.0.0.1:" + boundPort);
            var request = peer.receive(Deadline.afterMillis(NanoClock.SYSTEM, 60_000));
            var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
            try (var frame = request.frame()) {
                var response = dispatch(peer, calculator, frame, deadline);
                peer.send(request.channel(), response, deadline);
            }
            // 等消费者收到结果并断开，再停止端点。队列接管本身不能证明已送达。
            request.channel().closeFuture().get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        }
    }

    private static OutboundFrame dispatch(DirectPeer peer, Calculator calculator, FrameLease frame, Deadline deadline)
            throws CodecFailure, TimeoutException {
        long id = frame.header().requestId();
        ProtocolAssembly.DecodedRequest request;
        try {
            byte[] bytes = frame.borrowBytes();
            request = peer.protocol.readArguments(peer.service, bytes, 0, bytes.length, deadline::expired);
        } catch (ProtocolException invalid) {
            var code = switch (invalid.reason()) {
                case SERVICE_NOT_FOUND -> RemoteErrorCode.SERVICE_NOT_FOUND;
                case METHOD_NOT_FOUND, METHOD_UNSUPPORTED -> RemoteErrorCode.METHOD_NOT_FOUND;
                default -> RemoteErrorCode.REQUEST_PROTOCOL;
            };
            return peer.protocol.writeError(id, code, ExecutionEvidence.NOT_EXECUTED, peer.capacity, deadline::expired);
        } catch (CodecFailure invalid) {
            return peer.protocol.writeError(id, RemoteErrorCode.REQUEST_CONVERSION, ExecutionEvidence.NOT_EXECUTED,
                    peer.capacity, deadline::expired);
        }

        // 示例只为这一个已核对的接口方法显式分派，不根据网络输入加载类或查找实现类方法。
        if (request.method() != peer.divide) {
            return peer.protocol.writeError(id, RemoteErrorCode.METHOD_NOT_FOUND, ExecutionEvidence.NOT_EXECUTED,
                    peer.capacity, deadline::expired);
        }
        int dividend = (int) request.arguments()[0];
        int divisor = (int) request.arguments()[1];
        if (deadline.expired()) throw new TimeoutException("Request expired before dispatch");
        int result;
        try {
            result = calculator.divide(dividend, divisor);
        } catch (ArithmeticException failure) {
            return peer.protocol.writeError(id, RemoteErrorCode.BUSINESS, ExecutionEvidence.ENTERED,
                    peer.capacity, deadline::expired);
        }
        return peer.protocol.writeValue(peer.service, request.method(), id, result, peer.capacity, deadline::expired);
    }
}
