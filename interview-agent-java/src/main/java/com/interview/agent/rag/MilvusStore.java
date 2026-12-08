package com.interview.agent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.interview.agent.config.AppConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.*;
import io.milvus.v2.service.vector.request.*;
import io.milvus.v2.service.vector.response.*;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Milvus 向量存储
 * - 集合名：interview_questions
 * - 向量维度：1024（text-embedding-v3）
 * - 支持按用户隔离检索、按来源文件删除
 */
@Slf4j
@Component
public class MilvusStore {

    public static final String COLLECTION_NAME = "interview_questions";
    public static final int VECTOR_DIMENSION = 1024;
    private static final int BATCH_SIZE = 10;

    private final MilvusClientV2 milvusClient;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public MilvusStore(MilvusClientV2 milvusClient, EmbeddingModel embeddingModel) {
        this.milvusClient = milvusClient;
        this.embeddingModel = embeddingModel;
    }

    @PostConstruct
    public void init() {
        try {
            // 检查集合是否存在
            boolean exists = milvusClient.hasCollection(HasCollectionReq.builder()
                    .collectionName(COLLECTION_NAME).build());
            if (!exists) {
                createCollection();
            }
            // 加载集合到内存
            milvusClient.loadCollection(LoadCollectionReq.builder()
                    .collectionName(COLLECTION_NAME).build());
            log.info("[Milvus] 集合 {} 就绪", COLLECTION_NAME);
        } catch (Exception e) {
            log.error("[Milvus] 初始化失败: {}", e.getMessage());
        }
    }

    private void createCollection() {
        CreateCollectionReq.CollectionSchema schema = CreateCollectionReq.CollectionSchema.builder().build();
        schema.addField(AddFieldReq.builder().fieldName("id").dataType(DataType.VarChar).maxLength(256).isPrimaryKey(true).build());
        schema.addField(AddFieldReq.builder().fieldName("content").dataType(DataType.VarChar).maxLength(8192).build());
        schema.addField(AddFieldReq.builder().fieldName("vector").dataType(DataType.FloatVector).dimension(VECTOR_DIMENSION).build());
        schema.addField(AddFieldReq.builder().fieldName("metadata").dataType(DataType.JSON).build());
        schema.addField(AddFieldReq.builder().fieldName("user_id").dataType(DataType.VarChar).maxLength(128).build());
        schema.addField(AddFieldReq.builder().fieldName("source_file").dataType(DataType.VarChar).maxLength(256).build());

        List<IndexParam> indexParams = new ArrayList<>();
        indexParams.add(IndexParam.builder()
                .fieldName("vector")
                .indexType(IndexParam.IndexType.AUTOINDEX)
                .metricType(IndexParam.MetricType.COSINE)
                .build());

        milvusClient.createCollection(CreateCollectionReq.builder()
                .collectionName(COLLECTION_NAME)
                .collectionSchema(schema)
                .indexParams(indexParams)
                .build());
        log.info("[Milvus] 创建集合: {}", COLLECTION_NAME);
    }

    /**
     * 将文档写入 Milvus（自动分批，每批最多 10 条）
     */
    public List<String> store(List<RagDocument> docs) {
        List<String> allIDs = new ArrayList<>();

        for (int i = 0; i < docs.size(); i += BATCH_SIZE) {
            int end = Math.min(i + BATCH_SIZE, docs.size());
            List<RagDocument> batch = docs.subList(i, end);

            // 获取嵌入向量：默认用 content；若显式给了 embedText（如仅题干），则用它
            List<float[]> vectors = new ArrayList<>();
            for (RagDocument doc : batch) {
                String text = doc.getEmbedText() != null && !doc.getEmbedText().isBlank()
                        ? doc.getEmbedText() : doc.getContent();
                vectors.add(embeddingModel.embed(text));
            }

            List<com.google.gson.JsonObject> data = new ArrayList<>();
            for (int j = 0; j < batch.size(); j++) {
                RagDocument doc = batch.get(j);
                com.google.gson.JsonObject row = new com.google.gson.JsonObject();
                row.addProperty("id", doc.getId());
                row.addProperty("content", doc.getContent());
                row.add("vector", toJsonArray(vectors.get(j)));
                row.add("metadata", com.google.gson.JsonParser.parseString(
                        toJsonString(doc.getMetadata())));
                row.addProperty("user_id", doc.getUserId());
                row.addProperty("source_file", doc.getSourceFile());
                data.add(row);
            }

            milvusClient.insert(InsertReq.builder()
                    .collectionName(COLLECTION_NAME)
                    .data(data)
                    .build());

            batch.forEach(d -> allIDs.add(d.getId()));
            log.info("[Milvus] 写入批次 {}-{}，{} 篇文档", i, end, batch.size());
        }

        log.info("[Milvus] 共写入 {} 篇文档", allIDs.size());
        return allIDs;
    }

    /**
     * 检索指定用户的题目
     */
    public List<RagDocument> retrieveByUser(String userID, String query, int topK) {
        if (topK <= 0) topK = 10;

        // 获取查询向量
        float[] queryVector = embeddingModel.embed(query);

        String filter = String.format("user_id == \"%s\"", escapeFilterValue(userID));

        SearchResp resp = milvusClient.search(SearchReq.builder()
                .collectionName(COLLECTION_NAME)
                .data(Collections.singletonList(new io.milvus.v2.service.vector.request.data.FloatVec(toFloatList(queryVector))))
                .annsField("vector")
                .filter(filter)
                .topK(topK)
                .outputFields(Arrays.asList("id", "content", "metadata"))
                .build());

        return parseSearchResults(resp);
    }

    // 说明：这里曾经有一个不带 user_id 过滤的公开方法 `retrieve(query, topK)`。
    // 它当前没有调用方，但一旦被复用就是跨用户数据泄漏（A 的检索能返回 B 的题库）。
    // 题库按用户隔离是这个项目的前提，所以直接删掉，只保留带用户过滤的入口。

    /**
     * 删除指定用户的所有题目
     */
    public void deleteByUserID(String userID) {
        String filter = String.format("user_id == \"%s\"", escapeFilterValue(userID));
        milvusClient.delete(DeleteReq.builder()
                .collectionName(COLLECTION_NAME)
                .filter(filter)
                .build());
        log.info("[Milvus] 已删除用户 {} 的所有题目", userID);
    }

    /**
     * 删除指定用户某个来源文件的题目
     */
    public void deleteBySourceFile(String userID, String sourceFile) {
        String filter = String.format("user_id == \"%s\" && source_file == \"%s\"",
                escapeFilterValue(userID), escapeFilterValue(sourceFile));
        milvusClient.delete(DeleteReq.builder()
                .collectionName(COLLECTION_NAME)
                .filter(filter)
                .build());
        log.info("[Milvus] 已删除用户 {} 文件 {} 的题目", userID, sourceFile);
    }

    /**
     * 将解析后的结构化题目写入 Milvus
     */
    public void loadParsedQuestions(String userID, String sourceFile, List<ParsedQuestionInput> questions) {
        loadParsedQuestions(userID, sourceFile, questions, false);
    }

    /**
     * 将解析后的结构化题目写入 Milvus。
     *
     * @param embedQuestionOnly 是否只用题干做向量化（参考答案仍保留在 content 里用于展示/BM25）。
     *                          题目+长答案一起向量化会稀释题干语义，这个开关用于 A/B 对比与重建索引。
     */
    public void loadParsedQuestions(String userID, String sourceFile,
                                    List<ParsedQuestionInput> questions, boolean embedQuestionOnly) {
        List<RagDocument> docs = questions.stream().map(q -> {
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("type", q.getType());
            metadata.put("difficulty", q.getDifficulty());
            metadata.put("skills", q.getSkills());
            metadata.put("reference", q.getReference());
            metadata.put("user_id", userID);
            metadata.put("source_file", sourceFile);

            return RagDocument.builder()
                    .id(q.getId())
                    .content(q.getContent() + "\n参考答案：" + q.getReference())
                    .embedText(embedQuestionOnly ? q.getContent() : null)
                    .metadata(metadata)
                    .userId(userID)
                    .sourceFile(sourceFile)
                    .build();
        }).collect(Collectors.toList());

        store(docs);
    }

    @Data
    @lombok.Builder
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    public static class ParsedQuestionInput {
        private String id;
        private String content;
        private String reference;
        private String type;
        private String difficulty;
        private List<String> skills;
    }

    private List<RagDocument> parseSearchResults(SearchResp resp) {
        List<RagDocument> results = new ArrayList<>();
        if (resp.getSearchResults() == null || resp.getSearchResults().isEmpty()) {
            return results;
        }
        for (List<SearchResp.SearchResult> resultList : resp.getSearchResults()) {
            for (SearchResp.SearchResult sr : resultList) {
                Map<String, Object> entity = sr.getEntity();
                RagDocument doc = RagDocument.builder()
                        .id(String.valueOf(entity.getOrDefault("id", "")))
                        .content(String.valueOf(entity.getOrDefault("content", "")))
                        .score(sr.getScore())
                        .build();

                Object metaObj = entity.get("metadata");
                if (metaObj != null) {
                    try {
                        if (metaObj instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> meta = (Map<String, Object>) metaObj;
                            doc.setMetadata(meta);
                        } else {
                            doc.setMetadata(objectMapper.readValue(metaObj.toString(),
                                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
                        }
                    } catch (Exception e) {
                        log.warn("[Milvus] 解析 metadata 失败: {}", e.getMessage());
                    }
                }
                results.add(doc);
            }
        }
        return results;
    }

    private com.google.gson.JsonArray toJsonArray(float[] vector) {
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (float v : vector) arr.add(v);
        return arr;
    }

    private List<Float> toFloatList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float v : vector) list.add(v);
        return list;
    }

    private String toJsonString(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map != null ? map : Collections.emptyMap());
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * 转义 Milvus 布尔表达式里的字符串字面量。
     *
     * <p>filter 是拼进表达式的，用户 ID / 文件名里若出现双引号或反斜杠就会破坏表达式
     * （轻则查询报错，重则改变过滤条件）。这里按 Milvus 表达式语法转义这两个字符。
     */
    static String escapeFilterValue(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // ============================================================
    // 重建索引：不重新解析题库，只按已有 content 重算向量
    // ============================================================

    /** content 中「题干」与「参考答案」的分界标记。 */
    static final String REFERENCE_SEPARATOR = "\n参考答案：";

    /** 拆分 content 为题干预参考答案。 */
    record QuestionParts(String question, String reference) {
    }

    static QuestionParts splitContent(String content) {
        if (content == null) {
            return new QuestionParts("", "");
        }
        int idx = content.indexOf(REFERENCE_SEPARATOR);
        if (idx < 0) {
            return new QuestionParts(content.trim(), "");
        }
        return new QuestionParts(
                content.substring(0, idx).trim(),
                content.substring(idx + REFERENCE_SEPARATOR.length()).trim());
    }

    /**
     * 分页查询某个用户的全部题目（不含向量），用于重建索引。
     */
    public List<RagDocument> queryByUser(String userID) {
        List<RagDocument> docs = new ArrayList<>();
        long offset = 0;
        final long pageSize = 500;
        while (true) {
            QueryResp resp = milvusClient.query(QueryReq.builder()
                    .collectionName(COLLECTION_NAME)
                    .filter(String.format("user_id == \"%s\"", escapeFilterValue(userID)))
                    .outputFields(Arrays.asList("id", "content", "metadata", "user_id", "source_file"))
                    .offset(offset)
                    .limit(pageSize)
                    .build());
            List<QueryResp.QueryResult> rows = resp.getQueryResults();
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (QueryResp.QueryResult row : rows) {
                Map<String, Object> entity = row.getEntity();
                docs.add(RagDocument.builder()
                        .id(String.valueOf(entity.getOrDefault("id", "")))
                        .content(String.valueOf(entity.getOrDefault("content", "")))
                        .metadata(parseMetadata(entity.get("metadata")))
                        .userId(String.valueOf(entity.getOrDefault("user_id", userID)))
                        .sourceFile(String.valueOf(entity.getOrDefault("source_file", "")))
                        .build());
            }
            if (rows.size() < pageSize) {
                break;
            }
            offset += rows.size();
        }
        return docs;
    }

    /** 列出题库里出现过的所有用户 ID（用于批量重建）。 */
    public Set<String> distinctUserIds() {
        Set<String> users = new LinkedHashSet<>();
        long offset = 0;
        final long pageSize = 1000;
        while (true) {
            QueryResp resp = milvusClient.query(QueryReq.builder()
                    .collectionName(COLLECTION_NAME)
                    .filter("id != \"\"")
                    .outputFields(Collections.singletonList("user_id"))
                    .offset(offset)
                    .limit(pageSize)
                    .build());
            List<QueryResp.QueryResult> rows = resp.getQueryResults();
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (QueryResp.QueryResult row : rows) {
                Object user = row.getEntity().get("user_id");
                if (user != null) {
                    users.add(String.valueOf(user));
                }
            }
            if (rows.size() < pageSize) {
                break;
            }
            offset += rows.size();
        }
        return users;
    }

    /**
     * 重建某个用户的向量：读出已有题目 → 删除 → 按同一批 ID 重新写入。
     *
     * @param questionOnly true 表示只用题干做向量化（默认策略），false 用题干+参考答案
     * @return 重建条数；用户没有题目时返回 0
     */
    public int reindexUser(String userID, boolean questionOnly) {
        List<RagDocument> existing = queryByUser(userID);
        if (existing.isEmpty()) {
            return 0;
        }
        deleteByUserID(userID);
        List<RagDocument> rebuilt = existing.stream()
                .map(doc -> RagDocument.builder()
                        .id(doc.getId())
                        .content(doc.getContent())
                        .embedText(questionOnly ? splitContent(doc.getContent()).question() : null)
                        .metadata(doc.getMetadata())
                        .userId(userID)
                        .sourceFile(doc.getSourceFile())
                        .build())
                .collect(Collectors.toList());
        store(rebuilt);
        log.info("[Milvus] 用户 {} 重建向量 {} 条（questionOnly={}）", userID, rebuilt.size(), questionOnly);
        return rebuilt.size();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMetadata(Object metaObj) {
        if (metaObj == null) {
            return new HashMap<>();
        }
        try {
            if (metaObj instanceof Map) {
                return (Map<String, Object>) metaObj;
            }
            return objectMapper.readValue(metaObj.toString(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
        } catch (Exception e) {
            log.warn("[Milvus] 解析 metadata 失败: {}", e.getMessage());
            return new HashMap<>();
        }
    }
}
