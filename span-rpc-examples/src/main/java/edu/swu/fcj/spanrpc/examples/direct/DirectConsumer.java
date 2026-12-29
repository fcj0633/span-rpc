package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.codec.CodecAssembly;
import edu.swu.fcj.spanrpc.config.SerializationConfig;
import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.RemoteErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.protocol.WireProtocol;
import edu.swu.fcj.spanrpc.time.Deadline;
import edu.swu.fcj.spanrpc.time.NanoClock;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.concurrent.TimeoutException;

/** 示例命令只选择本地已知声明。保留原来的端口、被除数、除数用法。 */
public final class DirectConsumer {
    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? DirectPeer.DEFAULT_PORT : Integer.parseInt(args[0]);
        try {
            if (args.length > 1 && args[1].equals("greet")) {
                String name = args.length > 2 ? args[2] : "SpanRPC";
                System.out.println(greet(port, name));
            } else if (args.length > 1 && args[1].equals("add")) {
                int left = args.length < 3 ? 84 : Integer.parseInt(args[2]);
                int right = args.length < 4 ? 2 : Integer.parseInt(args[3]);
                System.out.println(left + " + " + right + " = " + add(port, left, right));
            } else {
                int dividend = args.length < 2 ? 84 : Integer.parseInt(args[1]);
                int divisor = args.length < 3 ? 2 : Integer.parseInt(args[2]);
                System.out.println(dividend + " / " + divisor + " = " + divide(port, dividend, divisor));
            }
        } catch (RpcException error) {
            System.err.println("RPC failed: " + error.code());
            System.exit(1);
        }
    }

    static int divide(int port, int dividend, int divisor) throws Exception {
        return (int) call(port, Calculator.class, Calculator.class.getMethod("divide", int.class, int.class),
                dividend, divisor);
    }

    static int add(int port, int left, int right) throws Exception {
        return (int) call(port, Calculator.class, Calculator.class.getMethod("add", int.class, int.class), left, right);
    }

    static String greet(int port, String name) throws Exception {
        return (String) call(port, GreetingService.class, GreetingService.class.getMethod("greet", String.class), name);
    }

    static Object call(int port, Class<?> serviceInterface, Method declaration, Object... arguments) throws Exception {
        var catalog = MethodCatalog.inspect(serviceInterface);
        var method = catalog.resolveLocal(declaration).orElseThrow();
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults());
             var peer = new DirectPeer(false, codec)) {
            var service = peer.protocol.prepare(catalog);
            var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
            var channel = peer.connect(port, deadline);
            var request = peer.protocol.writeArguments(service, method, DirectPeer.REQUEST_ID,
                    arguments, peer.capacity, deadline::expired);
            peer.send(channel, request, deadline);

            var response = peer.receive(deadline);
            try (var frame = response.frame()) {
                if (response.channel() != channel) throw new IOException("Unexpected response channel");
                byte[] bytes = frame.borrowBytes();
                if (frame.header().status() == WireProtocol.ERROR) {
                    var error = peer.protocol.readError(bytes, 0, bytes.length, deadline::expired);
                    var mapped = RemoteErrorCode.map(error);
                    if (deadline.expired()) throw new TimeoutException("Late error response");
                    throw new RpcException(mapped.failure(), ExecutionSummary.empty().append(mapped.evidence()));
                }
                Object result;
                if (method.canonicalView().descriptor().returnType() == void.class) {
                    peer.protocol.readVoid(service, method, bytes, 0, bytes.length);
                    result = null;
                } else {
                    result = peer.protocol.readValue(service, method, bytes, 0, bytes.length, deadline::expired);
                }
                if (deadline.expired()) throw new TimeoutException("Late response");
                return result;
            }
        }
    }
}
