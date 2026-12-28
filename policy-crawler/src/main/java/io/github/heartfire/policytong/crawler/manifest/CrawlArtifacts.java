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
        return new Stored(key, hash, bytes.length);
    }

    public Stored putRawFile(byte[] bytes) throws IOException {
        String hash = sha256(bytes);
        String key = "raw/files/" + hash + ".bin";
        if (!store.exists(key)) store.put(key, bytes, "application/octet-stream");
        return new Stored(key, hash, bytes.length);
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
        return new Stored(key, sha256(bytes), bytes.length);
    }

    private static String safeSegment(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.-]{1,160}")) {
            throw new IllegalArgumentException("路径片段无效：" + value);
        }
        return value;
    }

}
