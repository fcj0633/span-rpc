package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.client.DirectClient;
import edu.swu.fcj.spanrpc.config.CallOverrides;
import edu.swu.fcj.spanrpc.config.ClientConfig;
import edu.swu.fcj.spanrpc.config.IpEndpoint;
import edu.swu.fcj.spanrpc.config.RegistryMode;
import edu.swu.fcj.spanrpc.error.RpcException;

/** 通过类型化的服务接口执行示例调用。 */
public final class DirectConsumer {
    public static void main(String[] args) {
        int port = args.length == 0 ? DirectProvider.DEFAULT_PORT : Integer.parseInt(args[0]);
        var endpoint = IpEndpoint.ofLiteral("127.0.0.1", port);
        try (var client = openClient()) {
            if (args.length > 1 && args[1].equals("sequence")) {
                Calculator calculator = client.refer(Calculator.class, endpoint);
                GreetingService greeting = client.refer(GreetingService.class, endpoint);
                System.out.println("84 / 2 = " + calculator.divide(84, 2));
                System.out.println("7 + 12 = " + calculator.add(7, 12));
                System.out.println(greeting.greet("SpanRPC"));
            } else if (args.length > 1 && args[1].equals("greet")) {
                String name = args.length > 2 ? args[2] : "SpanRPC";
                GreetingService service = client.refer(GreetingService.class, endpoint);
                System.out.println(service.greet(name));
            } else {
                Calculator calculator = client.refer(Calculator.class, endpoint);
                if (args.length > 1 && args[1].equals("add")) {
                    int left = args.length < 3 ? 84 : Integer.parseInt(args[2]);
                    int right = args.length < 4 ? 2 : Integer.parseInt(args[3]);
                    System.out.println(left + " + " + right + " = " + calculator.add(left, right));
                } else {
                    int dividend = args.length < 2 ? 84 : Integer.parseInt(args[1]);
                    int divisor = args.length < 3 ? 2 : Integer.parseInt(args[2]);
                    System.out.println(dividend + " / " + divisor + " = " + calculator.divide(dividend, divisor));
                }
            }
        } catch (RpcException error) {
            System.err.println("RPC failed: " + error.code());
            System.exit(1);
        }
    }

    static DirectClient openClient() {
        var client = new DirectClient(ClientConfig.create(RegistryMode.DIRECT, null, null,
                new CallOverrides(5000, null), null, null, DirectProvider.TRANSPORT));
        client.start();
        return client;
    }
}
