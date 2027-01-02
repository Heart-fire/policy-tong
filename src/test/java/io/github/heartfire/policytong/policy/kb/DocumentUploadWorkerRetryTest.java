package io.github.heartfire.policytong.policy.kb;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Worker 重试退避：指数退避 + 抖动，以及 Retry-After（消息标记 / 响应头）优先。 */
class DocumentUploadWorkerRetryTest {
    @Test
    void exponentialBackoffWithJitterStaysInExpectedBand() {
        for (int i = 0; i < 100; i++) {
            long d1 = DocumentUploadWorker.retryDelay(null, 1).toMillis();
            long d2 = DocumentUploadWorker.retryDelay(null, 2).toMillis();
            long d3 = DocumentUploadWorker.retryDelay(null, 3).toMillis();
            assertTrue(d1 >= 800 && d1 <= 1200, "attempt1 delay=" + d1);
            assertTrue(d2 >= 1600 && d2 <= 2400, "attempt2 delay=" + d2);
            assertTrue(d3 >= 3200 && d3 <= 4800, "attempt3 delay=" + d3);
        }
    }

    @Test
    void retryAfterInMessageTakesPriority() {
        Duration delay = DocumentUploadWorker.retryDelay(
                new RuntimeException("HTTP 429 - rate limited |Retry-After=2"), 1);
        assertEquals(2000L, delay.toMillis());
    }

    @Test
    void retryAfterResponseHeaderTakesPriorityAndIsCapped() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "3");
        HttpClientErrorException tooMany = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS,
                "Too Many Requests", headers, "rate limited".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertEquals(3000L, DocumentUploadWorker.retryDelay(tooMany, 2).toMillis());

        HttpHeaders huge = new HttpHeaders();
        huge.set(HttpHeaders.RETRY_AFTER, "9999");
        HttpClientErrorException capped = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS,
                "Too Many Requests", huge, new byte[0], StandardCharsets.UTF_8);
        assertEquals(300_000L, DocumentUploadWorker.retryDelay(capped, 1).toMillis());
    }
}
