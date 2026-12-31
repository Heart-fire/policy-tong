package io.github.heartfire.policytong.crawler.http;

import java.io.IOException;
import java.io.InputStream;

/** HTTP 抽象，便于单测替换为本机桩；生产实现校验官方域名并限速。 */
public interface HttpTransport {
    record Response(int status, String contentType, byte[] body) { }

    /** 流式响应；调用方必须关闭 body，否则底层连接不会释放。 */
    final class StreamResponse implements AutoCloseable {
        private final int status;
        private final String contentType;
        private final long contentLength;
        private final InputStream body;

        public StreamResponse(int status, String contentType, long contentLength, InputStream body) {
            this.status = status;
            this.contentType = contentType;
            this.contentLength = contentLength;
            this.body = body;
        }

        public int status() { return status; }

        public String contentType() { return contentType; }

        public long contentLength() { return contentLength; }

        public InputStream body() { return body; }

        @Override
        public void close() {
            if (body != null) {
                try {
                    body.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    Response get(String url) throws IOException, InterruptedException;

    /** 流式 GET：响应体以 InputStream 返回，不整块读入内存。 */
    default StreamResponse getStream(String url) throws IOException, InterruptedException {
        throw new UnsupportedOperationException("当前传输实现不支持流式 GET");
    }

    /** 提交 application/x-www-form-urlencoded 表单；默认不支持，站点按需实现。 */
    default Response postForm(String url, String formBody) throws IOException, InterruptedException {
        throw new UnsupportedOperationException("当前传输实现不支持 POST 表单");
    }
}
