package com.interview.agent.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 启动时从 Milvus 重建 BM25 索引。
 *
 * <p>为什么需要：BM25 索引只在内存里，进程重启后所有用户的索引都是空的，
 * 检索会静默退化成「只有向量一路」，而日志里看不出任何异常。
 * 这个组件在应用就绪后（集合已加载完）异步扫一遍 Milvus 里的用户，
 * 用已有题目把 BM25 索引重建出来，保证重启后双路召回不退化。
 *
 * <p>失败策略：整体重建失败只 warn，不影响主流程（RAG 降级为单路向量）。
 * 单用户失败跳过该用户，继续重建其他人。
 */
@Component
public class BM25StartupRebuilder {

    private static final Logger log = LoggerFactory.getLogger(BM25StartupRebuilder.class);

    private final MilvusStore milvusStore;
    private final BM25Manager bm25Manager;

    public BM25StartupRebuilder(MilvusStore milvusStore, BM25Manager bm25Manager) {
        this.milvusStore = milvusStore;
        this.bm25Manager = bm25Manager;
    }

    /** 放在 ApplicationReadyEvent 而不是 @PostConstruct：此时 Milvus 集合已加载，且不阻塞启动。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady(ApplicationReadyEvent event) {
        Thread t = new Thread(this::rebuildAll, "bm25-startup-rebuild");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 从 Milvus 全量重建所有用户的 BM25 索引。
     *
     * @return 成功重建的用户数
     */
    public int rebuildAll() {
        long start = System.currentTimeMillis();
        int users = 0;
        int docs = 0;
        try {
            Set<String> userIds = milvusStore.distinctUserIds();
            for (String userID : userIds) {
                if (userID == null || userID.isBlank()) {
                    continue;
                }
                try {
                    List<RagDocument> userDocs = milvusStore.queryByUser(userID);
                    if (userDocs.isEmpty()) {
                        continue;
                    }
                    bm25Manager.replaceDocuments(userID, userDocs);
                    users++;
                    docs += userDocs.size();
                } catch (Exception e) {
                    log.warn("[BM25] 重建用户 {} 索引失败（跳过）: {}", userID, e.getMessage());
                }
            }
            log.info("[BM25] 启动重建完成：{} 个用户 / {} 道题，用时 {} ms",
                    users, docs, System.currentTimeMillis() - start);
        } catch (Exception e) {
            log.warn("[BM25] 启动重建失败（BM25 检索将退化为单路向量，不影响主流程）: {}", e.getMessage());
        }
        return users;
    }
}
