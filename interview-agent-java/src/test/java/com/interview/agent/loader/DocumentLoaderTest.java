package com.interview.agent.loader;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上传文件名的安全处理与临时文件隔离测试。
 *
 * <p>两个真实问题：
 * <ul>
 *   <li>文件名来自客户端，旧实现直接拼进临时路径 —— {@code ..\..\x} 可以写到临时目录之外；</li>
 *   <li>同名文件用同一个临时路径 —— 并发上传会互相覆盖，甚至删掉对方正在读的文件。</li>
 * </ul>
 */
class DocumentLoaderTest {

    @Test
    @DisplayName("文件名里的目录部分被剥掉，不能穿越到临时目录之外")
    void stripsDirectoryTraversal() {
        assertEquals("passwd", DocumentLoader.safeFileName("../../etc/passwd"));
        assertEquals("evil.pdf", DocumentLoader.safeFileName("..\\..\\Windows\\evil.pdf"));
        assertEquals("x.txt", DocumentLoader.safeFileName("/absolute/path/x.txt"));
        assertEquals("upload", DocumentLoader.safeFileName(".."));
        assertEquals("upload", DocumentLoader.safeFileName("."));
        assertEquals("upload", DocumentLoader.safeFileName("   "));
        assertEquals("upload", DocumentLoader.safeFileName(null));
    }

    @Test
    @DisplayName("非法字符被替换，中文与常见字符保留")
    void keepsSafeCharacters() {
        assertEquals("简历_张明.pdf", DocumentLoader.safeFileName("简历_张明.pdf"));
        // 冒号、星号等 Windows 非法字符统一替换成下划线
        assertEquals("a_b_c.txt", DocumentLoader.safeFileName("a:b*c.txt"));
        assertFalse(DocumentLoader.safeFileName("../../x").contains(".."));
    }

    @Test
    @DisplayName("超长文件名被截断但保留扩展名")
    void truncatesButKeepsExtension() {
        String longName = "a".repeat(200) + ".pdf";
        String safe = DocumentLoader.safeFileName(longName);
        assertTrue(safe.length() <= 80, "实际长度: " + safe.length());
        assertTrue(safe.endsWith(".pdf"), "扩展名要保留，解析器靠它分派：" + safe);
    }

    @Test
    @DisplayName("同名文件生成不同临时路径，避免并发互相覆盖")
    void tempFilesAreUnique() throws Exception {
        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
        Path a = DocumentLoader.writeTempFile("same.md", data);
        Path b = DocumentLoader.writeTempFile("same.md", data);
        try {
            assertNotEquals(a, b, "同名上传必须落到不同临时文件，否则并发会读到对方内容");
            assertTrue(Files.exists(a));
            assertTrue(Files.exists(b));
            assertEquals("hello", Files.readString(a));
        } finally {
            Files.deleteIfExists(a);
            Files.deleteIfExists(b);
        }
    }

    @Test
    @DisplayName("临时文件保留原扩展名，PDF/DOCX 才能被正确分派")
    void tempFileKeepsExtension() throws Exception {
        Path pdf = DocumentLoader.writeTempFile("题库.pdf", new byte[]{1, 2, 3});
        Path unknown = DocumentLoader.writeTempFile("noext", new byte[]{1});
        try {
            assertTrue(pdf.getFileName().toString().endsWith(".pdf"), "实际: " + pdf);
            assertTrue(unknown.getFileName().toString().endsWith(".txt"), "无扩展名时按文本处理，实际: " + unknown);
        } finally {
            Files.deleteIfExists(pdf);
            Files.deleteIfExists(unknown);
        }
    }

    @Test
    @DisplayName("非法 base64 与超大文件被拒绝，不至于把堆打满")
    void rejectsBadInput() {
        DocumentLoader loader = new DocumentLoader(null, null);

        assertThrows(java.io.IOException.class, () -> loader.parseBase64File("a.txt", "!!!not-base64!!!"));

        // 构造一个超过 20MB 的 payload（压缩后仍是合法 base64）
        byte[] big = new byte[DocumentLoader.MAX_FILE_BYTES + 1];
        String bigBase64 = Base64.getEncoder().encodeToString(big);
        java.io.IOException e = assertThrows(java.io.IOException.class,
                () -> loader.parseBase64File("big.txt", bigBase64));
        assertTrue(e.getMessage().contains("过大"), "实际: " + e.getMessage());
    }
}
