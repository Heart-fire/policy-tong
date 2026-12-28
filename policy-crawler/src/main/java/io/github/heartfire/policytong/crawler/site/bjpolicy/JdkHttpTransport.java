package io.github.heartfire.policytong.crawler.site.bjpolicy;

import io.github.heartfire.policytong.crawler.site.SiteFetchException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/** 站点 HTTP 访问：仅允许配置的官方域名，随机限速，正常 TLS 校验（不绕过证书）。 */
public final class JdkHttpTransport implements HttpTransport {
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36";

    private final Set<String> allowedHosts;
    private final long timeoutMs;
    private final HttpClient client;
    private final LongSupplier intervalMinMs;
    private final LongSupplier intervalMaxMs;
    private long lastRequestNanos;

    public JdkHttpTransport(Set<String> allowedHosts, long timeoutMs, LongSupplier intervalMinMs,
                            LongSupplier intervalMaxMs) {
        this(allowedHosts, timeoutMs, HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build(), intervalMinMs, intervalMaxMs);
    }

    public JdkHttpTransport(Set<String> allowedHosts, long timeoutMs, HttpClient client,
                            LongSupplier intervalMinMs, LongSupplier intervalMaxMs) {
        if (allowedHosts == null || allowedHosts.isEmpty()) throw new IllegalArgumentException("缺少允许访问的域名");
        this.allowedHosts = Set.copyOf(allowedHosts);
        this.timeoutMs = timeoutMs;
        this.client = client;
        this.intervalMinMs = intervalMinMs;
        this.intervalMaxMs = intervalMaxMs;
    }

    public JdkHttpTransport(BeijingConfig config) {
        this(Set.of(config.allowedHost()), config.timeoutMs(), config::intervalMinMs, config::intervalMaxMs);
    }

    public JdkHttpTransport(BeijingConfig config, HttpClient client) {
        this(Set.of(config.allowedHost()), config.timeoutMs(), client, config::intervalMinMs, config::intervalMaxMs);
    }

    public JdkHttpTransport(BeijingConfig config, HttpClient client, LongSupplier intervalMinMs, LongSupplier intervalMaxMs) {
        this(Set.of(config.allowedHost()), config.timeoutMs(), client, intervalMinMs, intervalMaxMs);
    }

    public JdkHttpTransport(BeijingConfig config, LongSupplier intervalMinMs, LongSupplier intervalMaxMs) {
        this(Set.of(config.allowedHost()), config.timeoutMs(), HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.timeoutMs()))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build(), intervalMinMs, intervalMaxMs);
    }

    @Override
    public synchronized HttpTransport.Response get(String url) throws IOException, InterruptedException {
        URI uri = validate(url);
        throttle();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .GET().build();
        return send(request);
    }

    @Override
    public synchronized HttpTransport.Response postForm(String url, String formBody)
            throws IOException, InterruptedException {
        URI uri = validate(url);
        throttle();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, text/javascript, */*; q=0.01")
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(formBody == null ? "" : formBody))
                .build();
        return send(request);
    }

    private HttpTransport.Response send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<byte[]> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw SiteFetchException.wrap("HTTP 请求 " + request.uri().getHost(), e);
        }
        String contentType = response.headers().firstValue("content-type").orElse("application/octet-stream");
        return new HttpTransport.Response(response.statusCode(), contentType, response.body());
    }

    private URI validate(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("URL 无效");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null
                || !"https".equalsIgnoreCase(uri.getScheme())
                || !allowedHosts.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("仅允许访问已配置的官方域名 HTTPS 地址：" + allowedHosts);
        }
        return uri;
    }

    private void throttle() throws InterruptedException {
        long min = Math.max(0, intervalMinMs.getAsLong());
        long max = Math.max(min, intervalMaxMs.getAsLong());
        long waitMs = min == max ? min : ThreadLocalRandom.current().nextLong(min, max + 1);
        long waitNanos = waitMs * 1_000_000L - (System.nanoTime() - lastRequestNanos);
        if (lastRequestNanos != 0 && waitNanos > 0) {
            Thread.sleep(waitNanos / 1_000_000L, (int) (waitNanos % 1_000_000L));
        }
        lastRequestNanos = System.nanoTime();
    }
}
