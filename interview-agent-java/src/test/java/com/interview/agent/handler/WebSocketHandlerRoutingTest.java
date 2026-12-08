package com.interview.agent.handler;

import com.interview.agent.agent.ChatAgent;
import com.interview.agent.agent.IntentRouter;
import com.interview.agent.config.WsTicketHandshakeInterceptor;
import com.interview.agent.loader.DocumentLoader;
import com.interview.agent.loader.QuestionParser;
import com.interview.agent.loader.WebLoader;
import com.interview.agent.memory.RedisStore;
import com.interview.agent.model.ServerMsg;
import com.interview.agent.model.TerminationKind;
import com.interview.agent.pipeline.InterviewCallbacks;
import com.interview.agent.pipeline.Orchestrator;
import com.interview.agent.pipeline.UserQuitException;
import com.interview.agent.rag.BM25Manager;
import com.interview.agent.rag.MilvusStore;
import com.interview.agent.skill.SkillRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 消息路由测试：锁住 {@code handleTextMessage} 的分发行为与会话状态机。
 *
 * <p>为什么补这组测试：{@code WebSocketHandler} 是整个项目最重的类（657 行、所有前端消息都经过它），
 * 但此前只有线程池形态与发送串行化的测试，消息路由本身完全没有覆盖。下面几个都是曾经出过问题
 * 或一旦出错用户立刻能感知的点：
 * <ul>
 *   <li>心跳 {@code ping}/{@code pong}：前端 25 秒发一次，断了就检测超时；</li>
 *   <li>重复 {@code start_interview}：必须被拦下，否则同一连接会占两个面试线程；</li>
 *   <li>空 JD/简历：必须直接报错，不能白跑一遍 RAG 和 LLM；</li>
 *   <li>作答题号校验：上一题迟到的答案不能被下一题吃掉；</li>
 *   <li>连接断开：必须让阻塞在等待作答的编排线程立刻退出（线程泄漏回归）。</li>
 * </ul>
 */
class WebSocketHandlerRoutingTest {

    private static final String USER_ID = "user-1";
    private static final String SESSION_ID = "ws-session-1";

    private Orchestrator orchestrator;
    private WebSocketSession session;
    private WebSocketHandler handler;
    /** 服务端发出去的原始 JSON 帧，按发送顺序记录。 */
    private final List<String> sent = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        orchestrator = mock(Orchestrator.class);
        session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(SESSION_ID);
        when(session.isOpen()).thenReturn(true);
        // ConcurrentWebSocketSessionDecorator 会用这两个上限判断缓冲是否溢出，
        // 不设的话 mock 默认返回 0，任何一条消息都会被判成「缓冲溢出」。
        when(session.getTextMessageSizeLimit()).thenReturn(8192);
        when(session.getBinaryMessageSizeLimit()).thenReturn(8192);
        when(session.getAttributes()).thenReturn(Map.of(WsTicketHandshakeInterceptor.ATTR_USER_ID, USER_ID));
        doAnswer(invocation -> {
            Object msg = invocation.getArgument(0);
            if (msg instanceof TextMessage text) {
                sent.add(text.getPayload());
            }
            return null;
        }).when(session).sendMessage(any(WebSocketMessage.class));

        handler = new WebSocketHandler(
                orchestrator,
                mock(ChatAgent.class),
                mock(IntentRouter.class),
                mock(SkillRegistry.class),
                mock(DocumentLoader.class),
                mock(QuestionParser.class),
                mock(WebLoader.class),
                mock(MilvusStore.class),
                mock(BM25Manager.class),
                mock(RedisStore.class),
                mock(ChatModel.class),
                30L,     // 作答超时（秒）：测试里要短，避免失败时挂 30 分钟
                true);

        handler.afterConnectionEstablished(session);
        sent.clear();   // 丢掉 connected，从干净状态开始断言
    }

    @AfterEach
    void tearDown() {
        handler.shutdown();
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    private void send(String json) throws Exception {
        handler.handleTextMessage(session, new TextMessage(json));
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待超时: " + message);
    }

    private void awaitJsonContaining(String fragment) throws InterruptedException {
        awaitTrue(() -> sent.stream().anyMatch(m -> m.contains(fragment)),
                "应发出包含 " + fragment + " 的消息，实际：" + sent);
    }

    private static String textMessage(String type) {
        return "{\"type\":\"" + type + "\"}";
    }

    // ------------------------------------------------------------------
    // 1. 心跳
    // ------------------------------------------------------------------

    @Test
    @DisplayName("ping 必须回 pong（前端靠它做 75 秒断线检测）")
    void pingProducesPong() throws Exception {
        send(textMessage("ping"));

        awaitJsonContaining("\"type\":\"pong\"");
    }

    // ------------------------------------------------------------------
    // 2. start_interview 的入参校验
    // ------------------------------------------------------------------

    @Test
    @DisplayName("JD 或简历为空时直接报错，不占用面试线程")
    void startInterviewRejectsEmptyInput() throws Exception {
        send("{\"type\":\"start_interview\",\"jd\":\"\",\"resume\":\"一份简历\"}");

        awaitJsonContaining("JD 和简历不能为空");
        verify(orchestrator, times(0)).runInterview(any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // 3. 重复 start_interview
    // ------------------------------------------------------------------

    @Test
    @DisplayName("面试进行中再次 start_interview 被拒绝，且只占用一个面试线程")
    void duplicateStartInterviewIsRejected() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);   // 模拟面试正在进行
            return null;
        }).when(orchestrator).runInterview(any(), any(), any(), any());

        send("{\"type\":\"start_interview\",\"jd\":\"Java 后端\",\"resume\":\"简历\"}");
        assertTrue(started.await(3, TimeUnit.SECONDS), "第一次 start_interview 应该真正启动面试");

        send("{\"type\":\"start_interview\",\"jd\":\"Java 后端\",\"resume\":\"简历\"}");

        awaitJsonContaining("面试已在进行中");
        verify(orchestrator, times(1)).runInterview(any(), any(), any(), any());

        release.countDown();
        awaitJsonContaining("\"type\":\"interview_complete\"");
    }

    // ------------------------------------------------------------------
    // 4. 没有面试时的 answer / quit
    // ------------------------------------------------------------------

    @Test
    @DisplayName("没有进行中的面试时，answer 与 quit 都返回明确错误而不是静默丢弃")
    void answerAndQuitWithoutInterviewAreRejected() throws Exception {
        send("{\"type\":\"answer\",\"content\":\"随便答一句\"}");
        awaitJsonContaining("当前没有进行中的面试");

        sent.clear();
        send(textMessage("quit_interview"));
        awaitJsonContaining("当前没有进行中的面试");
    }

    // ------------------------------------------------------------------
    // 5. 题号校验（答案归属）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("题号不匹配的回答被丢弃，只有当前题号的答案才交给编排线程")
    void staleAnswersAreDiscardedByQuestionNumber() throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        doAnswer(invocation -> {
            InterviewCallbacks cb = invocation.getArgument(3);
            try {
                cb.onQuestion(1, "第一题");
                received.add(cb.getUserAnswer());      // 只接受题号 1
                cb.onQuestion(2, "第二题");
                received.add(cb.getUserAnswer());      // 只接受题号 2
            } catch (Exception e) {
                failure.set(e);
            } finally {
                done.countDown();
            }
            return null;
        }).when(orchestrator).runInterview(any(), any(), any(), any());

        send("{\"type\":\"start_interview\",\"jd\":\"Java 后端\",\"resume\":\"简历\"}");
        awaitJsonContaining("\"question_num\":1");

        // 题号 9 是「上一题迟到的答案」，应当被丢掉
        send("{\"type\":\"answer\",\"question_num\":9,\"content\":\"错位的答案\"}");
        // 题号 1 才是当前题的答案
        send("{\"type\":\"answer\",\"question_num\":1,\"content\":\"第一题答案\"}");

        awaitJsonContaining("\"question_num\":2");
        // 第二题等待期间，再发一次题号 1 的旧答案，同样要丢弃
        send("{\"type\":\"answer\",\"question_num\":1,\"content\":\"又一条旧答案\"}");
        send("{\"type\":\"answer\",\"question_num\":2,\"content\":\"第二题答案\"}");

        assertTrue(done.await(5, TimeUnit.SECONDS), "编排线程应该收齐两题后结束");
        assertNull(failure.get(), "编排线程不应抛异常：" + failure.get());
        assertEquals(List.of("第一题答案", "第二题答案"), received,
                "错位的答案不能被当成当前题的作答");
    }

    // ------------------------------------------------------------------
    // 6. 连接断开释放阻塞线程（线程泄漏回归）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("连接断开时让阻塞等待作答的编排线程立刻退出，而不是挂到超时")
    void disconnectReleasesBlockedInterviewThread() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<TerminationKind> quitKind = new AtomicReference<>();

        doAnswer(invocation -> {
            InterviewCallbacks cb = invocation.getArgument(3);
            try {
                cb.onQuestion(1, "第一题");
                waiting.countDown();
                cb.getUserAnswer();            // 阻塞在这里，等连接断开把自己唤醒
            } catch (UserQuitException e) {
                quitKind.set(e.getKind());
            } finally {
                done.countDown();
            }
            return null;
        }).when(orchestrator).runInterview(any(), any(), any(), any());

        send("{\"type\":\"start_interview\",\"jd\":\"Java 后端\",\"resume\":\"简历\"}");
        assertTrue(waiting.await(3, TimeUnit.SECONDS), "编排线程应进入等待作答状态");

        handler.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertTrue(done.await(3, TimeUnit.SECONDS),
                "连接关闭后编排线程必须立刻退出，否则就是原来的线程泄漏");
        assertEquals(TerminationKind.DISCONNECT, quitKind.get(),
                "断开连接应标记为 DISCONNECT，报告里才能写「连接断开」而不是「候选人主动终止」");
        awaitJsonContaining("\"type\":\"interview_complete\"");
        assertFalse(sent.isEmpty());
    }

    private static void assertNull(Object value, String message) {
        if (value != null) {
            throw new AssertionError(message);
        }
    }
}
