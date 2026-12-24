package io.github.heartfire.policytong.policy.observability;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.github.heartfire.policytong.policy.runtime.RedisRunGate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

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
        out.put("collectedAt", Instant.now().toString());
        return out;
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
