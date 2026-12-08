package com.interview.agent.rag;

import java.util.*;
import java.util.stream.Collectors;

/**
 * BM25 关键词检索器
 * - k1 = 1.5（控制词频饱和度）
 * - b = 0.75（控制文档长度归一化）
 */
public class BM25Retriever {

    private List<RagDocument> documents = new ArrayList<>();
    private Map<String, List<DocTF>> index = new HashMap<>(); // 倒排索引
    private int[] docLen;
    private double avgDL;
    private final int topK;
    private final double k1 = 1.5;
    private final double b = 0.75;

    private static class DocTF {
        int docIdx;
        int tf;

        DocTF(int docIdx, int tf) {
            this.docIdx = docIdx;
            this.tf = tf;
        }
    }

    public BM25Retriever(int topK) {
        this.topK = topK > 0 ? topK : 10;
    }

    public List<RagDocument> getDocuments() {
        return documents;
    }

    /**
     * 构建 BM25 倒排索引
     */
    public void indexDocuments(List<RagDocument> docs) {
        this.documents = new ArrayList<>(docs);
        this.index = new HashMap<>();
        this.docLen = new int[docs.size()];

        int totalLen = 0;
        for (int i = 0; i < docs.size(); i++) {
            List<String> tokens = tokenize(docs.get(i).getContent());
            docLen[i] = tokens.size();
            totalLen += tokens.size();

            Map<String, Integer> tfMap = new HashMap<>();
            for (String t : tokens) {
                tfMap.merge(t, 1, Integer::sum);
            }

            for (Map.Entry<String, Integer> entry : tfMap.entrySet()) {
                index.computeIfAbsent(entry.getKey(), k -> new ArrayList<>())
                        .add(new DocTF(i, entry.getValue()));
            }
        }

        avgDL = docs.isEmpty() ? 0 : (double) totalLen / docs.size();
    }

    /**
     * BM25 检索
     */
    public List<RagDocument> retrieve(String query) {
        if (documents.isEmpty()) {
            return Collections.emptyList();
        }

        List<String> queryTokens = tokenize(query);
        int n = documents.size();
        double[] scores = new double[n];

        for (String term : queryTokens) {
            List<DocTF> postings = index.get(term);
            if (postings == null) continue;

            // IDF = log((N - df + 0.5) / (df + 0.5) + 1)
            double df = postings.size();
            double idf = Math.log((n - df + 0.5) / (df + 0.5) + 1);

            for (DocTF p : postings) {
                double tf = p.tf;
                double dl = docLen[p.docIdx];
                // BM25 score = IDF * (tf * (k1+1)) / (tf + k1 * (1 - b + b * dl/avgDL))
                double score = idf * (tf * (k1 + 1)) / (tf + k1 * (1 - b + b * dl / avgDL));
                scores[p.docIdx] += score;
            }
        }

        // 按分数降序排列
        List<int[]> ranked = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (scores[i] > 0) {
                ranked.add(new int[]{i});
            }
        }
        ranked.sort((a, bb) -> Double.compare(scores[bb[0]], scores[a[0]]));

        int limit = Math.min(topK, ranked.size());
        List<RagDocument> results = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            int idx = ranked.get(i)[0];
            RagDocument doc = documents.get(idx);
            RagDocument copy = RagDocument.builder()
                    .id(doc.getId())
                    .content(doc.getContent())
                    .metadata(doc.getMetadata() != null ? new HashMap<>(doc.getMetadata()) : new HashMap<>())
                    .userId(doc.getUserId())
                    .sourceFile(doc.getSourceFile())
                    .build();
            copy.getMetadata().put("_bm25_score", scores[idx]);
            results.add(copy);
        }

        return results;
    }

    /**
     * 追加文档并重建索引
     */
    public void appendDocuments(List<RagDocument> newDocs) {
        documents.addAll(newDocs);
        indexDocuments(documents);
    }

    /**
     * 分词：英文 / 数字按整词保留，中文按相邻双字（bigram）切分。
     *
     * <p>原先只按空白和标点切分，中文整句会变成一个 token，BM25 这一路对中文几乎失效。
     * 中文没有空格，业界的轻量做法是双字切分：既能保住「死锁」「索引」这类术语，
     * 又不需要引入词典或分词依赖。单字成段时（如「锁」）退化为单字 token。
     */
    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return tokens;
        }

        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();

        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (isCjk(ch)) {
                flushLatin(latin, tokens);
                cjk.append(ch);
            } else if (Character.isLetterOrDigit(ch)) {
                flushCjk(cjk, tokens);
                latin.append(ch);
            } else {
                flushLatin(latin, tokens);
                flushCjk(cjk, tokens);
            }
        }
        flushLatin(latin, tokens);
        flushCjk(cjk, tokens);
        return tokens;
    }

    private static boolean isCjk(char ch) {
        return (ch >= '\u4e00' && ch <= '\u9fff')        // 常用汉字
                || (ch >= '\u3400' && ch <= '\u4dbf')    // 扩展 A
                || (ch >= '\uf900' && ch <= '\ufaff');   // 兼容汉字
    }

    private static void flushLatin(StringBuilder buffer, List<String> tokens) {
        if (buffer.length() > 0) {
            tokens.add(buffer.toString());
            buffer.setLength(0);
        }
    }

    private static void flushCjk(StringBuilder buffer, List<String> tokens) {
        int len = buffer.length();
        if (len == 0) {
            return;
        }
        if (len == 1) {
            tokens.add(buffer.toString());
        } else {
            for (int i = 0; i + 1 < len; i++) {
                tokens.add(buffer.substring(i, i + 2));
            }
        }
        buffer.setLength(0);
    }
}
