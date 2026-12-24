package io.github.heartfire.policytong.policy.observability;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.github.heartfire.policytong.policy.runtime.RedisRunGate;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 运行态快照：当前运行/排队数量与 Hikari 连接池指标；读失败不阻断管理接口。 */
@Component
public final class RuntimeObservabilityService {
    private final StringRedisTemplate redis;
    private final RedisRunGate gate;
    private final DataSource dataSource;

    public RuntimeObservabilityService(StringRedisTemplate redis, RedisRunGate gate, DataSource dataSource) {
        this.redis = redis;
        this.gate = gate;
        this.dataSource = dataSource;
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeRuns", zcard(gate.prefix() + ":active"));
        out.put("queuedRuns", zcard(gate.prefix() + ":queue"));
        out.put("maxConcurrentRuns", gate.maxRuns());
        out.put("maxQueuedRuns", gate.maxQueuedRuns());
        out.put("hikari", hikariSnapshot());
        out.put("modelCooldowns", modelCooldowns());
        out.put("collectedAt", Instant.now().toString());
        return out;
    }

    private List<Map<String, Object>> modelCooldowns() {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions()
                .match("policy:model:cooldown:*").count(50).build())) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                String reason = redis.opsForValue().get(key);
                Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("model", key.substring("policy:model:cooldown:".length()));
                row.put("reason", reason == null ? "" : reason);
                row.put("retryAfterSeconds", ttl == null || ttl < 0 ? 0 : ttl);
                rows.add(row);
            }
        } catch (RuntimeException ignored) { }
        return rows;
    }

    private long zcard(String key) {
        try {
            Long value = redis.opsForZSet().zCard(key);
            return value == null ? 0L : value;
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    private Map<String, Object> hikariSnapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        HikariDataSource hikari = null;
        if (dataSource instanceof HikariDataSource direct) {
            hikari = direct;
        } else if (dataSource != null) {
            try {
                if (dataSource.isWrapperFor(HikariDataSource.class)) hikari = dataSource.unwrap(HikariDataSource.class);
            } catch (Exception ignored) { }
        }
        if (hikari == null) {
            out.put("available", false);
            return out;
        }
        out.put("available", true);
        out.put("maxPoolSize", hikari.getMaximumPoolSize());
        HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
        if (pool == null) {
            out.put("running", false);
            return out;
        }
        out.put("running", true);
        out.put("activeConnections", pool.getActiveConnections());
        out.put("idleConnections", pool.getIdleConnections());
        out.put("totalConnections", pool.getTotalConnections());
        out.put("threadsAwaitingConnection", pool.getThreadsAwaitingConnection());
        // Hikari MXBean 不暴露 broken connection 计数；客户端观察到的连接断链计入 failures:db_connection_broken，并保留日志告警。
        out.put("brokenCountSource", "failures:db_connection_broken + Hikari 日志");
        return out;
    }
}
