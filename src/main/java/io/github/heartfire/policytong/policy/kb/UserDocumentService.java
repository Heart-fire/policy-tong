package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.chunking.PolicyChunker;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.parsing.AttachmentParseException;
import io.github.heartfire.policytong.policy.parsing.DocxAttachmentParser;
import io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser;
import io.github.heartfire.policytong.policy.parsing.ParsedAttachment;
import io.github.heartfire.policytong.policy.parsing.PdfAttachmentParser;
import org.springframework.ai.embedding.EmbeddingModel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 用户资料上传：解析 txt/md/docx/pdf → 自适应分块 → 向量化 → 短事务发布到指定知识库。 */
public class UserDocumentService {
    public record ParsedUpload(String title, String recipe, String extension, List<HtmlPolicyParser.Block> chunks) { }

    private static final long MAX_UPLOAD_BYTES = 20L * 1024 * 1024;
    private static final int MAX_TITLE_LENGTH = 200;
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of("txt", "md", "docx", "pdf");

    private final KbAccessService access;
    private final DocumentTaskRepository tasks;
    private final PolicyCorpusRepository repository;
    private final PolicyCorpusRepository.Profile profile;
    private final EmbeddingModel embeddingModel;
    private final ObjectStore objectStore;

    public UserDocumentService(KbAccessService access, DocumentTaskRepository tasks,
                               PolicyCorpusRepository repository, PolicyCorpusRepository.Profile profile,
                               EmbeddingModel embeddingModel, ObjectStore objectStore) {
        this.access = access;
        this.tasks = tasks;
        this.repository = repository;
        this.profile = profile;
        this.embeddingModel = embeddingModel;
        this.objectStore = objectStore;
    }

    /** 上传受理：快速校验并保存原始文件后创建异步任务，解析/向量化由后台 Worker 完成。 */
    public Map<String, Object> upload(KbAccessService.Caller caller, UUID kbId, String fileName, String titleHint,
                                      byte[] bytes) throws SQLException {
        if (bytes == null || bytes.length == 0) throw KbException.badRequest("EMPTY_FILE", "上传文件为空");
        if (bytes.length > MAX_UPLOAD_BYTES) throw new KbException(413, "FILE_TOO_LARGE", "文件大小不能超过 20MB");
        if (tasks == null || repository == null || profile == null || embeddingModel == null || objectStore == null) {
            throw new KbException(503, "UPLOAD_UNAVAILABLE", "当前环境未启用资料库、嵌入模型或对象存储");
        }
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        String safeName = baseName(fileName);
        if (safeName.isBlank()) safeName = "upload.txt";
        String extension = validateUploadFile(safeName, bytes);
        String fileHash = CorpusFiles.hash(bytes);
        String rawPath;
        try {
            rawPath = objectStore.putRaw(bytes, false);
        } catch (IOException e) {
            throw new KbException(502, "STORAGE_FAILED", "保存原始文件失败，请稍后重试");
        }
        var queued = tasks.enqueueUpload(kbId, safeName, cleanTitle(titleHint), fileHash, rawPath, objectStore.location());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", queued.documentId().toString());
        result.put("taskId", queued.taskId() == null ? null : queued.taskId().toString());
        result.put("kbId", kbId.toString());
        result.put("title", queued.title());
        result.put("status", queued.status());
        result.put("duplicate", queued.duplicate());
        result.put("fileName", safeName);
        result.put("extension", extension);
        return result;
    }

    public Map<String, Object> reparse(KbAccessService.Caller caller, UUID kbId, UUID documentId) throws SQLException {
        if (tasks == null) throw new KbException(503, "UPLOAD_UNAVAILABLE", "当前环境未启用文档任务服务");
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        var queued = tasks.enqueueReparse(kbId, documentId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", queued.documentId().toString());
        result.put("taskId", queued.taskId() == null ? null : queued.taskId().toString());
        result.put("status", queued.status());
        result.put("duplicate", queued.duplicate());
        result.put("title", queued.title());
        return result;
    }

    public Map<String, Object> cancel(KbAccessService.Caller caller, UUID kbId, UUID documentId) throws SQLException {
        if (tasks == null) throw new KbException(503, "UPLOAD_UNAVAILABLE", "当前环境未启用文档任务服务");
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        boolean cancelled = tasks.cancel(kbId, documentId);
        if (!cancelled) throw KbException.conflict("NOT_CANCELLABLE", "仅待处理或处理中的文档可以取消");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", documentId.toString());
        result.put("status", "CANCELLED");
        return result;
    }

    public Map<String, Object> deleteDocument(KbAccessService.Caller caller, UUID kbId, UUID documentId) throws SQLException {
        if (tasks == null) throw new KbException(503, "UPLOAD_UNAVAILABLE", "当前环境未启用文档任务服务");
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        List<String> rawPaths = tasks.deleteDocument(kbId, documentId);
        deleteRawObjects(rawPaths);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        result.put("documentId", documentId.toString());
        return result;
    }

    public Map<String, Object> batch(KbAccessService.Caller caller, UUID kbId, String action, List<UUID> documentIds)
            throws SQLException {
        if (tasks == null) throw new KbException(503, "UPLOAD_UNAVAILABLE", "当前环境未启用文档任务服务");
        if (documentIds == null || documentIds.isEmpty()) throw KbException.badRequest("EMPTY_SELECTION", "请选择要操作的文档");
        if (documentIds.size() > 100) throw KbException.badRequest("TOO_MANY_DOCUMENTS", "单次最多操作 100 个文档");
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("delete", "reparse", "cancel").contains(normalized)) {
            throw KbException.badRequest("INVALID_ACTION", "批量操作仅支持 delete、reparse、cancel");
        }
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        List<Map<String, Object>> succeeded = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        for (UUID documentId : new java.util.LinkedHashSet<>(documentIds)) {
            if (documentId == null) continue;
            try {
                Map<String, Object> item;
                if ("delete".equals(normalized)) {
                    List<String> rawPaths = tasks.deleteDocument(kbId, documentId);
                    deleteRawObjects(rawPaths);
                    item = Map.of("documentId", documentId.toString(), "status", "DELETED");
                } else if ("cancel".equals(normalized)) {
                    if (!tasks.cancel(kbId, documentId)) throw KbException.conflict("NOT_CANCELLABLE", "当前状态不能取消");
                    item = Map.of("documentId", documentId.toString(), "status", "CANCELLED");
                } else {
                    var queued = tasks.enqueueReparse(kbId, documentId);
                    item = Map.of("documentId", documentId.toString(), "status", queued.status(),
                            "taskId", queued.taskId() == null ? "" : queued.taskId().toString());
                }
                succeeded.add(item);
            } catch (KbException e) {
                failed.add(Map.of("documentId", documentId.toString(), "message", e.getMessage() == null ? "操作失败" : e.getMessage()));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("action", normalized);
        result.put("succeeded", succeeded);
        result.put("failed", failed);
        return result;
    }

    private void deleteRawObjects(List<String> rawPaths) {
        if (objectStore == null || rawPaths == null) return;
        for (String rawPath : rawPaths) {
            if (rawPath == null || rawPath.isBlank()) continue;
            try { objectStore.delete(rawPath); }
            catch (IOException | RuntimeException ignored) { /* 对象清理失败不阻塞元数据删除，由存储清理任务兜底 */ }
        }
    }

    /** 上传受理前的快速格式校验，避免明显非法文件进入异步队列。 */
    static String validateUploadFile(String fileName, byte[] bytes) {
        String safeName = baseName(fileName);
        String extension = extensionOf(safeName);
        if (!SUPPORTED_EXTENSIONS.contains(extension)) {
            throw new KbException(415, "UNSUPPORTED_FILE_TYPE", "仅支持 txt、md、docx、pdf 文件");
        }
        if ("pdf".equals(extension)) requireMagic(bytes, "%PDF-".getBytes(StandardCharsets.US_ASCII), "pdf");
        if ("docx".equals(extension)) requireMagic(bytes, new byte[]{'P', 'K', 3, 4}, "docx");
        if ("txt".equals(extension) || "md".equals(extension)) {
            String text = stripControl(decodeText(bytes));
            if (text.isBlank()) throw new KbException(422, "EMPTY_DOCUMENT", "文件没有可提取文本");
        }
        return extension;
    }

    private static Map<String, Object> view(PolicyCorpusRepository.UploadedDocument saved, UUID kbId, String fileName) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", saved.documentId().toString());
        result.put("versionId", saved.versionId().toString());
        result.put("kbId", kbId.toString());
        result.put("title", saved.title());
        result.put("chunks", saved.chunks());
        result.put("duplicate", saved.duplicate());
        result.put("fileName", fileName);
        return result;
    }

    private List<float[]> embed(List<String> texts) {
        try {
            List<float[]> vectors = new ArrayList<>();
            for (int start = 0; start < texts.size(); start += 8) {
                vectors.addAll(embeddingModel.embed(texts.subList(start, Math.min(start + 8, texts.size()))));
            }
            if (vectors.size() != texts.size() || vectors.stream().anyMatch(vector -> vector == null || vector.length == 0)) {
                throw new IllegalStateException("embedding count mismatch");
            }
            return vectors;
        } catch (RuntimeException e) {
            throw new KbException(502, "EMBEDDING_FAILED", "向量化失败，请稍后重试");
        }
    }

    /** 解析上传文件并分块；不访问数据库或模型，便于单测和预览复用。 */
    public static ParsedUpload parse(String fileName, byte[] bytes, String titleHint) {
        String safeName = baseName(fileName);
        String extension = extensionOf(safeName);
        if (!SUPPORTED_EXTENSIONS.contains(extension)) {
            throw new KbException(415, "UNSUPPORTED_FILE_TYPE", "仅支持 txt、md、docx、pdf 文件");
        }
        String hint = cleanTitle(titleHint);
        String defaultTitle = parsedTitle(safeName);
        String title;
        String baseRecipe;
        List<HtmlPolicyParser.Block> rawBlocks;
        switch (extension) {
            case "txt" -> {
                String text = stripControl(decodeText(bytes));
                if (text.isBlank()) throw new KbException(422, "EMPTY_DOCUMENT", "文件没有可提取文本");
                rawBlocks = plainTextBlocks(text);
                baseRecipe = "txt-text";
                title = hint != null ? hint : defaultTitle;
            }
            case "md" -> {
                String text = stripControl(decodeText(bytes));
                if (text.isBlank()) throw new KbException(422, "EMPTY_DOCUMENT", "文件没有可提取文本");
                MdBlocks parsed = markdownBlocks(text);
                rawBlocks = parsed.blocks();
                baseRecipe = "md-markdown";
                title = hint != null ? hint : (parsed.title() != null ? parsed.title() : defaultTitle);
            }
            case "docx" -> {
                requireMagic(bytes, new byte[]{'P', 'K', 3, 4}, "docx");
                ParsedAttachment parsed;
                try {
                    parsed = new DocxAttachmentParser().parse(bytes, safeName);
                } catch (AttachmentParseException | IOException e) {
                    throw new KbException(422, "PARSE_FAILED", e.getMessage() == null ? "Word 解析失败" : e.getMessage());
                }
                rawBlocks = parsed.blocks();
                baseRecipe = parsed.recipe();
                title = hint != null ? hint : cleanTitle(parsed.title());
            }
            case "pdf" -> {
                requireMagic(bytes, "%PDF-".getBytes(StandardCharsets.US_ASCII), "pdf");
                ParsedAttachment parsed;
                try {
                    parsed = new PdfAttachmentParser().parse(bytes, safeName);
                } catch (AttachmentParseException e) {
                    if (e.kind() == AttachmentParseException.Kind.NEEDS_EXTERNAL_PARSE) {
                        throw new KbException(422, "PDF_NEEDS_OCR",
                                "PDF 为扫描件或包含图片页，需要 OCR 解析；用户上传暂不支持扫描件 PDF，请上传文本型 PDF");
                    }
                    throw new KbException(422, "PARSE_FAILED", e.getMessage() == null ? "PDF 解析失败" : e.getMessage());
                } catch (IOException e) {
                    throw new KbException(422, "PARSE_FAILED", "PDF 解析失败");
                }
                rawBlocks = parsed.blocks();
                baseRecipe = parsed.recipe();
                title = hint != null ? hint : cleanTitle(parsed.title());
            }
            default -> throw new KbException(415, "UNSUPPORTED_FILE_TYPE", "仅支持 txt、md、docx、pdf 文件");
        }
        if (title == null || title.isBlank()) title = defaultTitle;
        PolicyChunker.Result chunkResult = PolicyChunker.chunk(rawBlocks, PolicyChunker.Config.defaults());
        List<HtmlPolicyParser.Block> chunks = normalizeChunks(chunkResult.blocks());
        if (chunks.isEmpty()) throw new KbException(422, "EMPTY_DOCUMENT", "文件没有可提取文本");
        String recipe = "upload-" + extension + "-" + baseRecipe + "-" + chunkResult.strategy();
        return new ParsedUpload(title, recipe, extension, chunks);
    }

    private static List<HtmlPolicyParser.Block> normalizeChunks(List<HtmlPolicyParser.Block> blocks) {
        List<HtmlPolicyParser.Block> result = new ArrayList<>();
        for (HtmlPolicyParser.Block block : blocks) {
            if (block == null || block.text() == null || block.text().isBlank()) continue;
            String kind = "TABLE".equalsIgnoreCase(block.kind()) ? "TABLE" : "PARAGRAPH";
            String context = block.context() == null ? "" : block.context();
            String location = block.location() == null || block.location().isBlank() ? "p:" + (result.size() + 1) : block.location();
            result.add(new HtmlPolicyParser.Block("b" + (result.size() + 1), kind, block.text().strip(), location, context));
        }
        return result;
    }

    private record MdBlocks(List<HtmlPolicyParser.Block> blocks, String title) { }

    private static MdBlocks markdownBlocks(String text) {
        List<HtmlPolicyParser.Block> blocks = new ArrayList<>();
        String[] lines = text.split("\\R", -1);
        StringBuilder paragraph = new StringBuilder();
        int paragraphLine = 1;
        StringBuilder table = new StringBuilder();
        int tableLine = 1;
        boolean inFence = false;
        StringBuilder fence = new StringBuilder();
        int fenceLine = 1;
        String title = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();
            if (trimmed.startsWith("```")) {
                if (inFence) {
                    appendBlock(blocks, "PARAGRAPH", fence.toString(), "l:" + fenceLine);
                    fence.setLength(0);
                    inFence = false;
                } else {
                    flushParagraph(blocks, paragraph, paragraphLine);
                    flushTable(blocks, table, tableLine);
                    inFence = true;
                    fenceLine = i + 1;
                }
                continue;
            }
            if (inFence) {
                if (fence.length() > 0) fence.append('\n');
                fence.append(line);
                continue;
            }
            if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
                flushParagraph(blocks, paragraph, paragraphLine);
                if (table.length() == 0) tableLine = i + 1;
                if (table.length() > 0) table.append('\n');
                table.append(trimmed);
                continue;
            }
            flushTable(blocks, table, tableLine);
            java.util.regex.Matcher heading = java.util.regex.Pattern.compile("^(#{1,6})\\s+(.+)$").matcher(trimmed);
            if (heading.matches()) {
                flushParagraph(blocks, paragraph, paragraphLine);
                if (title == null && heading.group(1).length() == 1) title = cleanTitle(heading.group(2));
                appendBlock(blocks, "HEADING", heading.group(0), "l:" + (i + 1));
                continue;
            }
            if (trimmed.isEmpty()) {
                flushParagraph(blocks, paragraph, paragraphLine);
                continue;
            }
            if (paragraph.length() == 0) paragraphLine = i + 1;
            if (paragraph.length() > 0) paragraph.append('\n');
            paragraph.append(line);
        }
        if (inFence && fence.length() > 0) appendBlock(blocks, "PARAGRAPH", fence.toString(), "l:" + fenceLine);
        flushParagraph(blocks, paragraph, paragraphLine);
        flushTable(blocks, table, tableLine);
        return new MdBlocks(blocks, title);
    }

    private static void flushParagraph(List<HtmlPolicyParser.Block> blocks, StringBuilder paragraph, int line) {
        if (paragraph.length() == 0) return;
        appendBlock(blocks, "PARAGRAPH", paragraph.toString(), "l:" + line);
        paragraph.setLength(0);
    }

    private static void flushTable(List<HtmlPolicyParser.Block> blocks, StringBuilder table, int line) {
        if (table.length() == 0) return;
        appendBlock(blocks, "TABLE", table.toString(), "l:" + line);
        table.setLength(0);
    }

    private static List<HtmlPolicyParser.Block> plainTextBlocks(String text) {
        List<HtmlPolicyParser.Block> blocks = new ArrayList<>();
        String[] lines = text.split("\\R", -1);
        StringBuilder paragraph = new StringBuilder();
        int paragraphLine = 1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                flushParagraph(blocks, paragraph, paragraphLine);
                continue;
            }
            if (paragraph.length() == 0) paragraphLine = i + 1;
            if (paragraph.length() > 0) paragraph.append('\n');
            paragraph.append(line);
        }
        flushParagraph(blocks, paragraph, paragraphLine);
        return blocks;
    }

    private static void appendBlock(List<HtmlPolicyParser.Block> blocks, String kind, String text, String location) {
        String value = text == null ? "" : text.strip();
        if (value.isEmpty()) return;
        String id = "b" + (blocks.size() + 1);
        if (value.length() > 4000) {
            for (int offset = 0; offset < value.length(); offset += 4000) {
                String part = value.substring(offset, Math.min(value.length(), offset + 4000)).strip();
                if (!part.isEmpty()) blocks.add(new HtmlPolicyParser.Block("b" + (blocks.size() + 1), kind, part,
                        location + (offset == 0 ? "" : "；字符" + offset), ""));
            }
        } else {
            blocks.add(new HtmlPolicyParser.Block(id, kind, value, location, ""));
        }
    }

    private static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        try {
            if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xef && (bytes[1] & 0xff) == 0xbb && (bytes[2] & 0xff) == 0xbf) {
                return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
            }
            if (bytes.length >= 2 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xfe) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
            }
            if (bytes.length >= 2 && (bytes[0] & 0xff) == 0xfe && (bytes[1] & 0xff) == 0xff) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
            }
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("GB18030"));
        }
    }

    private static String stripControl(String text) {
        if (text == null) return "";
        if (text.indexOf('\u0000') >= 0) throw new KbException(422, "INVALID_FILE_CONTENT", "文本文件包含二进制内容");
        return text.replace("\r\n", "\n").replace('\r', '\n').replace("\uFEFF", "").strip();
    }

    private static void requireMagic(byte[] bytes, byte[] magic, String type) {
        if (bytes.length < magic.length) throw new KbException(422, "INVALID_FILE_CONTENT", "文件内容与 ." + type + " 格式不匹配");
        for (int i = 0; i < magic.length; i++) {
            if (bytes[i] != magic[i]) throw new KbException(422, "INVALID_FILE_CONTENT", "文件内容与 ." + type + " 格式不匹配");
        }
    }

    private static String cleanTitle(String value) {
        if (value == null) return null;
        String clean = value.strip();
        if (clean.isEmpty()) return null;
        return clean.length() > MAX_TITLE_LENGTH ? clean.substring(0, MAX_TITLE_LENGTH) : clean;
    }

    private static String baseName(String fileName) {
        String value = fileName == null ? "" : fileName.replace('\\', '/').strip();
        int slash = value.lastIndexOf('/');
        if (slash >= 0) value = value.substring(slash + 1);
        return value.length() > 255 ? value.substring(value.length() - 255) : value;
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String parsedTitle(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        return cleanTitle(base) == null ? "未命名资料" : cleanTitle(base);
    }
}
