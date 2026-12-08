package com.interview.agent.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.interview.agent.agent.*;
import com.interview.agent.config.WsTicketHandshakeInterceptor;
import com.interview.agent.pipeline.*;
import com.interview.agent.loader.*;
import com.interview.agent.memory.*;
import com.interview.agent.model.*;
import com.interview.agent.rag.*;
import com.interview.agent.skill.*;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * WebSocket 处理器。
 *
 * <p>消息协议：
 * <ul>
 *   <li>{@code chat}：3 级优先级（当前 Skill → 匹配新 Skill → ChatAgent 兜底）；</li>
 *   <li>{@code start_interview}：交给编排器在独立线程池里跑完整面试；</li>
 *   <li>{@code answer}：把作答通过 {@link AnswerChannel} 递给编排线程；</li>
 *   <li>{@code upload_questions}：base64 解码 → SHA256 去重 → LLM 解析 → Milvus + BM25；</li>
 *   <li>{@code quit_interview}：终止当前面试。</li>
 * </ul>
 *
 * <p>身份来自握手阶段写入的会话属性（见 {@link WsTicketHandshakeInterceptor}），
 * 处理器本身不解析任何 Token。
 */
@Slf4j
@Component
public class WebSocketHandler extends TextWebSocketHandler {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private final Orchestrator orchestrator;
    private final ChatAgent chatAgent;
    private final IntentRouter intentRouter;
    private final SkillRegistry skillRegistry;
    private final DocumentLoader documentLoader;
    private final QuestionParser questionParser;
    private final WebLoader webLoader;
    private final MilvusStore milvusStore;
    private final BM25Manager bm25Manager;
    private final RedisStore redisStore;
    private final ChatModel chatModel;
    private final long answerTimeoutSeconds;
    private final boolean embedQuestionOnly;

    /** session 管理 */
    private final Map<String, WSSession> sessions = new ConcurrentHashMap<>();

    /** 单实例可同时进行的面试场数（运行中）。 */
    static final int INTERVIEW_POOL_SIZE = 8;
    /** 排队等待开始的面试数，超过则直接拒绝并提示「人数较多」。 */
    static final int INTERVIEW_QUEUE_SIZE = 16;
    /** 单实例可同时处理的题库上传数。 */
    static final int UPLOAD_POOL_SIZE = 2;

    /**
     * 面试线程池：固定 8 条线程 + 16 个排队位。
     *
     * <p>为什么固定而不是 2/8：{@link ThreadPoolExecutor} 只有在**队列满**之后才会把线程数
     * 从 core 扩到 max，所以原来「core=2 / max=8 / 队列 32」的实际并发一直是 2——第 3 个用户
     * 就开始排队，而每场面试最长要占 30 分钟，排队体验极差。这里改成固定 8 条，容量 24 场，
     * 语义也更直观：8 场在跑、16 场在等。
     *
     * <p>为什么与上传分开：题库上传要跑 LLM 解析 + 向量化，单次要几十秒到几分钟，
     * 和面试抢同一个池会让「上传时没人能开始面试」。上传单独 2 条线程即可。
     *
     * <p>为什么有界：每场面试都独占一个线程直到结束（最长等 30 分钟），无界队列在并发上来时
     * 会无限堆积任务直到 OOM；有界 + AbortPolicy 能明确告诉前端「稍后再试」。
     */
    static ThreadPoolExecutor newInterviewExecutor() {
        return new ThreadPoolExecutor(
                INTERVIEW_POOL_SIZE, INTERVIEW_POOL_SIZE, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(INTERVIEW_QUEUE_SIZE),
                new InterviewThreadFactory("interview-async-worker-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 题库上传线程池：固定 2 条线程 + 8 个排队位，与面试池隔离。 */
    static ThreadPoolExecutor newUploadExecutor() {
        return new ThreadPoolExecutor(
                UPLOAD_POOL_SIZE, UPLOAD_POOL_SIZE, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(8),
                new InterviewThreadFactory("upload-worker-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private final ThreadPoolExecutor interviewExecutor = newInterviewExecutor();
    private final ThreadPoolExecutor uploadExecutor = newUploadExecutor();

    public WebSocketHandler(Orchestrator orchestrator, ChatAgent chatAgent,
                            IntentRouter intentRouter, SkillRegistry skillRegistry,
                            DocumentLoader documentLoader, QuestionParser questionParser,
                            WebLoader webLoader, MilvusStore milvusStore,
                            BM25Manager bm25Manager, RedisStore redisStore,
                            ChatModel chatModel,
                            @Value("${app.ws.answer-timeout-seconds:1800}") long answerTimeoutSeconds,
                            @Value("${app.rag.embed-question-only:true}") boolean embedQuestionOnly) {
        this.orchestrator = orchestrator;
        this.chatAgent = chatAgent;
        this.intentRouter = intentRouter;
        this.skillRegistry = skillRegistry;
        this.documentLoader = documentLoader;
        this.questionParser = questionParser;
        this.webLoader = webLoader;
        this.milvusStore = milvusStore;
        this.bm25Manager = bm25Manager;
        this.redisStore = redisStore;
        this.chatModel = chatModel;
        this.answerTimeoutSeconds = answerTimeoutSeconds;
        this.embedQuestionOnly = embedQuestionOnly;
    }

    /** 线程池线程工厂：命名 + 守护线程（不阻止 JVM 退出）。 */
    private static final class InterviewThreadFactory implements ThreadFactory {
        private final String prefix;
        private final java.util.concurrent.atomic.AtomicInteger counter =
                new java.util.concurrent.atomic.AtomicInteger();

        InterviewThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    /** 容器关闭时停止线程池，避免残留的面试线程拖住停机流程。 */
    @PreDestroy
    public void shutdown() {
        interviewExecutor.shutdownNow();
        uploadExecutor.shutdownNow();
        sessions.values().forEach(session -> {
            if (session.answerChannel != null) {
                session.answerChannel.quit(TerminationKind.DISCONNECT);
            }
        });
        sessions.clear();
    }

    /** WebSocket 会话状态 */
    private static class WSSession {
        /**
         * 发送用的连接句柄。
         * <p>注意：这是 {@link #serializeSends} 包过的装饰器，不是容器给的原始 session。
         * 面试线程（stage/question/score/report）、容器线程（chat_reply/error）、上传线程
         * （upload_result）会并发写同一个连接，而 Tomcat 的 WebSocketSession 不是线程安全的，
         * 并发 write 会抛 IllegalStateException 并被 catch 成一行日志——用户看到的是「偶发丢题」。
         */
        WebSocketSession conn;
        String userID;
        List<org.springframework.ai.chat.messages.Message> chatHistory = new ArrayList<>();
        Skill activeSkill;
        SkillState skillState;
        /** 本次面试的作答通道，未在面试中时为 null。 */
        AnswerChannel answerChannel;
        volatile boolean interviewRunning = false;
        /** 当前等待作答的题号；0 表示还没开始等（或前端未告知）。 */
        volatile int currentQuestionNo = 0;
    }

    /** 单条消息的发送超时：超过说明连接已经不正常，让装饰器直接关掉会话。 */
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    /** 发送缓冲上限：慢客户端积压超过 2MB 就断开，避免把服务端内存拖爆。 */
    private static final int SEND_BUFFER_SIZE_LIMIT = 2 * 1024 * 1024;

    /**
     * 把原始 session 包成「发送串行化」的装饰器。
     * <p>{@link ConcurrentWebSocketSessionDecorator} 在内部加锁排队，保证同一连接上的消息
     * 逐条写出，不会因为多线程并发写而丢帧；同时它有发送超时与缓冲区上限，防止慢客户端拖住线程。
     * 包级可见，便于单测直接验证。
     */
    static WebSocketSession serializeSends(WebSocketSession raw) {
        return new ConcurrentWebSocketSessionDecorator(raw, SEND_TIME_LIMIT_MS, SEND_BUFFER_SIZE_LIMIT);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Object userId = session.getAttributes().get(WsTicketHandshakeInterceptor.ATTR_USER_ID);
        if (!(userId instanceof String user) || user.isBlank()) {
            // 握手拦截器已校验过票据，正常不会走到这里；防御性关闭，避免出现匿名会话。
            log.warn("[WS] 缺少用户标识，拒绝连接 (sessionId={})", session.getId());
            try {
                session.close(CloseStatus.POLICY_VIOLATION);
            } catch (Exception ignored) {
                // 关闭失败无需处理
            }
            return;
        }

        WSSession ws = new WSSession();
        ws.conn = serializeSends(session);
        ws.userID = user;
        sessions.put(session.getId(), ws);

        log.info("[WS] 用户 {} 已连接 (sessionId={})", user, session.getId());
        sendServerMsg(ws.conn, ServerMsg.builder().type("connected").content("连接成功").build());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        WSSession ws = sessions.remove(session.getId());
        if (ws != null && ws.answerChannel != null) {
            // 关键：投递终止信号，让阻塞在 awaitAnswer 的编排线程立即退出，
            // 否则用户关掉页面后该线程会一直挂到作答超时。
            // 标记为 DISCONNECT，让报告里写「连接断开」而不是「候选人主动终止」。
            ws.answerChannel.quit(TerminationKind.DISCONNECT);
        }
        if (ws != null) {
            ws.interviewRunning = false;
        }
        log.info("[WS] 连接关闭 (sessionId={}, status={})", session.getId(), status);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        WSSession ws = sessions.get(session.getId());
        if (ws == null) return;

        try {
            ClientMsg msg = objectMapper.readValue(message.getPayload(), ClientMsg.class);

            switch (msg.getType() != null ? msg.getType() : "") {
                case "ping" -> sendServerMsg(ws.conn, ServerMsg.builder().type("pong").build());
                case "chat" -> handleChat(ws, msg);
                case "start_interview" -> handleStartInterview(ws, msg);
                case "answer" -> handleAnswer(ws, msg);
                case "upload_questions" -> handleUploadQuestions(ws, msg);
                case "quit_interview" -> handleQuitInterview(ws, msg);
                default -> sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("error")
                        .message("未知消息类型: " + msg.getType())
                        .build());
            }
        } catch (Exception e) {
            log.error("[WS] 处理消息异常: {}", e.getMessage(), e);
            // 用会话里保存的串行化装饰器发送，避免与面试线程并发写同一连接
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("处理消息异常: " + e.getMessage()).build());
        }
    }

    /**
     * 聊天消息处理：3 级优先级
     * 1. 已激活的 Skill 继续处理
     * 2. SkillRegistry 匹配新 Skill
     * 3. ChatAgent 兜底
     */
    private void handleChat(WSSession ws, ClientMsg msg) {
        String input = resolveInput(msg.getContent() != null ? msg.getContent() : "");

        // 优先级 1：已激活的 Skill
        if (ws.activeSkill != null) {
            if (SkillUtils.isQuitCommand(input) || (ws.skillState != null && ws.skillState.isExpired())) {
                ws.activeSkill = null;
                ws.skillState = null;
                sendServerMsg(ws.conn, ServerMsg.builder().type("chat_reply").content("已退出技能模式。").build());
                return;
            }

            // 增强：技能会话进行中，若用户又发出明确的新技能/新测验意图
            // （例如测验做到一半再说「来几道 mysql 面试题」），则结束当前会话、切换到新技能，
            // 而不是把这句话当成当前题目的回答。普通的答题内容不含触发词，不会被误切。
            if (skillRegistry.match(input) == null) {
                SkillResponse resp = ws.activeSkill.handle(input, ws.skillState);
                ws.skillState = resp.getState();
                if (resp.isDone()) {
                    ws.activeSkill = null;
                    ws.skillState = null;
                }
                sendServerMsg(ws.conn, ServerMsg.builder().type("chat_reply").content(resp.getContent()).build());
                return;
            }
            // 命中新的技能意图：清空当前会话，落到下方「优先级 2」开启新技能
            ws.activeSkill = null;
            ws.skillState = null;
        }

        // 优先级 2：匹配新 Skill
        Skill matched = skillRegistry.match(input);
        if (matched != null) {
            ws.activeSkill = matched;
            ws.skillState = SkillState.create(matched.name());
            ws.skillState.setUserId(ws.userID);

            SkillResponse resp = matched.handle(input, ws.skillState);
            ws.skillState = resp.getState();
            if (resp.isDone()) {
                ws.activeSkill = null;
                ws.skillState = null;
            }
            sendServerMsg(ws.conn, ServerMsg.builder().type("chat_reply").content(resp.getContent()).build());
            return;
        }

        // 优先级 3：ChatAgent 兜底
        String reply = chatAgent.chat(ws.chatHistory, input);
        sendServerMsg(ws.conn, ServerMsg.builder().type("chat_reply").content(reply).build());
    }

    /**
     * 开始面试
     */
    private void handleStartInterview(WSSession ws, ClientMsg msg) {
        if (ws.interviewRunning) {
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("面试已在进行中").build());
            return;
        }

        String jdText = msg.getJd() != null ? msg.getJd() : "";
        String resumeText = msg.getResume() != null ? msg.getResume() : "";

        if (jdText.isEmpty() || resumeText.isEmpty()) {
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("JD 和简历不能为空").build());
            return;
        }

        // 解析 JD / 简历输入：支持 [FILE:] 文件、URL 抓取、纯文本（与 Go resolveInput 一致）
        jdText = resolveInputStrict(jdText);
        resumeText = resolveInputStrict(resumeText);

        ws.interviewRunning = true;
        ws.currentQuestionNo = 0;
        ws.answerChannel = new AnswerChannel(Duration.ofSeconds(answerTimeoutSeconds));

        String finalJdText = jdText;
        String finalResumeText = resumeText;
        Runnable task = () -> {
            try {
                InterviewCallbacks callbacks = new InterviewCallbacks() {
                    @Override
                    public void onStageChange(String stage, String message) {
                        sendServerMsg(ws.conn, ServerMsg.builder()
                                .type("stage_change").stage(stage).message(message).build());
                    }

                    @Override
                    public void onQuestion(int questionNum, String content) {
                        // 记录「当前等待作答的题号」，供 getUserAnswer 校验答案归属
                        if (questionNum > 0) {
                            ws.currentQuestionNo = questionNum;
                        }
                        sendServerMsg(ws.conn, ServerMsg.builder()
                                .type("question").questionNum(questionNum).content(content).build());
                    }

                    @Override
                    public void onScore(AnswerScore score) {
                        sendServerMsg(ws.conn, ServerMsg.builder()
                                .type("score")
                                .score(score.getScore())
                                .feedback(score.getFeedback())
                                .keyPointsHit(score.getKeyPointsHit())
                                .keyPointsMissed(score.getKeyPointsMissed())
                                .build());
                    }

                    @Override
                    public void onReport(String report) {
                        sendServerMsg(ws.conn, ServerMsg.builder()
                                .type("report").content(report).build());
                    }

                    @Override
                    public void onReviewPlan(String plan) {
                        sendServerMsg(ws.conn, ServerMsg.builder()
                                .type("review_plan").content(plan).build());
                    }

                    @Override
                    public String getUserAnswer() throws InterruptedException, UserQuitException {
                        // 只接受「当前题号」的答案：上一题迟到的答案会被丢弃，不会串到这一题
                        String answer = ws.answerChannel.awaitAnswer(ws.currentQuestionNo);
                        if ("/quit".equals(answer) || "/exit".equals(answer)
                                || "退出".equals(answer) || "结束面试".equals(answer)) {
                            throw new UserQuitException(TerminationKind.USER_QUIT, "用户主动终止面试");
                        }
                        return answer;
                    }
                };

                orchestrator.runInterview(finalJdText, finalResumeText, ws.userID, callbacks);
            } catch (Exception e) {
                log.error("[WS] 面试流程异常: {}", e.getMessage(), e);
                sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("error").message("面试流程异常: " + e.getMessage()).build());
            } finally {
                // 无论正常完成、用户终止还是异常，都要通知前端并释放会话状态
                sendServerMsg(ws.conn, ServerMsg.builder().type("interview_complete").build());
                ws.interviewRunning = false;
                ws.answerChannel = null;
                ws.currentQuestionNo = 0;
            }
        };

        try {
            interviewExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            ws.interviewRunning = false;
            ws.answerChannel = null;
            log.warn("[WS] 面试任务被拒绝：线程池已满");
            sendServerMsg(ws.conn, ServerMsg.builder()
                    .type("error").message("当前面试人数较多，请稍后再试").build());
        }
    }

    /**
     * 用户回答
     */
    private void handleAnswer(WSSession ws, ClientMsg msg) {
        AnswerChannel channel = ws.answerChannel;
        if (!ws.interviewRunning || channel == null) {
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("当前没有进行中的面试").build());
            return;
        }
        String content = msg.getContent() != null ? msg.getContent() : "";
        if (content.isBlank()) {
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("回答不能为空").build());
            return;
        }
        // 带上题号：等待方会按题号过滤，迟到的上一题答案被丢弃而不是串到当前题
        boolean accepted = channel.submit(msg.getQuestionNum(), content);
        if (!accepted) {
            log.debug("[WS] 面试已结束，丢弃迟到的回答（题号 {}）", msg.getQuestionNum());
        }
    }

    /**
     * 上传题库
     */
    private void handleUploadQuestions(WSSession ws, ClientMsg msg) {
        String filename = msg.getFilename();
        String base64Data = msg.getData();

        if (filename == null || filename.isEmpty() || base64Data == null || base64Data.isEmpty()) {
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("文件名和数据不能为空").build());
            return;
        }

        submitAsync(ws, () -> {
            try {
                // SHA256 去重检查
                String hash = sha256(base64Data);
                String existingHash = redisStore.getFileHash(ws.userID, filename);
                if (hash.equals(existingHash)) {
                    sendServerMsg(ws.conn, ServerMsg.builder()
                            .type("upload_result")
                            .content("✅ 该题库之前已成功导入过（文件内容相同），本次自动跳过、无需重复上传，原有题目继续可用。")
                            .build());
                    return;
                }

                sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("stage_change").stage("upload_parsing").message("正在解析文件内容...").build());

                // 解析文件
                String text = documentLoader.parseBase64File(filename, base64Data);

                sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("stage_change").stage("upload_llm").message("正在用 LLM 提取题目...").build());

                // LLM 解析题目
                QuestionParser.ParseResult result = questionParser.parseQuestionBank(text);

                if (result.getQuestions().isEmpty()) {
                    sendServerMsg(ws.conn, ServerMsg.builder()
                            .type("upload_result")
                            .content(String.format("⚠️ 未能从该文件解析出有效题目（共识别 %d 道，均因内容过短等原因未通过校验）。请确认上传的是面试题库内容。", result.getTotal()))
                            .build());
                    return;
                }

                sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("stage_change").stage("upload_indexing")
                        .message(String.format("正在写入知识库（%d 道题目）...", result.getQuestions().size()))
                        .build());

                // 先删除旧文件的题目
                milvusStore.deleteBySourceFile(ws.userID, filename);

                // 写入 Milvus
                List<MilvusStore.ParsedQuestionInput> milvusQuestions = result.getQuestions().stream()
                        .map(q -> MilvusStore.ParsedQuestionInput.builder()
                                .id(q.getId())
                                .content(q.getContent())
                                .reference(q.getReference())
                                .type(q.getType())
                                .difficulty(q.getDifficulty())
                                .skills(q.getSkills())
                                .build())
                        .toList();
                milvusStore.loadParsedQuestions(ws.userID, filename, milvusQuestions, embedQuestionOnly);

                // 写入 BM25：用「按来源文件原子替换」而不是 append，
                // 否则重传同名文件时旧题会永久留在 BM25 索引里（Milvus 侧已按文件删除，两边不一致）。
                List<RagDocument> bm25Docs = result.getQuestions().stream()
                        .map(q -> RagDocument.builder()
                                .id(q.getId())
                                .content(q.getContent() + "\n参考答案：" + q.getReference())
                                .sourceFile(filename)
                                .build())
                        .toList();
                bm25Manager.replaceSourceFile(ws.userID, filename, bm25Docs);

                // 保存文件 hash
                redisStore.saveFileHash(ws.userID, filename, hash);

                String resultMsg = String.format("✅ 题库导入成功！成功录入 %d 道题。", result.getSuccess());
                if (result.getFailed() > 0) {
                    resultMsg += String.format("\n（另有 %d 道因题目内容过短等原因被自动忽略，不影响其余题目的正常使用）", result.getFailed());
                }

                sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("upload_result").content(resultMsg)
                        .message(formatParseErrors(result.getErrors())).build());
            } catch (Exception e) {
                log.error("[WS] 题库上传失败: {}", e.getMessage(), e);
                sendServerMsg(ws.conn, ServerMsg.builder()
                        .type("error").message("题库上传失败: " + e.getMessage()).build());
            }
        });
    }

    /** 提交异步任务；线程池拒绝（已满）时明确告知前端，而不是静默失败。 */
    private void submitAsync(WSSession ws, Runnable task) {
        try {
            uploadExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            log.warn("[WS] 异步任务被拒绝：线程池已满");
            sendServerMsg(ws.conn, ServerMsg.builder()
                    .type("error").message("系统繁忙，请稍后再试").build());
        }
    }

    /**
     * 用户主动终止面试
     */
    private void handleQuitInterview(WSSession ws, ClientMsg msg) {
        AnswerChannel channel = ws.answerChannel;
        if (ws.interviewRunning && channel != null) {
            channel.quit(TerminationKind.USER_QUIT);
        } else {
            sendServerMsg(ws.conn, ServerMsg.builder().type("error").message("当前没有进行中的面试").build());
        }
    }

    /**
     * 解析输入：处理文件上传、URL 和纯文本（宽松模式：URL 抓不到就把原文返回，用于聊天场景）
     */
    private String resolveInput(String content) {
        return resolveInput(content, false);
    }

    /**
     * 解析输入（严格模式：JD/简历里的 URL 抓不到内容就报错，用于开始面试）。
     * <p>宽松模式在面试场景下是有害的：抓取失败后会把「一串 URL」当成 JD 文本继续跑，
     * 用户看到的是一次莫名其妙的面试，而不是「链接抓取失败」。
     */
    private String resolveInputStrict(String content) {
        return resolveInput(content, true);
    }

    private String resolveInput(String content, boolean strictForUrl) {
        if (content == null) content = "";

        // 处理 [FILE:filename]base64data 格式
        if (content.startsWith("[FILE:")) {
            int endBracket = content.indexOf(']');
            if (endBracket > 6) {
                String filename = content.substring(6, endBracket);
                String base64Data = content.substring(endBracket + 1);
                try {
                    return documentLoader.parseBase64File(filename, base64Data);
                } catch (Exception e) {
                    log.warn("[WS] 文件解析失败: {}", e.getMessage());
                    return content;
                }
            }
        }

        // URL 检测
        if (DocumentLoader.isURL(content)) {
            String extracted = null;
            try {
                extracted = webLoader.extractJDFromURL(content);
            } catch (Exception e) {
                log.warn("[WS] URL 抓取失败: {}", e.getMessage());
            }
            if (extracted != null && !extracted.isBlank()) {
                return extracted;
            }
            if (strictForUrl) {
                throw new IllegalArgumentException(
                        "该链接未能抓取到内容（可能被访问策略拦截，或页面需要 JS 渲染）。请直接粘贴 JD 文本或上传文件。");
            }
            return content;
        }

        return content;
    }

    private void sendServerMsg(WebSocketSession session, ServerMsg msg) {
        try {
            if (session.isOpen()) {
                String json = objectMapper.writeValueAsString(msg);
                session.sendMessage(new TextMessage(json));
            }
        } catch (Exception e) {
            log.error("[WS] 发送消息失败: {}", e.getMessage());
        }
    }

    /** 格式化题库解析的校验失败详情（与 Go formatParseErrors 一致），无错误返回 null（NON_NULL 不序列化） */
    private String formatParseErrors(List<QuestionParser.ParseError> errs) {
        if (errs == null || errs.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (QuestionParser.ParseError e : errs) {
            sb.append(String.format("#%d: %s%n", e.getIndex(), e.getReason()));
        }
        return sb.toString();
    }

    private String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (Exception e) {
            return input.hashCode() + "";
        }
    }
}
