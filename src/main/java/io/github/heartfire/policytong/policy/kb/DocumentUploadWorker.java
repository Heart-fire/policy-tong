package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 知识库文档异步处理 Worker：租约领取 PENDING/RUNNING 任务，解析与向量化在事务外，
 * 发布在短事务内完成；失败按次数重试，取消后不发布。
 */
public class DocumentUploadWorker {
    private static final Logger log = LoggerFactory.getLogger(DocumentUploadWorker.class);
    static final long RETRY_BASE_MS = 1000L;
    static final long RETRY_MAX_MS = 60_000L;
    private static final long RETRY_AFTER_MAX_MS = 300_000L;
    private static final Pattern RETRY_AFTER_IN_MESSAGE = Pattern.compile("\\|Retry-After=([^|]+)$");

    private final DocumentTaskRepository tasks;
    private final PolicyCorpusRepository repository;
    private final PolicyCorpusRepository.Profile profile;
    private final EmbeddingModel embeddingModel;
    private final ObjectStore objectStore;
    private final boolean enabled;
    private final long intervalMs;
    private final long initialDelayMs;
    private final Duration lease;
    private final String ownerId = "upload-worker-" + UUID.randomUUID();
    private final TestHook testHook;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public DocumentUploadWorker(DocumentTaskRepository tasks, PolicyCorpusRepository repository,
                                PolicyCorpusRepository.Profile profile, EmbeddingModel embeddingModel,
                                ObjectStore objectStore, boolean enabled, long intervalMs,
                                long initialDelayMs, Duration lease) {
        this.tasks = tasks;
        this.repository = repository;
        this.profile = profile;
        this.embeddingModel = embeddingModel;
        this.objectStore = objectStore;
        this.enabled = enabled;
        this.intervalMs = Math.max(200, intervalMs);
        this.initialDelayMs = Math.max(0, initialDelayMs);
        this.lease = lease;
        this.testHook = TestHook.fromEnv();
    }

    public void start() {
        if (!enabled || tasks == null) {
            log.info("文档上传 Worker 未启用或缺少任务仓储，跳过启动");
            return;
        }
        if (!running.compareAndSet(false, true)) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "kb-document-upload-worker");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::tick, initialDelayMs, intervalMs, TimeUnit.MILLISECONDS);
        log.info("文档上传 Worker 已启动：owner={}, interval={}ms, lease={}s", ownerId, intervalMs, lease.toSeconds());
    }

    public void stop() {
        running.set(false);
        if (scheduler != null) scheduler.shutdownNow();
    }

    private void tick() {
        if (!running.get()) return;
        try {
            for (int i = 0; i < 4 && processOnce(); i++) {
                if (!running.get()) break;
            }
        } catch (Exception e) {
            log.warn("文档上传 Worker 轮询失败：{}", e.getMessage());
        }
    }

    /** 领取并处理一个任务；返回是否实际处理了任务，便于单测和手动排空。 */
    public boolean processOnce() throws SQLException {
        if (tasks == null) return false;
        var claimed = tasks.claimNext(ownerId, lease);
        if (claimed.isEmpty()) return false;
        var task = claimed.get();
        log.info("upload.task.claim taskId={} documentId={} owner={} attempts={} type={} claimedAt={}",
                task.id(), task.documentId(), ownerId, task.attempts(), task.taskType(), System.currentTimeMillis());
        process(task);
        return true;
    }

    private void process(DocumentTaskRepository.Task task) throws SQLException {
        if (repository == null || profile == null || embeddingModel == null || objectStore == null) {
            fail(task, null, "处理服务未就绪（资料库/向量模型/对象存储配置缺失）", true);
            return;
        }
        DocumentTaskRepository.TaskPayload payload = task.payload();
        if (payload.fileName().isBlank() || payload.rawPath().isBlank() || !payload.sha256().matches("[0-9a-f]{64}")) {
            fail(task, null, "任务参数不完整，无法读取原始文件", false);
            return;
        }
        // 执行前 fencing：仅当前租约持有者继续；已取消直接退出，历史已由本任务发布的索引可补偿为完成。
        String prepared = tasks.prepareExecution(task, ownerId, profile.id());
        if ("ALREADY_COMPLETED".equals(prepared)) {
            log.info("upload.task.compensated taskId={} documentId={} owner={} attempts={} at={}",
                    task.id(), task.documentId(), ownerId, task.attempts(), System.currentTimeMillis());
            return;
        }
        if ("CANCELLED".equals(prepared)) {
            log.info("upload.task.cancelled taskId={} documentId={} owner={} attempts={} at={}",
                    task.id(), task.documentId(), ownerId, task.attempts(), System.currentTimeMillis());
            return;
        }
        if (!"READY".equals(prepared)) {
            leaseLost(task, "prepare");
            return;
        }
        byte[] bytes;
        try {
            bytes = objectStore.get(payload.rawPath());
        } catch (IOException | RuntimeException e) {
            fail(task, e, "读取原始文件失败：" + safeMessage(e), true);
            return;
        }
        UserDocumentService.ParsedUpload parsed;
        try {
            parsed = UserDocumentService.parse(payload.fileName(), bytes,
                    payload.titleHint().isBlank() ? null : payload.titleHint());
        } catch (KbException e) {
            fail(task, e, e.getMessage(), false);
            return;
        } catch (RuntimeException e) {
            fail(task, e, "文档解析失败：" + safeMessage(e), false);
            return;
        }
        if (!renew(task)) { leaseLost(task, "after-parse"); return; }
        List<String> texts = parsed.chunks().stream()
                .map(block -> PolicyCorpusRepository.embeddingText(parsed.title(), block.context(), block.text()))
                .toList();
        List<float[]> vectors = new ArrayList<>();
        try {
            for (int start = 0; start < texts.size(); start += 8) {
                vectors.addAll(embeddingModel.embed(texts.subList(start, Math.min(start + 8, texts.size()))));
            }
            if (vectors.size() != texts.size() || vectors.stream().anyMatch(v -> v == null || v.length == 0)) {
                throw new IllegalStateException("embedding count mismatch");
            }
        } catch (RuntimeException e) {
            fail(task, e, "向量化失败：" + safeMessage(e), true);
            return;
        }
        if (!renew(task)) { leaseLost(task, "after-embedding"); return; }
        if (!tasks.isRunning(task, ownerId)) { leaseLost(task, "before-publish"); return; }
        if (!pauseForTest("before-publish", task, payload)) return;
        PolicyCorpusRepository.UploadedDocument uploaded;
        try {
            uploaded = repository.saveUploadedDocument(task.id(), ownerId, task.attempts(),
                    task.kbId(), payload.fileName(), payload.sha256(),
                    parsed.title(), parsed.recipe(), parsed.chunks(), profile, vectors,
                    payload.datasetRoot(), payload.rawPath());
        } catch (PolicyCorpusRepository.LeaseLostException e) {
            leaseLost(task, "publish:" + safeMessage(e));
            return;
        } catch (IllegalStateException e) {
            if ("DOCUMENT_NOT_ACTIVE".equals(e.getMessage())) {
                // 用户已取消/删除：旧 Worker 直接退出，不覆盖 CANCELLED 状态。
                log.info("upload.task.cancelled taskId={} documentId={} owner={} attempts={} stage=publish at={}",
                        task.id(), task.documentId(), ownerId, task.attempts(), System.currentTimeMillis());
            } else {
                fail(task, e, "发布失败：" + safeMessage(e), true);
            }
            return;
        } catch (IOException | RuntimeException e) {
            fail(task, e, "发布失败：" + safeMessage(e), true);
            return;
        }
        long now = System.currentTimeMillis();
        log.info("upload.task.published taskId={} documentId={} owner={} attempts={} versionId={} chunks={} publishedAt={}",
                task.id(), task.documentId(), ownerId, task.attempts(), uploaded.versionId(), uploaded.chunks(), now);
        log.info("upload.task.complete taskId={} documentId={} owner={} attempts={} completedAt={}",
                task.id(), task.documentId(), ownerId, task.attempts(), now);
        // 事务已提交：此后暂停/退出不会留下索引成功而任务未完成的中间态。
        if (!pauseForTest("after-publish", task, payload)) return;
    }

    private void fail(DocumentTaskRepository.Task task, Throwable cause, String error, boolean retryable) throws SQLException {
        boolean willRetry = retryable && task.attempts() < task.maxAttempts();
        Duration delay = willRetry ? retryDelay(cause, task.attempts()) : Duration.ZERO;
        boolean applied = tasks.failTask(task, ownerId, error, retryable, delay);
        if (applied) {
            log.warn("upload.task.fail taskId={} documentId={} owner={} attempts={} retryable={} error={} at={} nextAttemptInMs={}",
                    task.id(), task.documentId(), ownerId, task.attempts(), retryable, error, System.currentTimeMillis(), delay.toMillis());
        } else {
            log.warn("upload.task.fail_ignored taskId={} documentId={} owner={} attempts={} retryable={} error={} at={}",
                    task.id(), task.documentId(), ownerId, task.attempts(), retryable, error, System.currentTimeMillis());
        }
    }

    private void leaseLost(DocumentTaskRepository.Task task, String stage) {
        log.warn("upload.task.lease_lost taskId={} documentId={} owner={} attempts={} stage={} at={}",
                task.id(), task.documentId(), ownerId, task.attempts(), stage, System.currentTimeMillis());
    }

    /** 重试等待：有 Retry-After 优先遵循；否则按尝试次数指数退避并加入 ±20% 抖动。 */
    static Duration retryDelay(Throwable cause, int attempts) {
        Duration hinted = retryAfter(cause);
        if (hinted != null) {
            long ms = Math.max(0L, Math.min(RETRY_AFTER_MAX_MS, hinted.toMillis()));
            return Duration.ofMillis(ms);
        }
        int exponent = Math.min(10, Math.max(0, attempts - 1));
        long capped = Math.min(RETRY_MAX_MS, RETRY_BASE_MS * (1L << exponent));
        double jitter = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return Duration.ofMillis(Math.max(1L, Math.round(capped * jitter)));
    }

    private static Duration retryAfter(Throwable cause) {
        Throwable current = cause;
        while (current != null) {
            if (current instanceof RestClientResponseException rest) {
                Duration parsed = parseRetryAfter(rest.getResponseHeaders() == null ? null
                        : rest.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER));
                if (parsed != null) return parsed;
            }
            if (current instanceof WebClientResponseException web) {
                Duration parsed = parseRetryAfter(web.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
                if (parsed != null) return parsed;
            }
            String message = current.getMessage();
            if (message != null) {
                Matcher matcher = RETRY_AFTER_IN_MESSAGE.matcher(message);
                if (matcher.find()) {
                    Duration parsed = parseRetryAfterValue(matcher.group(1));
                    if (parsed != null) return parsed;
                }
            }
            current = current.getCause();
        }
        return null;
    }

    private static Duration parseRetryAfter(String raw) {
        return parseRetryAfterValue(raw);
    }

    private static Duration parseRetryAfterValue(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim();
        try {
            double seconds = Double.parseDouble(value);
            if (Double.isFinite(seconds) && seconds >= 0) return Duration.ofMillis(Math.round(seconds * 1000.0));
        } catch (NumberFormatException ignored) {
            // HTTP-date 格式
        }
        try {
            ZonedDateTime when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            return Duration.ofMillis(Math.max(0L, Duration.between(Instant.now(), when.toInstant()).toMillis()));
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** 仅用于压测/故障验收的可控停点（POLICY_UPLOAD_TEST_HOOK，默认不启用）。 */
    private boolean pauseForTest(String point, DocumentTaskRepository.Task task, DocumentTaskRepository.TaskPayload payload) {
        TestHook hook = testHook;
        if (hook == null || !hook.matches(point, payload)) return true;
        try {
            if (hook.signal().getParent() != null) Files.createDirectories(hook.signal().getParent());
            if (hook.release().getParent() != null) Files.createDirectories(hook.release().getParent());
            Files.writeString(hook.signal(), "point=" + point + "|taskId=" + task.id() + "|documentId=" + task.documentId()
                    + "|owner=" + ownerId + "|attempts=" + task.attempts() + "|at=" + System.currentTimeMillis());
            log.info("upload.task.test_hook_enter point={} taskId={} owner={} attempts={} at={}",
                    point, task.id(), ownerId, task.attempts(), System.currentTimeMillis());
            long deadline = System.currentTimeMillis() + hook.timeoutMs();
            while (!Files.exists(hook.release()) && System.currentTimeMillis() < deadline && running.get()) {
                Thread.sleep(100);
            }
            boolean released = Files.exists(hook.release());
            log.info("upload.task.test_hook_exit point={} taskId={} owner={} attempts={} released={} at={}",
                    point, task.id(), ownerId, task.attempts(), released, System.currentTimeMillis());
            return running.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            log.warn("upload.task.test_hook_error point={} taskId={} error={}", point, task.id(), safeMessage(e));
            return true;
        }
    }

    private record TestHook(String point, String token, Path signal, Path release, long timeoutMs) {
        static TestHook fromEnv() {
            String raw = System.getenv("POLICY_UPLOAD_TEST_HOOK");
            if (raw == null || raw.isBlank()) return null;
            String[] parts = raw.split("\\|", 4);
            if (parts.length < 4) return null;
            return new TestHook(parts[0].trim(), parts[1].trim(), Path.of(parts[2].trim()), Path.of(parts[3].trim()), 180_000L);
        }

        boolean matches(String point, DocumentTaskRepository.TaskPayload payload) {
            if (!this.point.equals(point) || token.isEmpty()) return false;
            String fileName = payload.fileName() == null ? "" : payload.fileName();
            String title = payload.titleHint() == null ? "" : payload.titleHint();
            return fileName.contains(token) || title.contains(token);
        }
    }

    private boolean renew(DocumentTaskRepository.Task task) throws SQLException {
        return tasks.renewLease(task.id(), ownerId, task.attempts(), lease);
    }

    private static String safeMessage(Throwable e) {
        String message = e == null ? "" : String.valueOf(e.getMessage());
        return message.length() > 300 ? message.substring(0, 300) : message;
    }
}
