package edu.swu.fcj.spanrpc.error;

import org.junit.jupiter.api.Test;

import java.util.List;

import static edu.swu.fcj.spanrpc.error.ExecutionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionSummaryTest {
    @Test
    void allTwentySevenCombinationsRetainIndependentRiskBitsAndPriorSnapshots() {
        var empty = ExecutionSummary.empty();
        for (var first : ExecutionEvidence.values()) {
            for (var second : ExecutionEvidence.values()) {
                for (var third : ExecutionEvidence.values()) {
                    var one = empty.append(first);
                    var two = one.append(second);
                    var three = two.append(third);
                    var evidence = List.of(first, second, third);
                    assertEquals(new ExecutionSummary(3, evidence.contains(ENTERED), evidence.contains(UNKNOWN)), three);
                    assertEquals(new ExecutionSummary(1, first == ENTERED, first == UNKNOWN), one);
                    assertEquals(2, two.attempts());
                }
            }
        }
        assertEquals(new ExecutionSummary(0, false, false), empty);
        assertEquals(new ExecutionSummary(2, false, true), empty.append(UNKNOWN).append(NOT_EXECUTED));
        assertEquals(new ExecutionSummary(2, true, false), empty.append(ENTERED).append(NOT_EXECUTED));
        assertEquals(new ExecutionSummary(2, true, true), empty.append(UNKNOWN).append(ENTERED));
    }

    @Test
    void rejectsImpossibleSnapshotsNullEvidenceAndOverflow() {
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSummary(-1, false, false));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSummary(0, true, false));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSummary(0, false, true));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSummary(1, true, true));
        assertThrows(NullPointerException.class, () -> ExecutionSummary.empty().append(null));
        var last = new ExecutionSummary(Integer.MAX_VALUE - 1, true, false).append(UNKNOWN);
        assertEquals(new ExecutionSummary(Integer.MAX_VALUE, true, true), last);
        for (ExecutionEvidence evidence : ExecutionEvidence.values()) {
            assertThrows(ArithmeticException.class, () -> last.append(evidence));
        }
    }

    // 最小顺序模型用于检验不可变快照，真实协调器的同步行为留 G1。
    private static final class Attempt {
        boolean submitted;
        ExecutionSummary terminal;

        boolean submit() {
            if (terminal != null) return false;
            submitted = true;
            return true;
        }

        ExecutionSummary finish(ExecutionEvidence evidence, boolean matched) {
            if (terminal == null && matched && submitted) {
                terminal = ExecutionSummary.empty().append(evidence);
            }
            return terminal;
        }

        ExecutionSummary stop() {
            if (terminal == null) {
                terminal = ExecutionSummary.empty().append(submitted ? UNKNOWN : NOT_EXECUTED);
            }
            return terminal;
        }
    }

    @Test
    void localTerminationAndLateEvidenceDoNotRewriteSnapshot() {
        var before = new Attempt();
        var stopped = before.stop();
        assertEquals(new ExecutionSummary(1, false, false), stopped);
        assertFalse(before.submit());
        assertSame(stopped, before.finish(ENTERED, true));

        var after = new Attempt();
        assertTrue(after.submit());
        assertNull(after.finish(NOT_EXECUTED, false));
        var unknown = after.stop();
        assertEquals(new ExecutionSummary(1, false, true), unknown);
        assertSame(unknown, after.finish(NOT_EXECUTED, true));

        var matched = new Attempt();
        assertTrue(matched.submit());
        var entered = matched.finish(ENTERED, true);
        assertEquals(new ExecutionSummary(1, true, false), entered);
        assertSame(entered, matched.stop());
    }
}
