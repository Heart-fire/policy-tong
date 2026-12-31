package io.github.heartfire.policytong.crawler.transfer;

import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.site.CrawlMetricsContext;
import io.github.heartfire.policytong.crawler.site.RetryBackoff;
import io.github.heartfire.policytong.crawler.site.SiteFetchException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 附件流式下载器：下载、上传、校验分三阶段，各自重试互不牵连。
 * <ul>
 *   <li>下载阶段（最多 3 次）：HTTP 流式读入临时文件，边读边限大小并算 SHA-256；失败只重试下载。</li>
 *   <li>上传阶段（最多 3 次）：用已验证的临时文件流式上传内容寻址对象；失败只重试上传，不重新下载。</li>
 *   <li>校验阶段（一次）：上传成功后回读校验大小与 SHA-256，失败标记 VERIFY 异常，不重新下载。</li>
 * </ul>
 * 全程不把附件整块放进内存；任一阶段失败只标记 failed，不阻塞正文。
 */
public final class StreamingAttachmentDownloader {
    /** 单块读取大小，仅作流式缓冲区。 */
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int MAX_ATTEMPTS = 3;

    public record Result(String status, String rawKey, String rawSha256, Long rawBytes, String contentType,
                         String placeholder, String errorMessage, String errorType, OffsetDateTime downloadedAt) {
        public boolean success() {
            return "success".equals(status);
        }
    }

    private record DownloadOutcome(Path tempFile, String sha256, long size, String contentType,
                                   String errorMessage, String errorType) {
        boolean success() {
            return tempFile != null;
        }
    }

    private record UploadOutcome(CrawlArtifacts.Stored stored, String errorMessage, String errorType) {
        boolean success() {
            return stored != null;
        }
    }

    private StreamingAttachmentDownloader() { }

    public static Result download(HttpTransport transport, CrawlArtifacts artifacts, String url,
                                  long maxBytes, long baseIntervalMs) {
        return download(transport, artifacts, url, maxBytes, baseIntervalMs, "ATTACHMENT");
    }

    public static Result download(HttpTransport transport, CrawlArtifacts artifacts, String url,
                                  long maxBytes, long baseIntervalMs, String stage) {
        DownloadOutcome downloaded = downloadToTemp(transport, url, maxBytes, baseIntervalMs, stage);
        if (!downloaded.success()) return failed(downloaded.errorMessage(), downloaded.errorType());
        Path temp = downloaded.tempFile();
        try {
            UploadOutcome uploaded = uploadWithRetry(artifacts, temp, downloaded, baseIntervalMs);
            if (!uploaded.success()) return failed(uploaded.errorMessage(), uploaded.errorType());
            CrawlArtifacts.Stored stored = uploaded.stored();
            try {
                artifacts.verifyRawFile(stored);
            } catch (IOException e) {
                // 校验失败不重新下载，标记异常等待修复流程处理
                return failed("附件回读校验失败：" + e.getMessage(), "VERIFY");
            }
            return new Result("success", stored.key(), stored.sha256(), stored.size(), downloaded.contentType(),
                    "{{attachment:" + stored.sha256() + "}}", null, null, OffsetDateTime.now());
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    /** 下载阶段：只负责把响应流写入临时文件并计算大小/SHA-256，失败只重试下载。 */
    private static DownloadOutcome downloadToTemp(HttpTransport transport, String url, long maxBytes,
                                                  long baseIntervalMs, String stage) {
        String lastMessage = "附件下载失败";
        String lastErrorType = "NETWORK";
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            long start = System.nanoTime();
            HttpTransport.StreamResponse response = null;
            SiteFetchException error = null;
            Integer status = null;
            long downloadedBytes = 0;
            Path temp = null;
            boolean permanent = false;
            try {
                response = transport.getStream(url);
                status = response.status();
                if (status < 200 || status >= 300) {
                    error = SiteFetchException.forStatus("附件", status);
                    permanent = error.errorType() == SiteFetchException.ErrorType.HTTP_4XX;
                } else {
                    temp = Files.createTempFile("policy-attachment-", ".bin");
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    long total = 0;
                    try (InputStream in = response.body();
                         OutputStream fileOut = Files.newOutputStream(temp);
                         DigestOutputStream out = new DigestOutputStream(fileOut, digest)) {
                        byte[] buffer = new byte[BUFFER_BYTES];
                        int read;
                        while ((read = in.read(buffer)) >= 0) {
                            if (read == 0) continue;
                            total += read;
                            if (total > maxBytes) {
                                permanent = true;
                                throw new SiteFetchException(SiteFetchException.ErrorType.PARSE,
                                        "附件超过大小限制（" + maxBytes + " 字节）");
                            }
                            out.write(buffer, 0, read);
                        }
                    }
                    if (total == 0) {
                        error = new SiteFetchException(SiteFetchException.ErrorType.EMPTY, "附件内容为空");
                    } else {
                        downloadedBytes = total;
                        String sha = HexFormat.of().formatHex(digest.digest());
                        String contentType = response.contentType() == null || response.contentType().isBlank()
                                ? guessContentType(url) : response.contentType();
                        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                        CrawlMetricsContext.record(stage, url, "http-get", status, elapsedMs, attempt - 1, null, total);
                        return new DownloadOutcome(temp, sha, total, contentType, null, null);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeQuietly(response);
                deleteQuietly(temp);
                return new DownloadOutcome(null, null, 0, null, "下载被中断", "NETWORK");
            } catch (SiteFetchException e) {
                error = e;
            } catch (IOException e) {
                error = SiteFetchException.wrap("附件下载", e);
            } catch (Exception e) {
                error = new SiteFetchException(SiteFetchException.ErrorType.NETWORK,
                        "附件下载失败：" + e.getMessage(), e);
            } finally {
                closeQuietly(response);
            }
            if (error == null) error = new SiteFetchException(SiteFetchException.ErrorType.NETWORK, "附件下载失败");
            deleteQuietly(temp);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            CrawlMetricsContext.record(stage, url, "http-get", status, elapsedMs, attempt - 1,
                    error.errorType().name(), downloadedBytes);
            lastMessage = error.getClass().getSimpleName() + ": " + error.getMessage();
            lastErrorType = error.errorType().name();
            if (permanent || error.errorType() == SiteFetchException.ErrorType.HTTP_4XX
                    || error.errorType() == SiteFetchException.ErrorType.PARSE
                    || error.errorType() == SiteFetchException.ErrorType.EMPTY
                    || attempt >= MAX_ATTEMPTS) break;
            try {
                RetryBackoff.sleep(attempt, error.errorType(), Math.max(100, baseIntervalMs));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new DownloadOutcome(null, null, 0, null, "下载被中断", "NETWORK");
            }
        }
        if (lastMessage.length() > 500) lastMessage = lastMessage.substring(0, 500);
        return new DownloadOutcome(null, null, 0, null, lastMessage, lastErrorType);
    }

    /** 上传阶段：复用已下载校验过的临时文件，失败只重试上传，绝不重新请求源站。 */
    private static UploadOutcome uploadWithRetry(CrawlArtifacts artifacts, Path temp, DownloadOutcome downloaded,
                                                 long baseIntervalMs) {
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return new UploadOutcome(artifacts.uploadRawFile(temp, downloaded.sha256(), downloaded.size(),
                        downloaded.contentType()), null, null);
            } catch (IOException e) {
                last = e;
                if (attempt >= MAX_ATTEMPTS) break;
                try {
                    RetryBackoff.sleep(attempt, SiteFetchException.ErrorType.NETWORK, Math.max(100, baseIntervalMs));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new UploadOutcome(null, "上传被中断", "UPLOAD");
                }
            }
        }
        String message = "附件上传失败：" + (last == null ? "未知错误" : last.getMessage());
        if (message.length() > 500) message = message.substring(0, 500);
        return new UploadOutcome(null, message, "UPLOAD");
    }

    private static void closeQuietly(HttpTransport.StreamResponse response) {
        if (response != null) response.close();
    }

    private static void deleteQuietly(Path temp) {
        if (temp == null) return;
        try {
            Files.deleteIfExists(temp);
        } catch (IOException ignored) {
        }
    }

    private static Result failed(String message, String errorType) {
        return new Result("failed", null, null, null, null, null, message, errorType, null);
    }

    public static String guessContentType(String url) {
        String lower = url == null ? "" : url.toLowerCase(Locale.ROOT).replaceAll("[?#].*$", "");
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }
}
