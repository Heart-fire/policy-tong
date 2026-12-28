package io.github.heartfire.policytong.crawler.site.bjpolicy;

import java.io.IOException;

/** HTTP 抽象，便于单测替换为本机桩；生产实现校验官方域名并限速。 */
public interface HttpTransport {
    record Response(int status, String contentType, byte[] body) { }

    Response get(String url) throws IOException, InterruptedException;

    /** 提交 application/x-www-form-urlencoded 表单；默认不支持，站点按需实现。 */
    default Response postForm(String url, String formBody) throws IOException, InterruptedException {
        throw new UnsupportedOperationException("当前传输实现不支持 POST 表单");
    }
}
