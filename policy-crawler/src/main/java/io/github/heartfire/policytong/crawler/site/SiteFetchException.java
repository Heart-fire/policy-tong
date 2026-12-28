package io.github.heartfire.policytong.crawler.site;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;

/** 抓取异常分类：用于 crawl_error 错误类型、重试策略与指标聚合。 */
public class SiteFetchException extends IOException {
    public enum ErrorType { NETWORK, TIMEOUT, BLOCKED, HTTP_4XX, HTTP_5XX, PARSE, EMPTY }

    private final ErrorType errorType;

    public SiteFetchException(ErrorType errorType, String message) {
        super(message);
        this.errorType = errorType;
    }

    public SiteFetchException(ErrorType errorType, String message, Throwable cause) {
        super(message, cause);
        this.errorType = errorType;
    }

    public ErrorType errorType() {
        return errorType;
    }

    /** 把底层异常映射为统一分类：超时/网络归并，其余按调用方分类。 */
    public static ErrorType classify(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof SiteFetchException sfe) return sfe.errorType();
            if (cur instanceof HttpTimeoutException || cur instanceof SocketTimeoutException) return ErrorType.TIMEOUT;
            if (cur instanceof UnknownHostException || cur instanceof ConnectException) return ErrorType.NETWORK;
            String name = cur.getClass().getSimpleName();
            if (name.contains("Timeout")) return ErrorType.TIMEOUT;
            cur = cur.getCause();
        }
        return ErrorType.NETWORK;
    }

    public static SiteFetchException forStatus(String action, int status) {
        if (status == 403 || status == 429) {
            return new SiteFetchException(ErrorType.BLOCKED, action + "返回状态码：" + status);
        }
        if (status >= 400 && status < 500) {
            return new SiteFetchException(ErrorType.HTTP_4XX, action + "返回状态码：" + status);
        }
        if (status >= 500) {
            return new SiteFetchException(ErrorType.HTTP_5XX, action + "返回状态码：" + status);
        }
        return new SiteFetchException(ErrorType.NETWORK, action + "返回异常状态码：" + status);
    }

    public static SiteFetchException wrap(String action, Exception e) {
        if (e instanceof SiteFetchException sfe) return sfe;
        return new SiteFetchException(classify(e), action + "失败：" + e.getClass().getSimpleName()
                + (e.getMessage() == null ? "" : ": " + e.getMessage()), e);
    }

    public static String errorType(Throwable e) {
        if (e instanceof SiteFetchException sfe) return sfe.errorType().name();
        return classify(e).name();
    }
}
