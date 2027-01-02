package io.github.heartfire.policytong.config;

import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.ResponseErrorHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 在保留 Spring AI 默认错误分类的前提下，把响应的 Retry-After 头带入异常消息，
 * 供知识库上传 Worker 计算下次可领取时间（重试退避）。
 */
@Configuration
public class RetryAwareHttpErrorHandlerConfiguration {
    @Bean
    @ConditionalOnMissingBean(ResponseErrorHandler.class)
    ResponseErrorHandler retryAwareResponseErrorHandler(SpringAiRetryProperties properties) {
        return new ResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) throws IOException {
                return response.getStatusCode().isError();
            }

            @Override
            public void handleError(ClientHttpResponse response) throws IOException {
                HttpStatusCode status = response.getStatusCode();
                if (!status.isError()) return;
                String body = StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
                if (body == null || body.isEmpty()) body = "No response body available";
                String message = "HTTP " + status.value() + " - " + body;
                String retryAfter = response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
                if (retryAfter != null && !retryAfter.isBlank()) {
                    message = message + " |Retry-After=" + retryAfter.trim();
                }
                if (properties.getOnHttpCodes().contains(status.value())) {
                    throw new TransientAiException(message);
                }
                if (!properties.isOnClientErrors() && status.is4xxClientError()) {
                    throw new NonTransientAiException(message);
                }
                if (properties.getExcludeOnHttpCodes() != null
                        && properties.getExcludeOnHttpCodes().contains(status.value())) {
                    throw new NonTransientAiException(message);
                }
                throw new TransientAiException(message);
            }
        };
    }
}
