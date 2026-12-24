package io.github.heartfire.policytong.policy.access;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
@EnableConfigurationProperties(AiAccessProperties.class)
public class AccessConfiguration {
    @Bean ClientIpResolver clientIpResolver(AiAccessProperties properties) {
        return new ClientIpResolver(properties.getTrustedProxies());
    }

    @Bean AccessSubjectResolver accessSubjectResolver(ClientIpResolver clientIpResolver) {
        return new AccessSubjectResolver(clientIpResolver);
    }

    @Bean PublicAiRateLimiter publicAiRateLimiter(StringRedisTemplate redis, AiAccessProperties properties,
                                                   AccessSubjectResolver subjects) {
        return new PublicAiRateLimiter(redis, properties, subjects);
    }
}
