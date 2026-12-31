package io.github.heartfire.policytong.crawler.manifest;

import io.github.heartfire.policytong.crawler.storage.CrawlObjectStore;

import java.io.IOException;

/** 抓取产物写入对象存储：raw 原件按内容哈希寻址，normalized 按来源/批次/条目存放。 */
public final class CrawlArtifacts {
    public record Stored(String key, String sha256, long size) { }

    private final CrawlObjectStore store;

    public CrawlArtifacts(CrawlObjectStore store) {
        this.store = store;
    }

    public static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Stored putRawPage(byte[] bytes) throws IOException {
        String hash = sha256(bytes);
        String key = "raw/pages/" + hash + ".html";
        if (!store.exists(key)) store.put(key, bytes, "text/html; charset=utf-8");
        store.verify(key, hash, bytes.length);
        return new Stored(key, hash, bytes.length);
    }

    public Stored putRawFile(byte[] bytes) throws IOException {
        String hash = sha256(bytes);
        String key = "raw/files/" + hash + ".bin";
        if (!store.exists(key)) store.put(key, bytes, "application/octet-stream");
        store.verify(key, hash, bytes.length);
        return new Stored(key, hash, bytes.length);
    }

    /** 从临时文件流式上传附件原件（不做回读校验）；同哈希对象已存在时跳过上传。 */
    public Stored uploadRawFile(java.nio.file.Path file, String sha256, long size, String contentType) throws IOException {
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("SHA-256 无效");
        String key = "raw/files/" + sha256 + ".bin";
        if (!store.exists(key)) {
            try (java.io.InputStream in = java.nio.file.Files.newInputStream(file)) {
                store.putStream(key, in, size, contentType == null || contentType.isBlank()
                        ? "application/octet-stream" : contentType);
            }
        }
        return new Stored(key, sha256, size);
    }

    /** 回读校验已上传的附件对象（大小 + SHA-256），不一致抛 IOException。 */
    public void verifyRawFile(Stored stored) throws IOException {
        store.verify(stored.key(), stored.sha256(), stored.size());
    }

    /** 上传附件原件并回读校验；上传失败可重复调用（已存在则跳过上传），校验失败抛 IOException。 */
    public Stored putRawFile(java.nio.file.Path file, String sha256, long size, String contentType) throws IOException {
        Stored stored = uploadRawFile(file, sha256, size, contentType);
        verifyRawFile(stored);
        return stored;
    }

    public Stored putNormalizedHtml(String sourceId, String batchId, String itemId, byte[] bytes) throws IOException {
        return putNormalized(sourceId, batchId, itemId + ".html", bytes, "text/html; charset=utf-8");
    }

    public Stored putMarkdown(String sourceId, String batchId, String itemId, byte[] bytes) throws IOException {
        return putNormalized(sourceId, batchId, itemId + ".md", bytes, "text/markdown; charset=utf-8");
    }

    private Stored putNormalized(String sourceId, String batchId, String fileName, byte[] bytes, String contentType)
            throws IOException {
        String key = "normalized/" + safeSegment(sourceId) + "/" + safeSegment(batchId) + "/" + safeSegment(fileName);
        store.put(key, bytes, contentType);
        String hash = sha256(bytes);
        store.verify(key, hash, bytes.length);
        return new Stored(key, hash, bytes.length);
    }

    private static String safeSegment(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.-]{1,160}")) {
            throw new IllegalArgumentException("路径片段无效：" + value);
        }
        return value;
    }

}
