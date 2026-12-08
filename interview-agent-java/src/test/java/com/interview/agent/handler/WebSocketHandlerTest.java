package com.interview.agent.handler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 线程池形态测试。
 * <p>
 * 回归点：原来的「core=2 / max=8 / 队列 32」看起来能跑 8 场面试，实际上
 * {@link ThreadPoolExecutor} 只有在队列满之后才扩容，所以真实并发一直是 2。
 * 这类「配置看着对、行为不对」的问题只能靠断言实际形态来锁住。
 */
class WebSocketHandlerTest {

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

    @Test
    @DisplayName("面试池是固定 8 线程 + 16 排队位，而不是「core=2 实际并发 2」")
    void interviewExecutorHasFixedConcurrency() {
        ThreadPoolExecutor executor = WebSocketHandler.newInterviewExecutor();
        try {
            assertEquals(8, executor.getCorePoolSize(), "core 必须是 8，否则前 8 个用户里有 6 个在排队");
            assertEquals(8, executor.getMaximumPoolSize());
            assertEquals(16, executor.getQueue().remainingCapacity(), "排队位 16，容量合计 24 场");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("面试池容量 24：第 25 场被拒绝并抛 RejectedExecutionException")
    void interviewExecutorRejectsWhenFull() throws Exception {
        ThreadPoolExecutor executor = WebSocketHandler.newInterviewExecutor();
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 24; i++) {
                executor.execute(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            awaitTrue(() -> executor.getActiveCount() == 8, "8 条线程应全部在跑");
            assertEquals(16, executor.getQueue().size(), "其余 16 个任务应在排队");

            assertThrows(RejectedExecutionException.class,
                    () -> executor.execute(() -> { }),
                    "第 25 场面试必须被拒绝，让前端收到明确提示");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("上传池与面试池隔离（2 线程 / 队列 8），上传不会挤占面试")
    void uploadExecutorIsSeparate() {
        ThreadPoolExecutor upload = WebSocketHandler.newUploadExecutor();
        ThreadPoolExecutor interview = WebSocketHandler.newInterviewExecutor();
        try {
            assertEquals(2, upload.getCorePoolSize());
            assertEquals(2, upload.getMaximumPoolSize());
            assertEquals(8, upload.getQueue().remainingCapacity());
            // 两个池是不同实例，互不影响
            assertNotSame(interview, upload, "上传池与面试池必须是两个独立实例");
        } finally {
            upload.shutdownNow();
            interview.shutdownNow();
        }
    }

    @Test
    @DisplayName("工作线程是守护线程且带名字前缀，便于排查")
    void workerThreadsAreDaemonAndNamed() throws Exception {
        ThreadPoolExecutor executor = WebSocketHandler.newInterviewExecutor();
        AtomicReference<Thread> seen = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                seen.set(Thread.currentThread());
                done.countDown();
            });
            assertTrue(done.await(3, TimeUnit.SECONDS));
            Thread t = seen.get();
            assertTrue(t.isDaemon(), "守护线程才不会阻止 JVM 退出");
            assertTrue(t.getName().startsWith("interview-async-worker-"), "实际线程名：" + t.getName());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("会话发送统一走串行化装饰器，避免多线程并发写同一连接")
    void sessionsAreWrappedForSerializedSends() {
        WebSocketSession raw = mock(WebSocketSession.class);
        when(raw.getId()).thenReturn("s-1");
        when(raw.isOpen()).thenReturn(true);

        WebSocketSession wrapped = WebSocketHandler.serializeSends(raw);

        assertInstanceOf(ConcurrentWebSocketSessionDecorator.class, wrapped,
                "必须是串行化装饰器，否则面试线程与容器线程并发 sendMessage 会丢消息");
        assertEquals("s-1", wrapped.getId(), "装饰器要透明代理会话 ID，sessions map 才能按 id 找到");
        assertTrue(wrapped.isOpen());
    }
}
