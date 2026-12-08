package com.interview.agent.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BM25Manager} 的按文件索引管理测试。
 * <p>
 * 核心回归：重传同名文件时必须**替换**该文件的旧题而不是追加，
 * 否则 BM25 里会留下「幽灵题」（Milvus 已删、BM25 还在），且重启后索引会静默变空。
 */
class BM25ManagerTest {

    private static RagDocument doc(String id, String sourceFile) {
        // 用同一段正文，保证「能不能被检索到」只取决于文档在不在索引里，而不是 token 是否命中
        return RagDocument.builder()
                .id(id)
                .content("死锁 排查 死锁 排查")
                .sourceFile(sourceFile)
                .build();
    }

    private static List<RagDocument> docs(String... ids) {
        return java.util.Arrays.stream(ids)
                .map(id -> doc(id, null))
                .toList();
    }

    @Nested
    @DisplayName("按来源文件替换")
    class ReplaceSourceFile {

        @Test
        @DisplayName("重传同名文件后旧题不再出现在检索结果里（幽灵题回归）")
        void replacesOldFileInsteadOfAppending() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(
                    doc("old-1", "go.md"), doc("old-2", "go.md")));
            assertEquals(2, manager.documentCount("u1"));

            manager.replaceSourceFile("u1", "go.md", List.of(
                    doc("new-1", "go.md"), doc("new-2", "go.md"), doc("new-3", "go.md")));

            assertEquals(3, manager.documentCount("u1"), "同名文件应被整体替换，而不是 2+3=5");
            List<RagDocument> hits = manager.retrieve("u1", "死锁");
            assertTrue(hits.stream().noneMatch(d -> d.getId().startsWith("old-")),
                    "旧题的 id 不应再出现在检索结果里");
            assertTrue(hits.stream().anyMatch(d -> d.getId().startsWith("new-")));
        }

        @Test
        @DisplayName("不同来源文件互不影响")
        void keepsOtherFiles() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md")));
            manager.replaceSourceFile("u1", "redis.md", List.of(doc("redis-1", "redis.md")));

            assertEquals(2, manager.documentCount("u1"));
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-2", "go.md")));

            assertEquals(2, manager.documentCount("u1"), "替换 go.md 不应动 redis.md");
        }

        @Test
        @DisplayName("不同用户之间索引隔离")
        void isolatesUsers() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("alice", "go.md", List.of(doc("a-1", "go.md")));
            manager.replaceSourceFile("bob", "go.md", List.of(doc("b-1", "go.md"), doc("b-2", "go.md")));

            assertEquals(1, manager.documentCount("alice"));
            assertEquals(2, manager.documentCount("bob"));
            assertTrue(manager.retrieve("alice", "死锁").stream().allMatch(d -> d.getId().startsWith("a-")));
        }

        @Test
        @DisplayName("sourceFile 为 null/空时归入 __default__ 分片，互不干扰")
        void nullSourceFileFallsBackToDefaultBucket() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", null, List.of(doc("n-1", null)));
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md")));

            assertEquals(2, manager.documentCount("u1"));
            // 再替换 default 分片，不应影响 go.md
            manager.replaceSourceFile("u1", "", List.of(doc("n-2", "")));
            assertEquals(2, manager.documentCount("u1"));
        }
    }

    @Nested
    @DisplayName("按来源文件删除")
    class DeleteBySourceFile {

        @Test
        @DisplayName("删除文件后该文件的题不再可检索，返回删除条数")
        void deletesOnlyThatFile() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md"), doc("go-2", "go.md")));
            manager.replaceSourceFile("u1", "redis.md", List.of(doc("r-1", "redis.md")));

            int removed = manager.deleteBySourceFile("u1", "go.md");

            assertEquals(2, removed);
            assertEquals(1, manager.documentCount("u1"));
            List<RagDocument> hits = manager.retrieve("u1", "死锁");
            assertEquals(1, hits.size());
            assertEquals("r-1", hits.get(0).getId());
        }

        @Test
        @DisplayName("删除不存在的文件返回 0，不影响其它数据")
        void deletingUnknownFileIsNoOp() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md")));

            assertEquals(0, manager.deleteBySourceFile("u1", "nope.md"));
            assertEquals(0, manager.deleteBySourceFile("ghost-user", "go.md"));
            assertEquals(1, manager.documentCount("u1"));
        }

        @Test
        @DisplayName("把一个用户的文件全删完后检索返回空列表")
        void deletingLastFileLeavesEmptyIndex() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md")));
            manager.deleteBySourceFile("u1", "go.md");

            assertEquals(0, manager.documentCount("u1"));
            assertTrue(manager.retrieve("u1", "死锁").isEmpty());
        }
    }

    @Nested
    @DisplayName("全量与生命周期")
    class Lifecycle {

        @Test
        @DisplayName("replaceDocuments 覆盖用户全部题库")
        void replaceDocumentsReplacesEverything() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md")));
            manager.replaceDocuments("u1", List.of(doc("x-1", "a.md"), doc("x-2", "b.md")));

            assertEquals(2, manager.documentCount("u1"));
            assertTrue(manager.retrieve("u1", "死锁").stream().allMatch(d -> d.getId().startsWith("x-")));
        }

        @Test
        @DisplayName("deleteByUserID 清掉该用户索引")
        void deleteByUserId() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "go.md", List.of(doc("go-1", "go.md")));
            manager.deleteByUserID("u1");

            assertEquals(0, manager.documentCount("u1"));
            assertTrue(manager.retrieve("u1", "死锁").isEmpty());
        }

        @Test
        @DisplayName("从未建过索引的用户检索返回空列表而不是 null")
        void unknownUserReturnsEmpty() {
            BM25Manager manager = new BM25Manager();
            List<RagDocument> hits = manager.retrieve("nobody", "死锁");
            assertTrue(hits.isEmpty());
            assertNotNull(hits);
            assertEquals(0, manager.userCount());
        }

        @Test
        @DisplayName("appendDocuments 保留旧数据（仅用于兼容，上传路径已改为 replaceSourceFile）")
        @SuppressWarnings("deprecation")
        void appendKeepsOldData() {
            BM25Manager manager = new BM25Manager();
            manager.replaceSourceFile("u1", "a.md", List.of(doc("a-1", "a.md")));
            manager.appendDocuments("u1", List.of(doc("b-1", "b.md")));
            assertEquals(2, manager.documentCount("u1"));
        }
    }

    @Nested
    @DisplayName("启动重建")
    class StartupRebuild {

        @Test
        @DisplayName("从 Milvus 扫用户并重建索引")
        void rebuildsFromMilvus() {
            MilvusStore milvus = mock(MilvusStore.class);
            BM25Manager manager = new BM25Manager();
            BM25StartupRebuilder rebuilder = new BM25StartupRebuilder(milvus, manager);

            when(milvus.distinctUserIds()).thenReturn(java.util.Set.of("alice", "bob"));
            when(milvus.queryByUser("alice")).thenReturn(List.of(doc("a-1", "go.md")));
            when(milvus.queryByUser("bob")).thenReturn(List.of(doc("b-1", "redis.md"), doc("b-2", "redis.md")));

            int users = rebuilder.rebuildAll();

            assertEquals(2, users);
            assertEquals(1, manager.documentCount("alice"));
            assertEquals(2, manager.documentCount("bob"));
            assertFalse(manager.retrieve("alice", "死锁").isEmpty());
        }

        @Test
        @DisplayName("单个用户查询失败不影响其他用户")
        void oneFailingUserDoesNotStopOthers() {
            MilvusStore milvus = mock(MilvusStore.class);
            BM25Manager manager = new BM25Manager();
            BM25StartupRebuilder rebuilder = new BM25StartupRebuilder(milvus, manager);

            when(milvus.distinctUserIds()).thenReturn(java.util.Set.of("bad", "good"));
            when(milvus.queryByUser("bad")).thenThrow(new RuntimeException("milvus down"));
            when(milvus.queryByUser("good")).thenReturn(List.of(doc("g-1", "go.md")));

            int users = rebuilder.rebuildAll();

            assertEquals(1, users);
            assertEquals(0, manager.documentCount("bad"));
            assertEquals(1, manager.documentCount("good"));
        }

        @Test
        @DisplayName("Milvus 整体不可用时只记日志、不抛异常、不建任何索引")
        void milvusUnavailableIsSwallowed() {
            MilvusStore milvus = mock(MilvusStore.class);
            BM25Manager manager = new BM25Manager();
            BM25StartupRebuilder rebuilder = new BM25StartupRebuilder(milvus, manager);

            when(milvus.distinctUserIds()).thenThrow(new RuntimeException("connection refused"));

            assertEquals(0, rebuilder.rebuildAll());
            assertEquals(0, manager.userCount());
            verify(milvus, never()).queryByUser(anyString());
        }
    }
}
