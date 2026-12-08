package com.interview.agent.loader;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * 文档加载器：根据文件扩展名自动选择解析器
 * 支持 PDF / TXT / DOCX / Markdown
 */
@Slf4j
@Component
public class DocumentLoader {

    private final PdfLoader pdfLoader;
    private final DocxLoader docxLoader;

    public DocumentLoader(PdfLoader pdfLoader, DocxLoader docxLoader) {
        this.pdfLoader = pdfLoader;
        this.docxLoader = docxLoader;
    }

    /**
     * 根据文件扩展名自动选择解析器，返回纯文本内容
     */
    public String loadFile(String path) throws IOException {
        Path filePath = Path.of(path);
        if (!Files.exists(filePath)) {
            throw new IOException("loader: 文件不存在: " + path);
        }

        String ext = getExtension(path).toLowerCase();
        return switch (ext) {
            case ".txt", ".md", ".markdown" -> loadText(filePath);
            case ".pdf" -> pdfLoader.loadPDF(path);
            case ".docx" -> docxLoader.loadDOCX(path);
            case ".doc" -> throw new IOException("loader: 不支持 .doc 格式（Word 97-2003），请转换为 .docx");
            default -> loadText(filePath); // 尝试当纯文本读取
        };
    }

    /**
     * 解码 base64 文件并提取文本。
     *
     * <p>两个必须处理的点：
     * <ul>
     *   <li><b>文件名来自客户端</b>：旧实现直接拼成 {@code tmpdir/ia-upload-<filename>}，
     *       文件名里写 {@code ..\..\x} 就能把文件写到临时目录之外（任意文件写）；</li>
     *   <li><b>并发会互相覆盖</b>：同名文件用同一个临时路径，两个用户（或同一用户开两个页签）
     *       同时上传时，一个可能读到另一个的内容，{@code finally} 里还会删掉对方的文件。</li>
     * </ul>
     * 现在先清洗文件名（只留基名与安全字符），再用 {@link Files#createTempFile} 生成唯一路径。
     * 另外限制解码后大小，避免一条消息把堆打满。
     */
    public String parseBase64File(String filename, String base64Data) throws IOException {
        byte[] data;
        try {
            data = Base64.getDecoder().decode(base64Data);
        } catch (IllegalArgumentException e) {
            throw new IOException("loader: 文件内容不是合法的 base64");
        }
        if (data.length > MAX_FILE_BYTES) {
            throw new IOException("loader: 文件过大（" + (data.length / 1024 / 1024) + "MB），上限 "
                    + (MAX_FILE_BYTES / 1024 / 1024) + "MB");
        }

        Path tmpPath = writeTempFile(safeFileName(filename), data);
        try {
            return loadFile(tmpPath.toString());
        } finally {
            Files.deleteIfExists(tmpPath);
        }
    }

    /** 单个上传文件的大小上限。 */
    static final int MAX_FILE_BYTES = 20 * 1024 * 1024;

    /**
     * 把客户端文件名清洗成安全的基名：去掉目录部分与路径分隔符，只保留
     * 字母、数字、点、下划线、短横线与中文，并限制长度。
     * <p>包级可见，便于单测覆盖路径穿越。
     */
    static String safeFileName(String filename) {
        if (filename == null || filename.isBlank()) {
            return "upload";
        }
        String base = filename.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        base = base.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fff]", "_");
        // 去掉开头的点：避免 "." / ".." / 隐藏文件这类名字
        base = base.replaceAll("^\\.+", "");
        if (base.isBlank()) {
            return "upload";
        }
        if (base.length() > 80) {
            base = base.substring(base.length() - 80, base.length());
        }
        return base;
    }

    /** 生成唯一临时文件并写入；后缀沿用原扩展名，解析器才能按扩展名分派。 */
    static Path writeTempFile(String safeName, byte[] data) throws IOException {
        String suffix = tempSuffix(safeName);
        Path tmp = Files.createTempFile("ia-upload-", suffix);
        Files.write(tmp, data);
        return tmp;
    }

    private static String tempSuffix(String safeName) {
        int dot = safeName.lastIndexOf('.');
        if (dot <= 0 || dot == safeName.length() - 1) {
            return ".txt";
        }
        String ext = safeName.substring(dot).toLowerCase(java.util.Locale.ROOT);
        return ext.matches("\\.[a-z0-9]{1,8}") ? ext : ".txt";
    }

    /**
     * 读取纯文本文件
     */
    private String loadText(Path path) throws IOException {
        String content = Files.readString(path).trim();
        if (content.isEmpty()) {
            throw new IOException("loader: 文件内容为空: " + path);
        }
        return content;
    }

    /**
     * 判断输入是否是 URL
     */
    public static boolean isURL(String s) {
        if (s == null) return false;
        s = s.trim();
        return s.startsWith("http://") || s.startsWith("https://");
    }

    /**
     * 判断输入是否是文件路径
     */
    public static boolean isFilePath(String s) {
        if (s == null || s.trim().isEmpty()) return false;
        s = s.trim();
        if (s.startsWith("/") || s.startsWith("./") || s.startsWith("~/")) {
            return true;
        }
        String lower = s.toLowerCase();
        return lower.endsWith(".pdf") || lower.endsWith(".docx")
                || lower.endsWith(".txt") || lower.endsWith(".md");
    }

    private String getExtension(String path) {
        int dot = path.lastIndexOf('.');
        return dot >= 0 ? path.substring(dot) : "";
    }
}
