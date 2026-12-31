package io.github.heartfire.policytong.policy.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.ObjectStores;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 本地任务入口，不读取远程数据源配置。 */
public final class PolicyIngestionCli {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("用法：init 建表；fetch <计划JSON> <数据集目录或minio://bucket/prefix>；import-html <数据集目录或minio://bucket/prefix> <清单>；import-capture <数据集目录或minio://bucket/prefix> <清单>；apply-update <数据集目录或minio://bucket/prefix> <changes.json 键或路径> [结果报告路径]；submit <操作键> <数据集目录> <清单>；work [任务上限] [并发数]；enqueue-attachments <数据集目录或minio://bucket/prefix> <清单>；work-attachments [任务上限] [并发数]；status <任务编号>；migrate-objects <本地数据集目录> <本地清单> <minio://bucket/prefix>；publish-update-report <数据集目录或minio://bucket/prefix> <本地报告JSON> [updates/键]");
        }
        ObjectMapper mapper = new ObjectMapper();
        String url = env("POLICY_INGEST_JDBC_URL", "jdbc:postgresql://127.0.0.1:55432/policy_agent_local");
        // 仅允许访问专用本机库。
        if (!url.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException("请使用本机数据库连接地址");
        }
        URI address = URI.create(url.substring("jdbc:".length()));
        if (!Set.of("127.0.0.1", "localhost", "[::1]").contains(address.getHost())
                || !"/policy_agent_local".equals(address.getPath()) || address.getQuery() != null || address.getUserInfo() != null) {
            throw new IllegalArgumentException("此入口仅允许连接本机 policy_agent_local 库");
        }
        String user = env("POLICY_INGEST_DB_USER", "policy_dev");
        String password = env("POLICY_INGEST_DB_PASSWORD", env("POSTGRES_PASSWORD", ""));
        var repository = new IngestTaskRepository(() -> {
            var properties = new java.util.Properties();
            properties.setProperty("user", user);
            properties.setProperty("password", password);
            properties.setProperty("connectTimeout", "5");
            properties.setProperty("socketTimeout", "15");
            return DriverManager.getConnection(url, properties);
        });
        var corpus = new PolicyCorpusRepository(() -> DriverManager.getConnection(url, user, password));
        var attachmentCorpus = new io.github.heartfire.policytong.policy.document.AttachmentCorpusRepository(
                () -> DriverManager.getConnection(url, user, password));
        Object output;
        switch (args[0]) {
            case "init" -> {
                requireArgs(args, 1);
                repository.initializeSchema();
                corpus.initializeSchema();
                new io.github.heartfire.policytong.policy.preparation.PreparationRepository(
                        () -> DriverManager.getConnection(url, user, password)).initializeSchema();
                output = java.util.Map.of("schemas", java.util.List.of("policy_ingestion", "policy_corpus", "policy_preparation"), "version", 2);
            }
            case "fetch" -> {
                requireArgs(args, 3);
                var plan = mapper.readValue(Path.of(args[1]).toFile(), OfficialCorpusFetcher.Plan.class);
                var fetcher = OfficialCorpusFetcher.live();
                if (args[2].startsWith("minio://")) {
                    var store = io.github.heartfire.policytong.policy.document.ObjectStores.fromLocation(args[2]);
                    String key = fetcher.fetch(plan, store);
                    output = java.util.Map.of("manifest", store.location() + "/" + key, "validation",
                            new CorpusManifestValidator().validate(store, key));
                } else {
                    Path manifest = fetcher.fetch(plan, Path.of(args[2]));
                    output = java.util.Map.of("manifest", manifest.toString(), "validation",
                            new CorpusManifestValidator().validate(Path.of(args[2]), manifest));
                }
            }
            case "import-html" -> {
                requireArgs(args, 3);
                if (args[1].startsWith("minio://")) {
                    var store = io.github.heartfire.policytong.policy.document.ObjectStores.fromLocation(args[1]);
                    output = new HtmlCorpusImporter(corpus).importManifest(store, args[2], null, null);
                } else {
                    output = new HtmlCorpusImporter(corpus).importManifest(Path.of(args[1]), Path.of(args[2]), null, null);
                }
            }
            case "import-capture" -> {
                requireArgs(args, 3);
                var publisher = publisherFromEnv();
                if (args[1].startsWith("minio://")) {
                    var store = ObjectStores.fromLocation(args[1]);
                    output = new CaptureManifestV2Importer(corpus).importManifest(store, args[2],
                            publisher.profile(), publisher.encoder());
                } else {
                    output = new CaptureManifestV2Importer(corpus).importManifest(Path.of(args[1]), Path.of(args[2]),
                            publisher.profile(), publisher.encoder());
                }
            }
            case "apply-update" -> {
                if (args.length != 3 && args.length != 4) {
                    throw new IllegalArgumentException("用法：apply-update <location> <changes.json 键或路径> [结果报告路径]");
                }
                output = applyUpdate(args[1], args[2], args.length == 4 ? Path.of(args[3]) : null, corpus, mapper);
            }
            case "publish-update-report" -> {
                if (args.length != 3 && args.length != 4) {
                    throw new IllegalArgumentException("用法：publish-update-report <location> <本地报告JSON> [updates/键]");
                }
                output = publishUpdateReport(args[1], Path.of(args[2]), args.length == 4 ? args[3] : null, mapper);
            }
            case "submit" -> {
                requireArgs(args, 4);
                var input = ManifestValidationInput.capture(Path.of(args[2]), Path.of(args[3]));
                output = view(repository.submit(args[1], mapper.writeValueAsString(input), 3));
            }
            case "enqueue-attachments" -> {
                requireArgs(args, 3);
                output = enqueueAttachments(args[1], args[2], attachmentCorpus, repository, mapper);
            }
            case "work-attachments" -> {
                if (args.length > 3) {
                    throw new IllegalArgumentException("用法：work-attachments [任务上限，默认100] [并发数，默认1]");
                }
                int limit = args.length > 1 ? Integer.parseInt(args[1]) : 100;
                int concurrency = args.length > 2 ? Integer.parseInt(args[2]) : 1;
                output = new AttachmentParseWorker(repository, attachmentCorpus, publisherFromEnv(), mineruFromEnv())
                        .runAvailable(limit, concurrency);
            }
            case "work" -> {
                if (args.length > 3) {
                    throw new IllegalArgumentException("用法：work [任务上限，默认100] [并发数，默认1]");
                }
                int limit = args.length > 1 ? Integer.parseInt(args[1]) : 100;
                int concurrency = args.length > 2 ? Integer.parseInt(args[2]) : 1;
                output = new ManifestValidationWorker(repository).runAvailable(limit, concurrency);
            }
            case "migrate-objects" -> {
                requireArgs(args, 4);
                Path localRoot = Path.of(args[1]);
                Path localManifest = Path.of(args[2]);
                ObjectStore target = ObjectStores.fromLocation(args[3]);
                byte[] manifestBytes = java.nio.file.Files.readAllBytes(localManifest);
                String batchId = null;
                int uploaded = 0;
                for (String line : new String(manifestBytes, java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                    if (line.isBlank()) continue;
                    var entry = mapper.readTree(line);
                    if (batchId == null) batchId = entry.path("batch_id").asText();
                    var keys = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                    if (entry.hasNonNull("raw_path")) keys.add(entry);
                    for (var link : entry.path("links")) if (link.hasNonNull("raw_path")) keys.add(link);
                    for (var item : keys) {
                        String rawPath = item.path("raw_path").asText();
                        byte[] bytes = java.nio.file.Files.readAllBytes(localRoot.resolve(rawPath).normalize());
                        String key = target.putRaw(bytes, rawPath.endsWith(".html"));
                        if (!key.equals(rawPath)) throw new IllegalArgumentException("迁移对象键与清单不一致：" + rawPath);
                        uploaded++;
                    }
                }
                if (batchId == null || batchId.isBlank()) throw new IllegalArgumentException("清单缺少 batch_id");
                String manifestKey = CorpusFiles.manifestKey(batchId);
                if (target.exists(manifestKey)) {
                    if (!java.util.Arrays.equals(target.get(manifestKey), manifestBytes))
                        throw new IllegalArgumentException("目标清单已存在且内容不同");
                } else {
                    target.putNew(manifestKey, manifestBytes);
                }
                output = java.util.Map.of("location", target.location(), "manifest", manifestKey,
                        "objects", uploaded, "validation", new CorpusManifestValidator().validate(target, manifestKey));
            }
            case "status" -> {
                requireArgs(args, 2);
                output = view(repository.find(UUID.fromString(args[1]))
                        .orElseThrow(() -> new IllegalArgumentException("任务不存在")));
            }
            default -> throw new IllegalArgumentException("命令不存在");
        }
        System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(output));
    }

    private static AttachmentParseWorker.Publisher publisherFromEnv() {
        DashScopeEncoder encoder = DashScopeEncoder.fromEnv();
        if (encoder == null) {
            return new AttachmentParseWorker.Publisher(null, null);
        }
        String profileId = env("POLICY_EMBEDDING_PROFILE", "dashscope-v4-1024-title-v1");
        String revision = env("POLICY_EMBEDDING_REVISION", "provider-default-v1");
        var profile = new PolicyCorpusRepository.Profile(profileId, "dashscope", encoder.model(),
                revision, encoder.dimensions(), "title-text-v1");
        return new AttachmentParseWorker.Publisher(profile, encoder);
    }

    /** 配置 MINERU_API_TOKEN 时启用扫描/混合 PDF 的整份 MinerU 解析；轮询参数可用环境变量覆盖。 */
    private static AttachmentParseWorker.MineruSupport mineruFromEnv() {
        String token = env("MINERU_API_TOKEN", "");
        if (token.isBlank()) {
            return null;
        }
        long interval = Long.parseLong(env("MINERU_POLL_INTERVAL_MS", "5000"));
        long timeout = Long.parseLong(env("MINERU_POLL_TIMEOUT_SECONDS", "600"));
        return new AttachmentParseWorker.MineruSupport(
                new io.github.heartfire.policytong.policy.parsing.MineruClient(token),
                java.time.Duration.ofMillis(interval), java.time.Duration.ofSeconds(timeout));
    }

    /** 将定向回归报告发布到对象存储 updates/ 下，供管理后台只读展示。 */
    private static Object publishUpdateReport(String location, Path localFile, String keyArg, ObjectMapper mapper) throws Exception {
        byte[] bytes = Files.readAllBytes(localFile);
        ObjectStore store = ObjectStores.fromLocation(location);
        String key = keyArg;
        if (key == null || key.isBlank()) {
            var node = mapper.readTree(bytes);
            String source = node.path("sourceId").asText(node.path("source_id").asText(""));
            String batch = node.path("batchId").asText(node.path("batch_id").asText(""));
            if (batch.isBlank()) throw new IllegalArgumentException("更新报告缺少 batchId");
            if (source.isBlank()) source = "update";
            if (!source.matches("[A-Za-z0-9_-]{1,100}") || !batch.matches("[A-Za-z0-9_-]{1,100}")) {
                throw new IllegalArgumentException("sourceId 或 batchId 不符合要求");
            }
            key = "updates/" + source + "_" + batch + ".json";
        }
        if (!key.startsWith("updates/") || key.contains("..")) {
            throw new IllegalArgumentException("更新报告键必须以 updates/ 开头");
        }
        store.put(key, bytes, "application/json; charset=utf-8");
        return Map.of("location", store.location(), "key", key, "bytes", bytes.length);
    }

    /** 消费 changes.json，仅导入 NEW/CHANGED 条目，返回导入结果摘要；同批重跑由入库幂等约束保证不重复建版本。 */
    private static Object applyUpdate(String location, String changesArg, Path reportPath,
                                      PolicyCorpusRepository corpus, ObjectMapper mapper) throws Exception {
        ObjectStore store;
        String changesKey;
        if (location.startsWith("minio://")) {
            store = ObjectStores.fromLocation(location);
            changesKey = changesArg;
        } else {
            Path root = Path.of(location).toAbsolutePath().normalize();
            Path changesPath = Path.of(changesArg);
            if (!changesPath.isAbsolute()) changesPath = root.resolve(changesPath);
            changesPath = changesPath.normalize();
            if (!changesPath.startsWith(root)) throw new IllegalArgumentException("changes.json 路径越界");
            changesKey = root.relativize(changesPath).toString().replace('\\', '/');
            store = new io.github.heartfire.policytong.policy.document.LocalObjectStore(root);
        }
        var publisher = publisherFromEnv();
        if (publisher.profile() == null || publisher.encoder() == null) {
            throw new IllegalArgumentException("缺少嵌入模型配置，无法执行 apply-update（需配置 DASHSCOPE_API_KEY）");
        }
        Map<String, Object> result = new PolicyUpdateService(corpus).apply(store, changesKey, null,
                new PolicyUpdateService.Publisher(publisher.profile(), publisher.encoder()));
        writeUpdateReport(reportPath, result, mapper);
        return result;
    }

    private static void writeUpdateReport(Path reportPath, Map<String, Object> result, ObjectMapper mapper) throws Exception {
        if (reportPath == null) return;
        if (reportPath.getParent() != null) Files.createDirectories(reportPath.getParent());
        Files.writeString(reportPath, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    /** 读取清单并为本批次已登记的附件关联提交解析任务；操作键包含原件哈希与向量档位，重复提交幂等。 */
    private static Object enqueueAttachments(String location, String manifestArg,
                                             io.github.heartfire.policytong.policy.document.AttachmentCorpusRepository attachments,
                                             IngestTaskRepository tasks, ObjectMapper mapper) throws Exception {
        byte[] manifestBytes;
        if (location.startsWith("minio://")) {
            var store = ObjectStores.fromLocation(location);
            var report = new CorpusManifestValidator().validate(store, manifestArg);
            if (!report.valid()) {
                throw new IllegalArgumentException("采集清单未通过验收：" + report.issues());
            }
            manifestBytes = store.get(manifestArg);
        } else {
            Path root = Path.of(location);
            Path manifest = Path.of(manifestArg);
            if (!manifest.isAbsolute()) {
                manifest = root.resolve(manifest);
            }
            var report = new CorpusManifestValidator().validate(root, manifest);
            if (!report.valid()) {
                throw new IllegalArgumentException("采集清单未通过验收：" + report.issues());
            }
            manifestBytes = java.nio.file.Files.readAllBytes(manifest);
        }
        var publisher = publisherFromEnv();
        String profileId = publisher.profile() == null ? null : publisher.profile().id();
        int entries = 0;
        int found = 0;
        int submitted = 0;
        var statuses = new LinkedHashMap<String, Integer>();
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.ByteArrayInputStream(manifestBytes), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber == 1 && line.startsWith("\uFEFF")) {
                    line = line.substring(1);
                }
                if (line.isBlank()) {
                    continue;
                }
                entries++;
                var entry = mapper.readTree(line);
                var observed = java.time.OffsetDateTime.parse(entry.path("fetched_at").asText());
                UUID captureId = CorpusFiles.id(entry.path("source_id").asText() + "\n" + entry.path("batch_id").asText()
                        + "\n" + entry.path("url").asText() + "\n" + observed.toInstant());
                for (var record : attachments.listByCapture(captureId)) {
                    found++;
                    statuses.merge(record.status(), 1, Integer::sum);
                    String payload = mapper.writeValueAsString(new AttachmentTaskInput(
                            AttachmentTaskInput.RECIPE, record.id(), profileId));
                    String operationKey = AttachmentTaskInput.operationKey(record.id(), record.rawSha256(), profileId);
                    tasks.submit(IngestTaskRepository.TASK_PARSE_ATTACHMENT, operationKey, payload, 3);
                    submitted++;
                }
            }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("location", location);
        result.put("entries", entries);
        result.put("attachments", found);
        result.put("tasks", submitted);
        result.put("scope", profileId == null ? "parse-only" : profileId);
        result.put("attachmentStatuses", statuses);
        return result;
    }

    private static java.util.Map<String, Object> view(IngestTask task) throws Exception {
        var output = new LinkedHashMap<String, Object>();
        output.put("id", task.id());
        output.put("operationKey", task.operationKey());
        output.put("taskType", "VALIDATE_MANIFEST");
        output.put("status", task.status());
        output.put("attempts", task.attempts());
        output.put("maxAttempts", task.maxAttempts());
        output.put("leaseExpiresAt", task.leaseExpiresAt() == null ? null : task.leaseExpiresAt().toString());
        output.put("lastErrorCode", task.lastErrorCode());
        output.put("result", task.result() == null ? null : new ObjectMapper().readTree(task.result()));
        return output;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void requireArgs(String[] args, int count) {
        if (args.length != count) {
            throw new IllegalArgumentException("命令参数数量不正确：" + args[0]);
        }
    }
}
