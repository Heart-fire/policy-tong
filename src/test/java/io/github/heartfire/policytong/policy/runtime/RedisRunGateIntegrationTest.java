package io.github.heartfire.policytong.policy.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "POLICY_REDIS_TEST", matches = "true")
class RedisRunGateIntegrationTest {
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private String prefix;

    @BeforeEach void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv().getOrDefault("POLICY_LOCAL_REDIS_PORT", "56379")));
        factory.afterPropertiesSet(); factory.start();
        redis = new StringRedisTemplate(factory);
        prefix = "policy:{runtime-test-" + UUID.randomUUID() + "}";
    }
    @AfterEach void cleanup() {
        var keys = redis.keys(prefix + "*");
        if (keys != null && !keys.isEmpty()) redis.delete(keys);
        factory.destroy();
    }
    @Test void sameConversationIsExclusiveAndGlobalCapacityIsIndependent() {
        var gate = new RedisRunGate(redis, prefix, 2, Duration.ofSeconds(30));
        var first = gate.acquire("conversation-a");
        assertEquals("CONVERSATION_BUSY", assertThrows(RedisRunGate.Busy.class, () -> gate.acquire("conversation-a")).code());
        var second = gate.acquire("conversation-b");
        assertEquals("CAPACITY_REACHED", assertThrows(RedisRunGate.Busy.class, () -> gate.acquire("conversation-c")).code());
        gate.release(first, "COMPLETED");
        var third = gate.acquire("conversation-c");
        assertEquals("COMPLETED", redis.opsForHash().get(prefix + ":run:" + first.runId(), "status"));
        gate.release(second, "COMPLETED"); gate.release(third, "COMPLETED");
    }
    @Test void staleOwnerCannotReleaseANewerConversationLockOrRenew() {
        var gate = new RedisRunGate(redis, prefix, 1, Duration.ofSeconds(30));
        var old = gate.acquire("same");
        redis.delete(old.sessionKey());
        redis.opsForZSet().add(prefix + ":active", old.runId(), 0);
        var current = gate.acquire("same");
        assertFalse(gate.renew(old));
        gate.release(old, "CANCELLED");
        assertEquals(current.runId(), redis.opsForValue().get(current.sessionKey()));
        assertTrue(gate.renew(current));
        assertThrows(RedisRunGate.Busy.class, () -> gate.acquire("other"));
        gate.release(current, "COMPLETED");
    }
    @Test void concurrentAdmissionCannotExceedTheSharedLimit() throws Exception {
        var gate = new RedisRunGate(redis, prefix, 2, Duration.ofSeconds(30));
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Callable<RedisRunGate.Lease>> calls = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                int number = i;
                calls.add(() -> { try { return gate.acquire("chat-" + number); } catch (RedisRunGate.Busy ignored) { return null; } });
            }
            var leases = new ArrayList<RedisRunGate.Lease>();
            for (var future : pool.invokeAll(calls)) if (future.get() != null) leases.add(future.get());
            assertEquals(2, leases.size());
            for (var lease : leases) gate.release(lease, "COMPLETED");
        }
    }
    @Test void realCoordinatorReleasesAfterSuccessAndRecordsTimedOutRuns() throws Exception {
        var gate = new RedisRunGate(redis, prefix, 1, Duration.ofSeconds(30));
        var coordinator = new SseRunCoordinator(gate, 2);
        try {
            CountDownLatch running = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            coordinator.open("coordinator-chat", Duration.ofSeconds(10), context -> {
                running.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                context.checkActive(); return "COMPLETED";
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            assertThrows(RedisRunGate.Busy.class, () -> gate.acquire("coordinator-chat"));
            release.countDown();
            awaitStatus("COMPLETED");
            coordinator.open("timeout-chat", Duration.ofMillis(100), context -> {
                try { Thread.sleep(10_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                context.checkActive(); return "COMPLETED";
            });
            awaitStatus("TIMED_OUT");
            var next = gate.acquire("timeout-chat"); gate.release(next, "COMPLETED");
        } finally { coordinator.close(); }
    }
    private void awaitStatus(String status) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            for (String key : redis.keys(prefix + ":run:*")) {
                if (status.equals(redis.opsForHash().get(key, "status"))) return;
            }
            Thread.sleep(20);
        }
        fail("Missing runtime state: " + status);
    }

    @Test void actualPolicyControllerStreamsSourcesAndDoneThroughTheRedisControlledRoute() throws Exception {
        var gate = new RedisRunGate(redis, prefix, 1, Duration.ofSeconds(30));
        var coordinator = new SseRunCoordinator(gate, 2);
        try {
            var app = org.mockito.Mockito.mock(io.github.heartfire.policytong.app.PolicyApp.class);
            var model = org.mockito.Mockito.mock(org.springframework.ai.chat.model.ChatModel.class);
            org.mockito.Mockito.when(app.streamAnswer(org.mockito.ArgumentMatchers.eq("question"), org.mockito.ArgumentMatchers.startsWith("guest:"),
                    org.mockito.ArgumentMatchers.eq(model), org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.memory.ChatMemory.class),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any())).thenReturn(reactor.core.publisher.Flux.just(
                    new io.github.heartfire.policytong.app.PolicyApp.StreamEvent("sources", java.util.List.of(java.util.Map.of("id", "E1"))),
                    new io.github.heartfire.policytong.app.PolicyApp.StreamEvent(null, "answer [E1]")));
            var provider = new org.springframework.beans.factory.support.StaticListableBeanFactory()
                    .getBeanProvider(io.github.heartfire.policytong.security.guard.InputGuard.class);
            var registry = org.mockito.Mockito.mock(io.github.heartfire.policytong.config.ChatModelRegistry.class);
            org.mockito.Mockito.when(registry.resolve(org.mockito.ArgumentMatchers.isNull())).thenReturn(
                    new io.github.heartfire.policytong.config.ChatModelRegistry.Resolved("deepseek-flash", model, null));
            var controller = new io.github.heartfire.policytong.controller.PolicyController(app, coordinator, registry, org.mockito.Mockito.mock(io.github.heartfire.policytong.config.WritingTypeCatalog.class), org.mockito.Mockito.mock(io.github.heartfire.policytong.policy.chat.PolicyChatService.class), provider);
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
            var initial = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/ai/policy_app/chat/sse").param("message", "question").param("chatId", "mvc-chat"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
            initial.getAsyncResult(5_000);
            String body = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(initial))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn()
                    .getResponse().getContentAsString();
            assertTrue(body.contains("event:sources"));
            assertTrue(body.contains("answer [E1]"));
            assertTrue(body.contains("[DONE]"));
            awaitStatus("COMPLETED");
            var another = gate.acquire("mvc-chat"); gate.release(another, "COMPLETED");
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/ai/policy_app/chat/sse").param("message", " "))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        } finally { coordinator.close(); }
    }

    @Test void generationTimeoutEmitsExplicitDoneStatusAndKeepsPartialText() throws Exception {
        var gate = new RedisRunGate(redis, prefix, 2, Duration.ofSeconds(30));
        var coordinator = new SseRunCoordinator(gate, 2);
        try {
            var app = org.mockito.Mockito.mock(io.github.heartfire.policytong.app.PolicyApp.class);
            var model = org.mockito.Mockito.mock(org.springframework.ai.chat.model.ChatModel.class);
            var partial = reactor.core.publisher.Flux.just(
                    new io.github.heartfire.policytong.app.PolicyApp.StreamEvent("sources", java.util.List.of(java.util.Map.of("id", "E1"))),
                    new io.github.heartfire.policytong.app.PolicyApp.StreamEvent(null, "partial answer kept."))
                    .concatWith(reactor.core.publisher.Flux.error(new io.github.heartfire.policytong.app.PolicyApp.GenerationTimeoutException(
                            "IDLE_TIMEOUT", new RuntimeException("timeout"))));
            var empty = reactor.core.publisher.Flux.<io.github.heartfire.policytong.app.PolicyApp.StreamEvent>error(
                    new io.github.heartfire.policytong.app.PolicyApp.GenerationTimeoutException(
                            "FIRST_CHUNK_TIMEOUT", new RuntimeException("timeout")));
            org.mockito.Mockito.when(app.streamAnswer(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.eq(model), org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.memory.ChatMemory.class),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any())).thenReturn(partial, empty);
            var provider = new org.springframework.beans.factory.support.StaticListableBeanFactory()
                    .getBeanProvider(io.github.heartfire.policytong.security.guard.InputGuard.class);
            var registry = org.mockito.Mockito.mock(io.github.heartfire.policytong.config.ChatModelRegistry.class);
            org.mockito.Mockito.when(registry.resolve(org.mockito.ArgumentMatchers.isNull())).thenReturn(
                    new io.github.heartfire.policytong.config.ChatModelRegistry.Resolved("deepseek-flash", model, null));
            var controller = new io.github.heartfire.policytong.controller.PolicyController(app, coordinator, registry,
                    org.mockito.Mockito.mock(io.github.heartfire.policytong.config.WritingTypeCatalog.class),
                    org.mockito.Mockito.mock(io.github.heartfire.policytong.policy.chat.PolicyChatService.class), provider);
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();

            var initial = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/ai/policy_app/chat/sse").param("message", "question").param("chatId", "partial-chat"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
            initial.getAsyncResult(5_000);
            String body = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(initial)).andReturn()
                    .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(body.contains("partial answer kept."), body);
            assertTrue(body.contains("\"status\":\"INCOMPLETE\""), body);
            assertTrue(body.contains("IDLE_TIMEOUT"), body);
            awaitStatus("INCOMPLETE");

            var second = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/ai/policy_app/chat/sse").param("message", "question").param("chatId", "empty-chat"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
            second.getAsyncResult(5_000);
            String secondBody = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(second)).andReturn()
                    .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(secondBody.contains("\"status\":\"TIMED_OUT\""), secondBody);
            awaitStatus("TIMED_OUT");
        } finally { coordinator.close(); }
    }
}
