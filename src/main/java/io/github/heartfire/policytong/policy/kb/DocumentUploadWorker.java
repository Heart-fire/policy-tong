package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
        log.info("文档上传 Worker 已启动：interval={}ms, lease={}s", intervalMs, lease.toSeconds());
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
        process(claimed.get());
        return true;
    }

    private void process(DocumentTaskRepository.Task task) throws SQLException {
        if (repository == null || profile == null || embeddingModel == null || objectStore == null) {
            tasks.failTask(task, "处理服务未就绪（资料库/向量模型/对象存储配置缺失）", true);
            return;
        }
        DocumentTaskRepository.TaskPayload payload = task.payload();
        if (payload.fileName().isBlank() || payload.rawPath().isBlank() || !payload.sha256().matches("[0-9a-f]{64}")) {
            tasks.failTask(task, "任务参数不完整，无法读取原始文件", false);
            return;
        }
        if (!tasks.markProcessing(task.documentId())) {
            tasks.failTask(task, "文档已取消或删除", false);
            return;
        }
        byte[] bytes;
        try {
            bytes = objectStore.get(payload.rawPath());
        } catch (IOException | RuntimeException e) {
            tasks.failTask(task, "读取原始文件失败：" + safeMessage(e), true);
            return;
        }
        UserDocumentService.ParsedUpload parsed;
        try {
            parsed = UserDocumentService.parse(payload.fileName(), bytes,
                    payload.titleHint().isBlank() ? null : payload.titleHint());
        } catch (KbException e) {
            tasks.failTask(task, e.getMessage(), false);
            return;
        } catch (RuntimeException e) {
            tasks.failTask(task, "文档解析失败：" + safeMessage(e), false);
            return;
        }
        if (!renew(task)) return;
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
            tasks.failTask(task, "向量化失败：" + safeMessage(e), true);
            return;
        }
        if (!renew(task)) return;
        if (!tasks.isRunning(task.id(), task.documentId())) return;
        try {
            repository.saveUploadedDocument(task.kbId(), payload.fileName(), payload.sha256(),
                    parsed.title(), parsed.recipe(), parsed.chunks(), profile, vectors,
                    payload.datasetRoot(), payload.rawPath());
        } catch (IllegalStateException e) {
            if ("DOCUMENT_NOT_ACTIVE".equals(e.getMessage())) {
                tasks.failTask(task, "文档已取消或删除", false);
            } else {
                tasks.failTask(task, "发布失败：" + safeMessage(e), true);
            }
            return;
        } catch (IOException | RuntimeException e) {
            tasks.failTask(task, "发布失败：" + safeMessage(e), true);
            return;
        }
        tasks.completeTask(task.id(), task.documentId());
    }

    private boolean renew(DocumentTaskRepository.Task task) throws SQLException {
        return tasks.renewLease(task.id(), ownerId, lease);
    }

    private static String safeMessage(Throwable e) {
        String message = e == null ? "" : String.valueOf(e.getMessage());
        return message.length() > 300 ? message.substring(0, 300) : message;
    }
}
