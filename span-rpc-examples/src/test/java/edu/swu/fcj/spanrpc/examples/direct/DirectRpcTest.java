package edu.swu.fcj.spanrpc.examples.direct;

import edu.swu.fcj.spanrpc.error.ExecutionSummary;
import edu.swu.fcj.spanrpc.error.FailureOrigin;
import edu.swu.fcj.spanrpc.error.RpcErrorCode;
import edu.swu.fcj.spanrpc.error.RpcException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.*;

class DirectRpcTest {
    @Test
    void returnsAValueFromAnotherJvm() throws Exception {
        withProvider(port -> assertEquals(-7, assertDoesNotThrow(() -> DirectConsumer.divide(port, -51, 7))));
    }

    @Test
    void invokesAnotherMethodOnTheSameInterface() throws Exception {
        withProvider(port -> assertEquals(19, assertDoesNotThrow(() -> DirectConsumer.add(port, 7, 12))));
    }

    @Test
    void routesAStringCallToAnotherInterface() throws Exception {
        withProvider(port -> assertEquals("Hello, 小明!", assertDoesNotThrow(() -> DirectConsumer.greet(port, "小明"))));
    }

    @Test
    void reportsRemoteBusinessFailureWithoutSendingTheArithmeticException() throws Exception {
        withProvider(port -> {
            var error = assertThrows(RpcException.class, () -> DirectConsumer.divide(port, 84, 0));
            assertEquals(RpcErrorCode.REMOTE_BUSINESS, error.code());
            assertEquals(FailureOrigin.REMOTE, error.origin());
            assertEquals(new ExecutionSummary(1, true, false), error.executionSummary().orElseThrow());
            assertNull(error.getCause());
            assertEquals(0, error.getSuppressed().length);
        });
    }

    private static void withProvider(IntConsumer call) throws Exception {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String socketDir = System.getProperty("jdk.net.unixdomain.tmpdir");
        if (socketDir != null) command.add("-Djdk.net.unixdomain.tmpdir=" + socketDir);
        command.addAll(List.of("-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                DirectProvider.class.getName(), "0"));
        Process provider = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            // 由系统分配端口，等待真实 bind 成功再连接，不靠提前抢占空闲端口或固定延时。
            String prefix = "READY 127.0.0.1:";
            String address = CompletableFuture.supplyAsync(() -> provider.inputReader().lines()
                    .filter(line -> line.startsWith(prefix)).findFirst().orElseThrow())
                    .get(10, TimeUnit.SECONDS);
            call.accept(Integer.parseInt(address.substring(prefix.length())));
            assertTrue(provider.waitFor(10, TimeUnit.SECONDS), "Provider did not stop");
            assertEquals(0, provider.exitValue());
        } finally {
            if (provider.isAlive()) provider.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }
}
