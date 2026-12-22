package edu.swu.fcj.spanrpc.error;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static edu.swu.fcj.spanrpc.error.ExecutionEvidence.*;
import static edu.swu.fcj.spanrpc.error.FailureOrigin.*;
import static edu.swu.fcj.spanrpc.error.FailureStage.*;
import static org.junit.jupiter.api.Assertions.*;

class ErrorModelTest {
    private static final String SECRET = "SIMULATED_SECRET";

    private record LocalCase(RpcErrorCode code, FailureStage stage, String description) {}
    private record RemoteCase(String id, RpcErrorCode code, FailureStage stage,
                              ExecutionEvidence evidence, String description) {}

    private static final List<LocalCase> LOCAL_CASES = List.of(
            new LocalCase(RpcErrorCode.CONFIGURATION, CONFIGURATION, "Invalid configuration"),
            new LocalCase(RpcErrorCode.NOT_READY, LIFECYCLE, "RPC instance not ready"),
            new LocalCase(RpcErrorCode.CLOSING, LIFECYCLE, "RPC instance closing or closed"),
            new LocalCase(RpcErrorCode.REGISTRATION, REGISTRATION, "Registration failed"),
            new LocalCase(RpcErrorCode.DISCOVERY, DISCOVERY, "Service discovery unavailable"),
            new LocalCase(RpcErrorCode.NO_AVAILABLE_INSTANCE, DISCOVERY, "No available instance"),
            new LocalCase(RpcErrorCode.LOAD_BALANCE, SELECTION, "Selection policy failed"),
            new LocalCase(RpcErrorCode.CONNECTION, CONNECT, "Connection failed"),
            new LocalCase(RpcErrorCode.SEND, SEND, "Request send failed"),
            new LocalCase(RpcErrorCode.COMMUNICATION, SEND, "Communication failed"),
            new LocalCase(RpcErrorCode.TIMEOUT, CALL_CONTROL, "RPC deadline exceeded"),
            new LocalCase(RpcErrorCode.INTERRUPTED, CALL_CONTROL, "RPC wait interrupted"),
            new LocalCase(RpcErrorCode.PROTOCOL, RESPONSE_DECODE, "Invalid RPC protocol"),
            new LocalCase(RpcErrorCode.CONVERSION, REQUEST_ENCODE, "RPC value conversion failed"),
            new LocalCase(RpcErrorCode.SERVICE_NOT_FOUND, REQUEST_ROUTE, "Service not found"),
            new LocalCase(RpcErrorCode.METHOD_NOT_FOUND, REQUEST_ROUTE, "Method not found"),
            new LocalCase(RpcErrorCode.PARAMETER, REQUEST_DECODE, "Invalid RPC arguments"),
            new LocalCase(RpcErrorCode.REMOTE_BUSINESS, BUSINESS, "Remote business failed"),
            new LocalCase(RpcErrorCode.CLIENT_RESOURCE, CLIENT_ADMISSION, "Client capacity unavailable"),
            new LocalCase(RpcErrorCode.SERVER_BUSY, SERVER_ADMISSION, "Server capacity unavailable"),
            new LocalCase(RpcErrorCode.RESPONSE_FAILURE, RESPONSE_ENCODE, "Remote response failed"),
            new LocalCase(RpcErrorCode.INTERNAL, REQUEST_ROUTE, "Internal RPC failure"));

    private static final List<RemoteCase> REMOTE_CASES = List.of(
            new RemoteCase("REQUEST_PROTOCOL", RpcErrorCode.PROTOCOL, REQUEST_ROUTE, NOT_EXECUTED, "Invalid request protocol"),
            new RemoteCase("SERVICE_NOT_FOUND", RpcErrorCode.SERVICE_NOT_FOUND, REQUEST_ROUTE, NOT_EXECUTED, "Service not found"),
            new RemoteCase("METHOD_NOT_FOUND", RpcErrorCode.METHOD_NOT_FOUND, REQUEST_ROUTE, NOT_EXECUTED, "Method not found"),
            new RemoteCase("REQUEST_PARAMETER", RpcErrorCode.PARAMETER, REQUEST_DECODE, NOT_EXECUTED, "Invalid RPC arguments"),
            new RemoteCase("REQUEST_CONVERSION", RpcErrorCode.CONVERSION, REQUEST_DECODE, NOT_EXECUTED, "Request conversion failed"),
            new RemoteCase("SERVER_NOT_READY", RpcErrorCode.NOT_READY, SERVER_ADMISSION, NOT_EXECUTED, "Server not ready"),
            new RemoteCase("SERVER_CLOSING", RpcErrorCode.CLOSING, SERVER_ADMISSION, NOT_EXECUTED, "Server closing"),
            new RemoteCase("SERVER_BUSY", RpcErrorCode.SERVER_BUSY, SERVER_ADMISSION, NOT_EXECUTED, "Server capacity unavailable"),
            new RemoteCase("BUSINESS", RpcErrorCode.REMOTE_BUSINESS, BUSINESS, ENTERED, "Remote business failed"),
            new RemoteCase("RESPONSE_FAILURE", RpcErrorCode.RESPONSE_FAILURE, REMOTE_RESPONSE, ENTERED, "Remote response failed"),
            new RemoteCase("REMOTE_INTERNAL", RpcErrorCode.INTERNAL, REMOTE_RESPONSE, UNKNOWN, "Internal remote failure"));

    @Test
    void allLocalCodesHaveStableDescriptionsAndIndependentStage() {
        var covered = EnumSet.noneOf(RpcErrorCode.class);
        for (LocalCase expected : LOCAL_CASES) {
            var failure = Failure.local(expected.code(), expected.stage());
            var exception = new RpcException(failure);
            assertEquals(expected.code(), exception.code());
            assertEquals(expected.stage(), exception.stage());
            assertEquals(LOCAL, exception.origin());
            assertEquals(expected.description(), exception.getMessage());
            assertTrue(exception.remoteCategoryId().isEmpty());
            assertTrue(exception.executionSummary().isEmpty());
            assertTrue(covered.add(expected.code()));
        }
        var unknown = RemoteErrorCode.map(new ErrorBody("FUTURE", ""));
        assertEquals("Remote RPC failed", unknown.failure().code().description());
        covered.add(unknown.failure().code());
        assertEquals(EnumSet.allOf(RpcErrorCode.class), covered);
    }

    @Test
    void failureRejectsInvalidOriginCategoryAndKnownSemanticContradictions() {
        assertThrows(NullPointerException.class, () -> Failure.local(null, CALL_CONTROL));
        assertThrows(NullPointerException.class, () -> Failure.local(RpcErrorCode.TIMEOUT, null));
        assertThrows(NullPointerException.class, () -> new Failure(RpcErrorCode.TIMEOUT, CALL_CONTROL, null, null));
        assertThrows(IllegalArgumentException.class, () -> new Failure(RpcErrorCode.TIMEOUT, CALL_CONTROL, LOCAL, "TIMEOUT"));
        assertThrows(IllegalArgumentException.class, () -> Failure.local(RpcErrorCode.TIMEOUT, CONNECT));
        assertThrows(IllegalArgumentException.class, () -> Failure.local(RpcErrorCode.CONNECTION, CALL_CONTROL));
        assertThrows(IllegalArgumentException.class, () -> Failure.local(RpcErrorCode.REMOTE_FAILURE, REMOTE_RESPONSE));
        assertThrows(IllegalArgumentException.class, () -> Failure.local(RpcErrorCode.RESPONSE_FAILURE, REQUEST_DECODE));
        assertThrows(IllegalArgumentException.class, () -> Failure.local(RpcErrorCode.SERVER_BUSY, RESPONSE_ENCODE));
        assertThrows(NullPointerException.class, () -> new Failure(RpcErrorCode.REMOTE_FAILURE, REMOTE_RESPONSE, REMOTE, null));
        assertThrows(IllegalArgumentException.class, () -> new Failure(RpcErrorCode.REMOTE_FAILURE, REMOTE_RESPONSE, REMOTE, "bad\ncode"));
        assertThrows(IllegalArgumentException.class, () -> new Failure(RpcErrorCode.REMOTE_BUSINESS, BUSINESS, REMOTE, "SERVER_BUSY"));
        assertThrows(IllegalArgumentException.class, () -> new Failure(RpcErrorCode.SERVER_BUSY, BUSINESS, REMOTE, "SERVER_BUSY"));
        assertThrows(IllegalArgumentException.class, () -> new Failure(RpcErrorCode.SERVER_BUSY, SERVER_ADMISSION, REMOTE, "FUTURE"));
    }

    @Test
    void fixedRemoteTableMapsEveryCodeAndOnlyAcceptsMatchingOutboundEvidence() {
        assertEquals(11, RemoteErrorCode.values().length);
        for (RemoteCase expected : REMOTE_CASES) {
            var remote = RemoteErrorCode.valueOf(expected.id());
            assertEquals(expected.id(), remote.categoryId());
            assertEquals(expected.code(), remote.code());
            assertEquals(expected.stage(), remote.stage());
            assertEquals(expected.evidence(), remote.evidence());
            assertEquals(new ErrorBody(expected.id(), expected.description()), remote.createBody(expected.evidence()));
            for (ExecutionEvidence wrong : ExecutionEvidence.values()) {
                if (wrong != expected.evidence()) {
                    assertThrows(IllegalArgumentException.class, () -> remote.createBody(wrong));
                }
            }
            assertThrows(NullPointerException.class, () -> remote.createBody(null));
            var mapped = RemoteErrorCode.map(new ErrorBody(expected.id(), SECRET + "\nSERVER_BUSY"));
            assertEquals(new Failure(expected.code(), expected.stage(), REMOTE, expected.id()), mapped.failure());
            assertEquals(expected.evidence(), mapped.evidence());
            assertFalse(mapped.failure().toString().contains(SECRET));
            var exception = new RpcException(mapped.failure(), ExecutionSummary.empty().append(mapped.evidence()));
            assertEquals(expected.code().description() + " [" + expected.id() + "]", exception.getMessage());
        }
    }

    @Test
    void unknownCodesRemainBoundedAndCannotImpersonateLocalErrors() {
        for (String id : List.of("TIMEOUT", "server_busy", "Future_42", "A".repeat(64))) {
            var mapped = RemoteErrorCode.map(new ErrorBody(id, "Server capacity unavailable"));
            assertEquals(RpcErrorCode.REMOTE_FAILURE, mapped.failure().code());
            assertEquals(REMOTE_RESPONSE, mapped.failure().stage());
            assertEquals(REMOTE, mapped.failure().origin());
            assertEquals(id, mapped.failure().remoteCategoryId());
            assertEquals(UNKNOWN, mapped.evidence());
        }
        assertThrows(NullPointerException.class, () -> RemoteErrorCode.map(null));
    }

    @Test
    void errorBodyEnforcesAsciiCategoryUtf16DescriptionAndSafeToString() {
        assertEquals("a", new ErrorBody("a", "").categoryId());
        assertEquals(256, new ErrorBody("aB0_", "中".repeat(256)).description().length());
        assertEquals(256, new ErrorBody("A".repeat(64), "😀".repeat(128)).description().length());
        var body = new ErrorBody("A", SECRET + "\n\r\u0000\ud800");
        assertEquals("ErrorBody[categoryId=A]", body.toString());
        assertThrows(NullPointerException.class, () -> new ErrorBody(null, ""));
        assertThrows(NullPointerException.class, () -> new ErrorBody("A", null));
        for (String invalid : List.of("", "a".repeat(65), "A-B", "a.b", "a b", "a\n", "Ａ", "中", "\ud800", "\u0000")) {
            var exception = assertThrows(IllegalArgumentException.class, () -> new ErrorBody(invalid, SECRET));
            assertFalse(exception.getMessage().contains(SECRET));
        }
        assertThrows(IllegalArgumentException.class, () -> new ErrorBody("A", "中".repeat(257)));
        assertThrows(IllegalArgumentException.class, () -> new ErrorBody("A", "😀".repeat(129)));
    }

    @Test
    void concurrentMappingHasNoSharedMutableCallState() throws Exception {
        try (var executor = Executors.newFixedThreadPool(4)) {
            Callable<Void> worker = () -> {
                for (int i = 0; i < 100; i++) {
                    for (RemoteCase expected : REMOTE_CASES) {
                        var mapped = RemoteErrorCode.map(new ErrorBody(expected.id(), SECRET));
                        var summary = ExecutionSummary.empty().append(mapped.evidence());
                        var exception = new RpcException(mapped.failure(), summary);
                        assertEquals(expected.code(), exception.code());
                        assertEquals(expected.evidence(), mapped.evidence());
                        assertEquals(1, exception.executionSummary().orElseThrow().attempts());
                        assertFalse(exception.getMessage().contains(SECRET));
                    }
                }
                return null;
            };
            for (var future : executor.invokeAll(List.of(worker, worker, worker, worker), 30, TimeUnit.SECONDS)) {
                future.get();
            }
        }
    }
}
