package io.github.heartfire.policytong.crawler.storage;

import java.io.IOException;
import java.io.InputStream;

/** 抓取模块对象存储抽象：正文/附件/manifest 写入与审计读取。 */
public interface CrawlObjectStore {
    String location();

    boolean exists(String key) throws IOException;

    byte[] get(String key) throws IOException;

    long size(String key) throws IOException;

    void put(String key, byte[] bytes, String contentType) throws IOException;

    /** 流式写入，避免大文件整块进入内存；size 为预期字节数。 */
    void putStream(String key, InputStream input, long size, String contentType) throws IOException;

    /** 回读校验：核对对象大小与 SHA-256，不一致抛 IOException。 */
    void verify(String key, String expectedSha256, long expectedSize) throws IOException;
}
