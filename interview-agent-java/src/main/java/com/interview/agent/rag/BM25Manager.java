package com.interview.agent.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BM25 索引管理器：按用户维护内存倒排索引。
 *
 * <p>BM25 的索引原本只在「上传题库」时原地追加，带来两个问题：
 * <ol>
 *   <li><b>重启即丢</b>：进程重启后所有用户的 BM25 索引都是空的，检索静默退化成单路向量，
 *       且日志里没有任何提示；</li>
 *   <li><b>幽灵题</b>：重传同名文件时只删了 Milvus 侧的数据，BM25 里旧题永久残留
 *       （新题 id 带时间戳，与旧题不同，会与新题同时参与排序）。</li>
 * </ol>
 *
 * <p>现在索引按 <b>来源文件</b> 分片保存：{@code user -> sourceFile -> documents}。
 * 写入走 copy-on-write（{@link BM25Retriever#indexDocuments(List)} 全量重建后原子替换），
 * 读侧拿到的是不可变快照，避免「上传中」与「检索中」并发读到半成品索引。
 *
 * <p>启动重建见 {@link BM25StartupRebuilder}。
 */
public class BM25Manager {

    private static final Logger log = LoggerFactory.getLogger(BM25Manager.class);

    private static final String DEFAULT_SOURCE = "__default__";

    /** 一个用户的全部题库，按来源文件分片；写入时整体替换引用。 */
    private final Map<String, Map<String, List<RagDocument>>> registry = new ConcurrentHashMap<>();
    private final Map<String, BM25Retriever> retrievers = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    private final int topK;

    /** 无参构造：测试与离线脚本用（默认 topK=10）。 */
    public BM25Manager() {
        this(10);
    }

    public BM25Manager(int topK) {
        this.topK = topK > 0 ? topK : 10;
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 覆盖指定用户的**全部**题库索引（启动重建 / 评估脚本用）。
     */
    public void replaceDocuments(String userID, List<RagDocument> docs) {
        synchronized (writeLock) {
            Map<String, List<RagDocument>> byFile = new LinkedHashMap<>();
            for (RagDocument doc : docs) {
                byFile.computeIfAbsent(normalizeSourceFile(doc.getSourceFile()), k -> new ArrayList<>())
                        .add(doc);
            }
            registry.put(userID, byFile);
            rebuild(userID, byFile);
        }
    }

    /**
     * 用某个来源文件的题目**原子替换**该文件在 BM25 里的全部旧题。
     * <p>重传同名文件时调用：旧题被整体移除，不会留下幽灵题。
     */
    public void replaceSourceFile(String userID, String sourceFile, List<RagDocument> docs) {
        String file = normalizeSourceFile(sourceFile);
        synchronized (writeLock) {
            Map<String, List<RagDocument>> current = new LinkedHashMap<>(
                    registry.getOrDefault(userID, Map.of()));
            current.put(file, List.copyOf(docs));
            registry.put(userID, current);
            rebuild(userID, current);
        }
        log.info("[BM25] 用户 {} 文件 {} 索引已替换：{} 条", userID, file, docs.size());
    }

    /**
     * 删除某个来源文件的全部题目（与 Milvus 的 deleteBySourceFile 对应）。
     *
     * @return 被删掉的题目数；该文件不存在时返回 0
     */
    public int deleteBySourceFile(String userID, String sourceFile) {
        String file = normalizeSourceFile(sourceFile);
        int removed;
        synchronized (writeLock) {
            Map<String, List<RagDocument>> current = registry.get(userID);
            if (current == null || !current.containsKey(file)) {
                return 0;
            }
            List<RagDocument> old = current.get(file);
            removed = old == null ? 0 : old.size();
            Map<String, List<RagDocument>> next = new LinkedHashMap<>(current);
            next.remove(file);
            registry.put(userID, next);
            rebuild(userID, next);
        }
        log.info("[BM25] 用户 {} 文件 {} 已从索引删除 {} 条", userID, file, removed);
        return removed;
    }

    /**
     * 追加文档（无来源文件信息时退化为追加到 {@code __default__} 分片）。
     *
     * @deprecated 上传路径请用 {@link #replaceSourceFile}，否则重传同名文件会留下幽灵题。
     *             保留该方法只是为了让旧调用方/脚本能编译通过。
     */
    @Deprecated
    public void appendDocuments(String userID, List<RagDocument> docs) {
        synchronized (writeLock) {
            Map<String, List<RagDocument>> current = new LinkedHashMap<>(
                    registry.getOrDefault(userID, Map.of()));
            for (RagDocument doc : docs) {
                current.computeIfAbsent(normalizeSourceFile(doc.getSourceFile()), k -> new ArrayList<>())
                        .add(doc);
            }
            registry.put(userID, current);
            rebuild(userID, current);
        }
    }

    /**
     * 删除指定用户的索引
     */
    public void deleteByUserID(String userID) {
        synchronized (writeLock) {
            registry.remove(userID);
            retrievers.remove(userID);
        }
    }

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    /**
     * 检索指定用户的题库
     */
    public List<RagDocument> retrieve(String userID, String query) {
        BM25Retriever r = retrievers.get(userID);
        if (r == null) {
            return List.of();
        }
        return r.retrieve(query);
    }

    /** 当前用户已建索引的题目数（用于启动日志与健康检查）。 */
    public int documentCount(String userID) {
        BM25Retriever r = retrievers.get(userID);
        return r == null ? 0 : r.getDocuments().size();
    }

    /** 已建索引的用户数。 */
    public int userCount() {
        return retrievers.size();
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 重建某个用户的 retriever：全量新 index 构建完成后原子替换引用。 */
    private void rebuild(String userID, Map<String, List<RagDocument>> byFile) {
        List<RagDocument> flat = new ArrayList<>();
        for (List<RagDocument> docs : byFile.values()) {
            flat.addAll(docs);
        }
        BM25Retriever r = new BM25Retriever(topK);
        r.indexDocuments(flat);
        retrievers.put(userID, r);
    }

    private static String normalizeSourceFile(String sourceFile) {
        if (sourceFile == null || sourceFile.isBlank()) {
            return DEFAULT_SOURCE;
        }
        return sourceFile;
    }
}
