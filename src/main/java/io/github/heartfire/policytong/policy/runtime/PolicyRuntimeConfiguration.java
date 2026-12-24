package io.github.heartfire.policytong.policy.runtime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

@Configuration
public class PolicyRuntimeConfiguration {
    @Bean
    RedisRunGate policyRunGate(StringRedisTemplate redis,
                              @Value("${policy.runtime.max-concurrent-runs:10}") int concurrency,
                              @Value("${policy.runtime.max-queued-runs:20}") int maxQueuedRuns,
                              @Value("${policy.runtime.lease-seconds:60}") long leaseSeconds) {
        return new RedisRunGate(redis, "policy:{runtime}", concurrency,
                Duration.ofSeconds(Math.max(1, leaseSeconds)), maxQueuedRuns);
    }

    @Bean
    SseRunCoordinator policyRunCoordinator(RedisRunGate gate,
                                           io.github.heartfire.policytong.policy.observability.RunMetricsRecorder metrics,
                                           @Value("${policy.runtime.local-threads:${policy.runtime.max-concurrent-runs:10}}") int localThreads,
                                           @Value("${policy.runtime.max-queue-wait-seconds:120}") long maxQueueWaitSeconds,
                                           @Value("${policy.runtime.queue-poll-interval-ms:200}") long queuePollIntervalMs) {
        if (localThreads < gate.maxRuns()) {
            throw new IllegalStateException("policy.runtime.local-threads(" + localThreads
                    + ") 不能小于 policy.runtime.max-concurrent-runs(" + gate.maxRuns() + ")");
        }
        return new SseRunCoordinator(gate, localThreads, metrics,
                Duration.ofSeconds(Math.max(0, maxQueueWaitSeconds)), Duration.ofMillis(Math.max(10, queuePollIntervalMs)));
    }
}
