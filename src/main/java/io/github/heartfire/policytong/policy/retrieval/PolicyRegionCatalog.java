package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 知识库已收录地区的字典，定期从元数据刷新，用于从自由文本中识别地区名称。 */
@Component
public class PolicyRegionCatalog {
    private static final long REFRESH_NANOS = TimeUnit.MINUTES.toNanos(5);
    private final PolicyCorpusRepository repository;
    private volatile Set<String> regions = Set.of();
    private volatile long loadedAt;

    public PolicyRegionCatalog(PolicyCorpusRepository repository) {
        this.repository = repository;
    }

    public Set<String> regions() {
        long now = System.nanoTime();
        if (loadedAt == 0 || now - loadedAt > REFRESH_NANOS) refresh();
        return regions;
    }

    private synchronized void refresh() {
        long now = System.nanoTime();
        if (loadedAt != 0 && now - loadedAt <= REFRESH_NANOS) return;
        try {
            var loaded = repository.distinctRegions();
            if (loaded != null && !loaded.isEmpty()) regions = Set.copyOf(loaded);
        } catch (Exception ignored) {
            // 地区字典读取失败时保留旧值或空集合，由后缀解析兜底
        }
        loadedAt = now;
    }
}
