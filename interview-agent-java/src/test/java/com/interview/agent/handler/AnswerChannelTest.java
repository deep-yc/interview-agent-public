package com.interview.agent.handler;

import com.interview.agent.model.TerminationKind;
import com.interview.agent.pipeline.UserQuitException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 作答通道的行为约定：
 * 正常回答能取到；连接关闭后等待立即结束；超时也会结束而不是永久阻塞。
 */
class AnswerChannelTest {

    @Test
    @DisplayName("提交的回答能被按顺序取到")
    void submit_thenAwait() throws Exception {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(1));
        channel.submit("第一题答案");

        assertEquals("第一题答案", channel.awaitAnswer());
    }

    @Test
    @DisplayName("quit 后等待立即抛 UserQuitException，且重复等待不再阻塞")
    void quit_wakesUpWaiterAndStaysQuit() throws Exception {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(5));
        channel.quit();

        assertThrows(UserQuitException.class, channel::awaitAnswer);
        // 第二次调用不应卡住 5 秒
        assertThrows(UserQuitException.class, channel::awaitAnswer);
        assertTrue(channel.isClosed());
    }

    @Test
    @DisplayName("连接关闭后新提交的回答被丢弃")
    void submit_afterQuit_isRejected() {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(1));
        channel.quit();

        assertFalse(channel.submit("迟到的回答"));
    }

    @Test
    @DisplayName("无人作答时按超时结束，不永久阻塞")
    void await_timesOut() {
        AnswerChannel channel = new AnswerChannel(Duration.ofMillis(120));

        long start = System.nanoTime();
        assertThrows(UserQuitException.class, channel::awaitAnswer);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMs >= 100 && elapsedMs < 2000, "耗时异常: " + elapsedMs + "ms");
    }

    // ------------------------------------------------------------------
    // 题号校验：答案不能串到下一题
    // ------------------------------------------------------------------

    @Test
    @DisplayName("上一题迟到的答案被丢弃，取到的是当前题的答案")
    void staleAnswerIsDiscarded() throws Exception {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(2));

        channel.submit(1, "第一题的答案");   // 上一题迟到的回答
        channel.submit(2, "第二题的答案");   // 当前题的回答

        assertEquals("第二题的答案", channel.awaitAnswer(2),
                "题号不匹配的答案必须丢弃，否则会出现「答案 A 打给题目 B」");
    }

    @Test
    @DisplayName("题号不匹配的答案不会让等待提前结束，也不会无限循环")
    void onlyStaleAnswersStillTimesOut() {
        AnswerChannel channel = new AnswerChannel(Duration.ofMillis(150));
        channel.submit(1, "上一题迟到的回答");

        long start = System.nanoTime();
        assertThrows(UserQuitException.class, () -> channel.awaitAnswer(2));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMs >= 120 && elapsedMs < 2000, "应在超时后结束，实际耗时: " + elapsedMs + "ms");
    }

    @Test
    @DisplayName("客户端没给题号（0）时兼容放行，不误杀旧前端")
    void answerWithoutQuestionNumberIsAccepted() throws Exception {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(1));
        channel.submit(0, "没带题号的回答");

        assertEquals("没带题号的回答", channel.awaitAnswer(3));
    }

    @Test
    @DisplayName("等待方不校验题号（expectedQuestionNo=0）时接受任意答案")
    void noExpectedNumberAcceptsAny() throws Exception {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(1));
        channel.submit(7, "题号 7 的回答");

        assertEquals("题号 7 的回答", channel.awaitAnswer(0));
    }

    @Test
    @DisplayName("带题号提交后 quit 仍然立即生效")
    void quitStillWorksWithNumberedAnswers() {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(5));
        channel.submit(1, "答案");
        channel.quit();

        // 队列里先进的是答案、后进的是 QUIT：第一次取到答案，第二次应抛 UserQuit
        assertThrows(UserQuitException.class, () -> channel.awaitAnswer(2));
        assertThrows(UserQuitException.class, () -> channel.awaitAnswer(2));
    }

    // ------------------------------------------------------------------
    // 终止原因：让编排器能区分「超时」与「用户主动退出」
    // ------------------------------------------------------------------

    @Test
    @DisplayName("等待超时抛出的异常带 TIMEOUT 原因")
    void timeoutCarriesTimeoutKind() {
        AnswerChannel channel = new AnswerChannel(Duration.ofMillis(80));
        UserQuitException e = assertThrows(UserQuitException.class, channel::awaitAnswer);
        assertEquals(TerminationKind.TIMEOUT, e.getKind(), "超时不能被记成「用户主动终止」");
    }

    @Test
    @DisplayName("连接断开投递的终止信号带 DISCONNECT 原因")
    void disconnectCarriesDisconnectKind() {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(2));
        channel.quit(TerminationKind.DISCONNECT);

        UserQuitException e = assertThrows(UserQuitException.class, channel::awaitAnswer);
        assertEquals(TerminationKind.DISCONNECT, e.getKind());
    }

    @Test
    @DisplayName("用户主动退出带 USER_QUIT 原因（默认）")
    void userQuitCarriesUserQuitKind() {
        AnswerChannel channel = new AnswerChannel(Duration.ofSeconds(2));
        channel.quit();

        UserQuitException e = assertThrows(UserQuitException.class, channel::awaitAnswer);
        assertEquals(TerminationKind.USER_QUIT, e.getKind());
    }
}
