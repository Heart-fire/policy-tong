package io.github.heartfire.policytong.crawler.storage;


import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/** 本地目录实现，供离线/单测使用；键规则与 MinIO 一致。 */
public final class LocalCrawlObjectStore implements CrawlObjectStore {
    private final Path root;

    public LocalCrawlObjectStore(Path root) throws IOException {
        Files.createDirectories(root);
        this.root = root.toRealPath();
    }

    @Override public String location() { return root.toString(); }

    @Override public boolean exists(String key) {
        try {
            return Files.isRegularFile(resolve(key));
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    @Override public byte[] get(String key) throws IOException {
        return Files.readAllBytes(resolve(key));
    }

    @Override public long size(String key) throws IOException {
        return Files.size(resolve(key));
    }

    @Override public void put(String key, byte[] bytes, String contentType) throws IOException {
        Path target = resolve(CrawlKeys.normalizeKey(key));
        Files.createDirectories(target.getParent());
        Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    @Override public void putStream(String key, InputStream input, long size, String contentType) throws IOException {
        if (input == null) throw new IOException("对象内容不能为空");
        Path target = resolve(CrawlKeys.normalizeKey(key));
        Files.createDirectories(target.getParent());
        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
        long actual = Files.size(target);
        if (size >= 0 && actual != size) {
            Files.deleteIfExists(target);
            throw new IOException("本地写入大小不一致：" + key);
        }
    }

    @Override public void verify(String key, String expectedSha256, long expectedSize) throws IOException {
        Path target = resolve(CrawlKeys.normalizeKey(key));
        if (!Files.isRegularFile(target)) throw new IOException("本地回读校验失败：对象不存在 " + key);
        long actualSize = Files.size(target);
        if (actualSize != expectedSize) throw new IOException("本地回读校验失败：大小不一致 " + key);
        String actualHash;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(target);
                 DigestInputStream digestIn = new DigestInputStream(in, digest)) {
                byte[] buffer = new byte[64 * 1024];
                while (digestIn.read(buffer) >= 0) {
                    // 仅用于推进摘要计算，不保留内容
                }
            }
            actualHash = HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("本地回读校验失败：缺少 SHA-256 算法", e);
        }
        if (expectedSha256 == null || !actualHash.equalsIgnoreCase(expectedSha256)) {
            throw new IOException("本地回读校验失败：内容哈希不一致 " + key);
        }
    }

    private Path resolve(String key) throws IOException {
        Path target = root.resolve(CrawlKeys.normalizeKey(key)).normalize();
        if (!target.startsWith(root)) throw new IOException("对象路径越界");
        return target;
    }
}
