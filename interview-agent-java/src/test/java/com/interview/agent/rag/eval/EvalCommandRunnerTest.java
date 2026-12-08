package com.interview.agent.rag.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 质检输出解析：只有明确 DRIFT 才算漂移，空/含糊输出按 SAME 处理。
 */
class EvalCommandRunnerTest {

    @Test
    @DisplayName("明确 DRIFT 才判为漂移")
    void drift_verdict() {
        assertTrue(EvalCommandRunner.isDriftVerdict("DRIFT"));
        assertTrue(EvalCommandRunner.isDriftVerdict(" drift "));
        assertTrue(EvalCommandRunner.isDriftVerdict("结论：DRIFT"));
    }

    @Test
    @DisplayName("SAME 或含糊输出不算漂移")
    void same_verdict() {
        assertFalse(EvalCommandRunner.isDriftVerdict("SAME"));
        assertFalse(EvalCommandRunner.isDriftVerdict("same"));
        assertFalse(EvalCommandRunner.isDriftVerdict("无法确定"));
        assertFalse(EvalCommandRunner.isDriftVerdict(null));
    }
}
