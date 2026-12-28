package io.github.heartfire.policytong.crawler.site;

import java.util.concurrent.ThreadLocalRandom;

/** 重试退避：指数增长 + ±20% 抖动，BLOCKED 加倍，上限 30 秒。 */
public final class RetryBackoff {
    private static final long MAX_DELAY_MS = 30_000;

    private RetryBackoff() { }

    public static long delayMs(int failedAttempt, SiteFetchException.ErrorType errorType, long baseMs) {
        long base = Math.max(baseMs, 100);
        long delay = base << Math.min(Math.max(0, failedAttempt - 1), 5);
        if (errorType == SiteFetchException.ErrorType.BLOCKED) delay *= 2;
        delay = Math.min(delay, MAX_DELAY_MS);
        double factor = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return Math.max(0, Math.round(delay * factor));
    }

    public static void sleep(int failedAttempt, SiteFetchException.ErrorType errorType, long baseMs)
            throws InterruptedException {
        long delay = delayMs(failedAttempt, errorType, baseMs);
        if (delay > 0) Thread.sleep(delay);
    }
}
