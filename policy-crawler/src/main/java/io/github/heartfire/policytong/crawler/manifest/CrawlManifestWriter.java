package io.github.heartfire.policytong.crawler.manifest;

/** 批次清单逻辑路径：清单已改为写 t_capture_manifest* 数据库表，这里仅保留逻辑 key 规则。 */
public final class CrawlManifestWriter {
    public String manifestKey(String sourceId, String batchId) {
        return "capture/" + segment(sourceId) + "/" + segment(batchId) + "/manifest.jsonl";
    }

    private static String segment(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("来源或批次标识不符合要求：" + value);
        }
        return value;
    }
}
