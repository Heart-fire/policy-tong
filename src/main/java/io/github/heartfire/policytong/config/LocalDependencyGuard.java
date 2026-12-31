package io.github.heartfire.policytong.config;

import java.net.URI;
import java.util.Set;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Profiles;

/** 本地启动时在创建连接池和运行迁移前检查数据服务地址。 */
public final class LocalDependencyGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "[::1]", "::1");

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var env = context.getEnvironment();
        if (!env.acceptsProfiles(Profiles.of("policy-local | (local & !docker & !prod)"))) return;

        requirePostgres(env.getProperty("spring.datasource.url"), "spring.datasource.url");
        String hikariUrl = env.getProperty("spring.datasource.hikari.jdbc-url");
        if (present(hikariUrl)) requirePostgres(hikariUrl, "spring.datasource.hikari.jdbc-url");
        require(!present(env.getProperty("spring.datasource.jndi-name")), "spring.datasource.jndi-name");

        String redisUrl = env.getProperty("spring.data.redis.url");
        if (present(redisUrl)) requireUri(redisUrl, Set.of("redis", "rediss"), "spring.data.redis.url");
        require(loopback(env.getProperty("spring.data.redis.host", "localhost")), "spring.data.redis.host");
        require(!present(env.getProperty("spring.data.redis.sentinel.master")), "spring.data.redis.sentinel.master");
        require(!hasNodes(env, "spring.data.redis.sentinel.nodes"), "spring.data.redis.sentinel.nodes");
        require(!hasNodes(env, "spring.data.redis.cluster.nodes"), "spring.data.redis.cluster.nodes");

        requireUri(env.getProperty("policy.storage.minio-endpoint", "http://127.0.0.1:9000"),
                Set.of("http", "https"), "policy.storage.minio-endpoint");
        String minioEndpoint = env.getProperty("MINIO_ENDPOINT");
        if (present(minioEndpoint)) requireUri(minioEndpoint, Set.of("http", "https"), "MINIO_ENDPOINT");
    }

    private static boolean hasNodes(org.springframework.core.env.Environment env, String property) {
        return org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind(property, org.springframework.boot.context.properties.bind.Bindable.listOf(String.class))
                .orElseGet(java.util.List::of).stream().anyMatch(LocalDependencyGuard::present);
    }

    private static void requirePostgres(String url, String property) {
        require(url != null && url.startsWith("jdbc:postgresql://"), property);
        requireUri(url.substring("jdbc:".length()), Set.of("postgresql"), property);
    }

    private static void requireUri(String value, Set<String> schemes, String property) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ignored) {
            throw rejected(property);
        }
        require(uri.getScheme() != null && schemes.contains(uri.getScheme()) && loopback(uri.getHost()), property);
    }

    private static boolean loopback(String host) {
        return host != null && LOOPBACK.contains(host.toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static void require(boolean safe, String property) {
        if (!safe) throw rejected(property);
    }

    private static IllegalStateException rejected(String property) {
        return new IllegalStateException("本地启动已拒绝：" + property + " 仅允许本机环回地址。");
    }
}
