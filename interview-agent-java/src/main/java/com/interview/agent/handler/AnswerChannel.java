package com.interview.agent.handler;

import com.interview.agent.model.TerminationKind;
import com.interview.agent.pipeline.UserQuitException;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 单次面试的作答通道：把 WebSocket 线程收到的回答交给面试编排线程。
 *
 * <p>与直接用 {@code BlockingQueue.take()} 相比，本类解决三个问题：
 * <ul>
 *   <li><b>连接断开后线程不退出</b>：{@code take()} 是无期限阻塞，浏览器关掉页面后编排线程会
 *       永远挂在这里。这里改为带超时的 {@code poll}，并由 {@link #quit()} 在连接关闭时投递
 *       终止信号，保证编排线程最多等一个超时周期就一定能退出；</li>
 *   <li><b>终止信号被消费一次后又挂起</b>：终止信号被读取后会重新入队，避免后续再次等待时
 *       重新阻塞（一个面试会话可能会连续调用多次）；</li>
 *   <li><b>答案与题目错配</b>：每条回答带题号，等待方只接受当前题号的答案，其余丢弃。
 *       用户重复按回车、网络重发、或上一题评分期间多提交的那一条，不会再被下一题吃掉。</li>
 * </ul>
 */
@Slf4j
public final class AnswerChannel {

    /** 内部终止信号，正常回答不可能等于该值。 */
    static final String QUIT = "\u0000QUIT";

    /** 一条用户作答：题号 + 内容。题号 0 表示客户端未提供。 */
    public record Answer(int questionNo, String text) {
    }

    private final BlockingQueue<Answer> queue = new LinkedBlockingQueue<>();
    private final Duration timeout;
    private volatile boolean closed;
    /** 最近一次终止的原因（用户退出 / 断连），用于让编排器区分终止类型。 */
    private volatile TerminationKind quitKind = TerminationKind.USER_QUIT;

    public AnswerChannel(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("作答超时时间必须为正数");
        }
        this.timeout = timeout;
    }

    /** 提交一条用户回答；通道已关闭时返回 false（消息将被忽略）。 */
    public boolean submit(int questionNo, String answer) {
        if (closed) {
            return false;
        }
        return queue.offer(new Answer(questionNo, answer == null ? "" : answer));
    }

    /** 兼容旧调用方：不带题号的提交（等价于题号 0，接受任意等待中的题）。 */
    public boolean submit(String answer) {
        return submit(0, answer);
    }

    /**
     * 结束通道：投递终止信号，使正在等待的编排线程立即以 {@link UserQuitException} 退出。
     * 可重复调用（连接关闭、用户主动退出、超时兜底都会走这里）。
     */
    public void quit() {
        quit(TerminationKind.USER_QUIT);
    }

    /**
     * 结束通道并注明原因。
     *
     * @param kind {@link TerminationKind#USER_QUIT}（用户点结束）或
     *             {@link TerminationKind#DISCONNECT}（连接断开/停机）
     */
    public void quit(TerminationKind kind) {
        if (kind != null && kind != TerminationKind.NONE) {
            this.quitKind = kind;
        }
        closed = true;
        queue.offer(new Answer(0, QUIT));
    }

    /** 等待下一条回答（不校验题号）。 */
    public String awaitAnswer() throws InterruptedException, UserQuitException {
        return awaitAnswer(0);
    }

    /**
     * 等待指定题号的回答。
     *
     * @param expectedQuestionNo 当前等待的题号；&le;0 表示不校验（兼容旧客户端）
     * @throws UserQuitException 连接关闭、用户终止或等待超时
     */
    public String awaitAnswer(int expectedQuestionNo) throws InterruptedException, UserQuitException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                log.warn("[WS] 等待作答超过 {}s，按放弃面试处理", timeout.toSeconds());
                closed = true;
                throw new UserQuitException(TerminationKind.TIMEOUT, "等待作答超时");
            }

            Answer answer = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
            if (answer == null) {
                log.warn("[WS] 等待作答超过 {}s，按放弃面试处理", timeout.toSeconds());
                closed = true;
                throw new UserQuitException(TerminationKind.TIMEOUT, "等待作答超时");
            }

            if (QUIT.equals(answer.text())) {
                // 信号保留在队列里，保证后续再次 await 时依旧立即返回
                queue.offer(answer);
                throw new UserQuitException(quitKind,
                        quitKind == TerminationKind.DISCONNECT ? "面试连接已断开" : "用户主动终止面试");
            }

            if (expectedQuestionNo > 0 && answer.questionNo() > 0
                    && answer.questionNo() != expectedQuestionNo) {
                // 上一题迟到的答案：丢弃并继续等当前题，而不是把它当成当前题的作答
                log.warn("[WS] 丢弃过期回答：题号 {}，当前等待第 {} 题",
                        answer.questionNo(), expectedQuestionNo);
                continue;
            }

            return answer.text();
        }
    }

    public boolean isClosed() {
        return closed;
    }
}
