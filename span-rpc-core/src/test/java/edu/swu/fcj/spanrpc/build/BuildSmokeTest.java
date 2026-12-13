package edu.swu.fcj.spanrpc.build;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BuildSmokeTest {
    @Test
    void runsOnJava21() {
        assertEquals(21, Runtime.version().feature());
    }
}
