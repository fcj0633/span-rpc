package edu.swu.fcj.spanrpc.codec;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicBoolean;

import static edu.swu.fcj.spanrpc.codec.CodecFailure.Reason.*;
import static edu.swu.fcj.spanrpc.codec.Operation.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

class OperationTest {
    static Operation operation(Operation.Direction direction, int bodyLimit, StructureLimits limits) {
        return new Operation(limits, bodyLimit, direction, () -> {});
    }

    static Operation writing(int bodyLimit) {
        return operation(WRITE_ARGUMENTS, bodyLimit, StructureLimits.defaults());
    }

    static void expect(CodecFailure.Reason reason, org.junit.jupiter.api.function.Executable action) {
        assertEquals(reason, assertThrows(CodecFailure.class, action).reason());
    }

    /** 请求向量 -> 两对 Map -> 一个字符串及一个三字节数组，共9个值。 */
    private void nested(Operation op) throws CodecFailure {
        op.chargeValues(1);
        op.enterContainer();
        try {
            op.checkItem(0);
            op.checkChildren(1);
            op.chargeValues(1);
            op.enterContainer();
            try {
                op.checkChildren(4);
                op.checkItem(0);
                op.checkChildren(2);
                op.chargeValues(1);
                op.checkTextLength(1);
                op.chargeValues(1);
                op.checkTextLength(2);

                op.checkItem(1);
                op.checkChildren(2);
                op.chargeValues(1);
                op.checkTextLength(1);
                op.chargeValues(1);
                op.enterContainer();
                try {
                    op.checkItem(2);
                    op.checkChildren(3);
                    op.chargeValues(3); // Base64 实际字节项，预检不扣
                } finally {
                    op.leaveContainer();
                }
            } finally {
                op.leaveContainer();
            }
        } finally {
            op.leaveContainer();
        }
    }

    @Test
    void combinedMapByteArrayAndVectorLimitsAreExactInBothDirections() throws Exception {
        for (var direction : new Operation.Direction[]{WRITE_ARGUMENTS, READ_ARGUMENTS}) {
            var exact = operation(direction, 64, new StructureLimits(3, 3, 9, 2, 4));
            nested(exact);
            assertEquals(0, exact.remainingValues());
            exact.checkComplete();
            expect(LIMIT, () -> exact.chargeValues(1));
            var oneLess = operation(direction, 64, new StructureLimits(3, 3, 8, 2, 4));
            expect(LIMIT, () -> nested(oneLess));
            assertEquals(2, oneLess.remainingValues()); // 已用6项，预检拒绝剩余3项
            expect(LIMIT, () -> nested(operation(direction, 64, new StructureLimits(2, 3, 9, 2, 4))));
            expect(LIMIT, () -> nested(operation(direction, 64, new StructureLimits(3, 2, 9, 2, 4))));
        }
    }

    @Test
    void preflightAndZeroLimitsDoNotConsumeOrOverflowBudget() throws Exception {
        var op = operation(WRITE_VALUE, 0, new StructureLimits(0, 0, Integer.MAX_VALUE, 0, 0));
        op.checkChildren(Integer.MAX_VALUE);
        assertEquals(Integer.MAX_VALUE, op.remainingValues());
        op.chargeValues(Integer.MAX_VALUE);
        op.chargeValues(0);
        op.checkTextLength(0);
        op.checkNumberLength(0);
        assertEquals(0, op.remainingValues());
        expect(LIMIT, () -> op.checkChildren(1));
        var zero = new StructureLimits(0, 0, 0, 0, 0);
        expect(LIMIT, () -> operation(READ_VALUE, 0, zero).enterContainer());
        expect(LIMIT, () -> operation(READ_VALUE, 0, zero).checkItem(0));
        expect(LIMIT, () -> operation(READ_VALUE, 0, zero).checkTextLength(1));
        expect(LIMIT, () -> operation(READ_VALUE, 0, zero).checkNumberLength(1));
        expect(INTERNAL, () -> operation(READ_VALUE, 0, zero).chargeValues(-1));
        expect(INTERNAL, () -> operation(READ_VALUE, 0, zero).checkChildren(-1));
        expect(INTERNAL, () -> operation(READ_VALUE, 0, zero).checkItem(-1));
        expect(INTERNAL, () -> operation(READ_VALUE, 0, zero).checkTextLength(-1));
        var text = operation(WRITE_VALUE, 32, new StructureLimits(1, 1, 1, 2, 3));
        text.checkTextLength(2);
        text.checkNumberLength(3);
        expect(LIMIT, () -> text.checkNumberLength(4));
    }

    @Test
    void identityUsesOnlyActiveAncestorsAndAllowsSharedAcyclicOccurrences() throws Exception {
        Object value = new Object() {
            @Override public int hashCode() { throw new AssertionError(); }
            @Override public boolean equals(Object other) { throw new AssertionError(); }
        };
        var shared = operation(WRITE_VALUE, 64, new StructureLimits(2, 2, 2, 4, 4));
        for (int i = 0; i < 2; i++) {
            shared.chargeValues(1);
            shared.enterContainer();
            shared.enterIdentity(value);
            shared.leaveIdentity(value);
            shared.leaveContainer();
        }
        assertEquals(0, shared.remainingValues());
        shared.checkComplete();
        var cycle = writing(64);
        cycle.enterContainer();
        cycle.enterIdentity(value);
        try {
            expect(CYCLE, () -> cycle.enterIdentity(value));
        } finally {
            cycle.leaveIdentity(value);
            cycle.leaveContainer();
        }
        // 失败后仍能正确清除祖先；同一操作不可继续推进。
        assertThrows(IllegalStateException.class, () -> cycle.leaveIdentity(value));
        expect(CYCLE, cycle::checkpoint);
        expect(INTERNAL, () -> operation(READ_VALUE, 64, StructureLimits.defaults()).enterIdentity(value));
    }

    @Test
    void stopBeforeChargePreservesConsumedValuesAndCleanupCanStillRun() throws Exception {
        var stopped = new AtomicBoolean();
        var op = new Operation(new StructureLimits(2, 2, 3, 4, 4), 64, WRITE_ARGUMENTS, () -> {
            if (stopped.get()) throw new CodecFailure(STOPPED, READ_VALUE);
        });
        op.chargeValues(1);
        op.enterContainer();
        op.pushPath(Operation.PathKind.ARGUMENT, 1);
        stopped.set(true);
        var failure = assertThrows(CodecFailure.class, () -> op.chargeValues(2));
        assertEquals(STOPPED, failure.reason());
        assertEquals(WRITE_ARGUMENTS, failure.direction());
        assertEquals("$/ARGUMENT[1]", failure.position());
        assertEquals(2, op.remainingValues());
        op.popPath();
        op.leaveContainer();
        stopped.set(false);
        expect(STOPPED, op::checkpoint);
        assertEquals(2, op.remainingValues());
    }

    @Test
    void diagnosticPathIsBoundedAndReturnsToCorrectParentAfterDeepTraversal() throws Exception {
        var op = writing(64);
        for (int i = 0; i < 20; i++) op.pushPath(Operation.PathKind.PROPERTY, i);
        var deep = op.failure(TYPE);
        assertTrue(deep.position().endsWith("/..."));
        assertEquals(16, deep.position().split("PROPERTY", -1).length - 1);
        assertFalse(deep.position().contains("[16]"));
        for (int i = 0; i < 20; i++) op.popPath();

        var next = writing(64);
        for (int i = 0; i < 20; i++) next.pushPath(Operation.PathKind.ELEMENT, i);
        for (int i = 0; i < 19; i++) next.popPath();
        next.pushPath(Operation.PathKind.MAP_KEY, 4);
        assertEquals("$/ELEMENT[0]/MAP_KEY[4]", next.failure(SHAPE).position());
    }
}
