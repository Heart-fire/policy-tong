package io.github.heartfire.policytong.policy.model;

import io.github.heartfire.policytong.config.ChatModelRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.Flux;

@Component
public final class PolicyModelRouter {
    public enum Stage { REWRITE, RESEARCH, ANSWER }

    public record Route(ChatModel model, ChatOptions options, String id) {
        public Route {
            id = id == null ? "" : id;
        }
        public Route(ChatModel model, ChatOptions options) {
            this(model, options, options == null ? "" : options.getModel());
        }
    }

    @FunctionalInterface
    public interface Invocation<T> {
        T invoke(Route route) throws java.io.IOException;
    }

    private record Attempt(Route route, UpstreamCircuit circuit, UpstreamCircuit.Permit permit) { }

    private final ChatModelRegistry registry;
    private final ModelQuotaGuard quota;
    private final Map<Stage, String> standby;
    private final ConcurrentHashMap<String, UpstreamCircuit> circuits = new ConcurrentHashMap<>();
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(PolicyModelRouter.class);

    public PolicyModelRouter(ChatModelRegistry registry, ModelQuotaGuard quota,
                             @Value("${policy.model-routing.rewrite-standby:}") String rewrite,
                             @Value("${policy.model-routing.research-standby:}") String research,
                             @Value("${policy.model-routing.answer-standby:}") String answer) {
        this.registry = registry;
        this.quota = quota;
        this.standby = Map.of(Stage.REWRITE, configured(rewrite), Stage.RESEARCH, configured(research),
                Stage.ANSWER, configured(answer));
    }

    private String configured(String value) {
        return value == null || value.isBlank() ? "" : registry.resolve(value).id();
    }

    public Route standby(Stage stage, Route primary, Throwable error) {
        String id = standby.get(stage);
        if (id.isBlank() || id.equals(primary.id()) || !retryable(error)) return null;
        var selected = registry.resolve(id);
        if (selected.chatModel() == primary.model()) return null;
        log.info("policy.model.fallback stage={} primary={} standby={} cause={}", stage, primary.id(), id,
                error.getClass().getSimpleName());
        return new Route(selected.chatModel(), selected.options(), id);
    }

    public <T> T call(Route route, Invocation<T> invocation) throws java.io.IOException {
        var attempt = begin(route);
        try {
            T value = invocation.invoke(route);
            finish(attempt, null);
            return value;
        } catch (RuntimeException | java.io.IOException error) {
            Throwable comparable = finish(attempt, error);
            if (comparable instanceof RuntimeException runtime) throw runtime;
            throw error;
        }
    }

    public <T> Flux<T> stream(Route route, java.util.function.Supplier<Flux<T>> source) {
        return Flux.defer(() -> {
            var attempt = begin(route);
            return Flux.defer(source)
                    .doOnComplete(() -> finish(attempt, null))
                    .onErrorMap(error -> finish(attempt, error))
                    .doOnCancel(() -> attempt.circuit().finish(attempt.permit(), false, false));
        });
    }

    private Attempt begin(Route route) {
        var blocked = quota.precheck(route.id());
        if (blocked != null) throw blocked;
        var circuit = circuits.computeIfAbsent(route.id(), id -> new UpstreamCircuit(3, Duration.ofSeconds(30)));
        var permit = circuit.acquire();
        if (permit == null) throw new ModelCallException("MODEL_CIRCUIT_OPEN", "模型服务暂不可用，请稍后重试。", 30, null);
        return new Attempt(route, circuit, permit);
    }

    private Throwable finish(Attempt attempt, Throwable error) {
        if (error == null) {
            attempt.circuit().finish(attempt.permit(), true, false);
            return null;
        }
        Throwable mapped = quota.classify(attempt.route().id(), error);
        attempt.circuit().finish(attempt.permit(), false, retryable(mapped));
        return mapped;
    }

    public static boolean retryable(Throwable error) {
        if (error instanceof ModelCallException) return true;
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof TimeoutException || current instanceof java.io.IOException
                    || current instanceof org.springframework.web.client.ResourceAccessException
                    || current instanceof WebClientRequestException) return true;
            if (current instanceof WebClientResponseException response) {
                return retryableStatus(response.getStatusCode().value());
            }
            if (current instanceof org.springframework.web.client.RestClientResponseException response) {
                return retryableStatus(response.getStatusCode().value());
            }
            if (current == current.getCause()) break;
        }
        String message = error.getMessage();
        return message != null && (message.contains("模型调用超时") || message.matches("(?is).*(?:HTTP|status)\\s*[:=]?\\s*5\\d{2}.*"));
    }

    private static boolean retryableStatus(int status) {
        return status == 408 || status == 429 || status >= 500;
    }
}
