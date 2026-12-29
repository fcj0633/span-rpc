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
import java.util.concurrent.TimeoutException;

/** 固定地址直连的一次同步调用。命令行参数依次为端口、被除数、除数。 */
public final class DirectConsumer {
    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? DirectPeer.DEFAULT_PORT : Integer.parseInt(args[0]);
        int dividend = args.length < 2 ? 84 : Integer.parseInt(args[1]);
        int divisor = args.length < 3 ? 2 : Integer.parseInt(args[2]);
        try {
            System.out.println(dividend + " / " + divisor + " = " + divide(port, dividend, divisor));
        } catch (RpcException error) {
            System.err.println("RPC failed: " + error.code());
            System.exit(1);
        }
    }

    static int divide(int port, int dividend, int divisor) throws Exception {
        var catalog = MethodCatalog.inspect(Calculator.class);
        try (var codec = CodecAssembly.openDefault(SerializationConfig.defaults());
             var peer = new DirectPeer(false, catalog, codec)) {
            var deadline = Deadline.afterMillis(NanoClock.SYSTEM, 5000);
            var channel = peer.connect(port, deadline);
            var request = peer.protocol.writeArguments(peer.service, peer.divide, DirectPeer.REQUEST_ID,
                    new Object[]{dividend, divisor}, peer.capacity, deadline::expired);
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
                int result = (int) peer.protocol.readValue(peer.service, peer.divide, bytes, 0, bytes.length,
                        deadline::expired);
                if (deadline.expired()) throw new TimeoutException("Late response");
                return result;
            }
        }
    }
}
