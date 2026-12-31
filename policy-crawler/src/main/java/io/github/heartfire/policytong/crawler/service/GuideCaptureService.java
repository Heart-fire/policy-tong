package io.github.heartfire.policytong.crawler.service;

import io.github.heartfire.policytong.crawler.manifest.CaptureManifestV2;
import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.transfer.StreamingAttachmentDownloader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 保存详情产物，统一执行附件传输并组装清单。 */
@Service
public class GuideCaptureService {
    private static final Logger log = LoggerFactory.getLogger(GuideCaptureService.class);
    private final CrawlArtifacts artifacts;

    public GuideCaptureService(CrawlArtifacts artifacts) {
        this.artifacts = artifacts;
    }

    public record CapturedGuide(CaptureManifestV2.Entry entry, Map<String, String> attachmentErrors) { }

    public CapturedGuide capture(SiteAdapter adapter, SiteAdapter.IndexItem item, String batchId)
            throws IOException, InterruptedException {
        var captured = adapter.crawlGuide(item);
        var rawPage = artifacts.putRawPage(captured.response().body());
        var normalized = artifacts.putNormalizedHtml(adapter.sourceId(), batchId, captured.fileStem(),
                captured.normalizedHtml().getBytes(StandardCharsets.UTF_8));
        var settings = adapter.attachmentSettings();
        List<CaptureManifestV2.Link> links = new ArrayList<>();
        Map<String, String> placeholders = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        for (var candidate : captured.attachments().stream().limit(settings.maxPerPage()).toList()) {
            var result = StreamingAttachmentDownloader.download(settings.transport(), artifacts, candidate.url(),
                    settings.maxBytes(), settings.retryIntervalMs());
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("附件传输被中断");
            if (result.success()) {
                placeholders.put(candidate.url(), result.placeholder());
                log.info("【附件上传】item={} type={} bytes={} key={}", item.externalId(),
                        candidate.relationHint(), result.rawBytes(), result.rawKey());
            } else {
                errors.put(candidate.id(), result.errorType());
                log.warn("【附件失败】item={} type={} url={} error={}", item.externalId(),
                        candidate.relationHint(), candidate.url(), result.errorMessage());
            }
            links.add(new CaptureManifestV2.Link(candidate.id(), result.placeholder(), candidate.name(),
                    candidate.url(), candidate.finalUrl(), candidate.relationHint(), result.contentType(),
                    result.status(), result.rawKey(), result.rawSha256(), result.rawBytes(),
                    result.downloadedAt() == null ? null : result.downloadedAt().toString(), result.errorMessage()));
        }
        if (captured.attachments().size() > links.size()) {
            log.warn("【附件数量超限】item={} limit={} total={}", item.externalId(),
                    settings.maxPerPage(), captured.attachments().size());
        }
        var markdown = artifacts.putMarkdown(adapter.sourceId(), batchId, captured.fileStem(),
                captured.renderMarkdown().apply(placeholders).getBytes(StandardCharsets.UTF_8));
        var metadata = captured.metadata();
        var entry = new CaptureManifestV2.Entry(CaptureManifestV2.SCHEMA_VERSION, adapter.sourceId(), batchId,
                item.externalId(), item.url(), item.url(), OffsetDateTime.now().toString(),
                captured.response().status(), captured.response().contentType(), metadata.title(),
                metadata.documentNo(), metadata.issuingOrgans(), metadata.category(), metadata.source(),
                metadata.writtenTime(), metadata.publishTime(), metadata.implementationDate(), metadata.abolitionDate(),
                metadata.validityRaw(), metadata.validityStatus(), metadata.region(), metadata.documentSpecies(),
                metadata.contentMd5(), new CaptureManifestV2.RawPage(rawPage.key(), rawPage.sha256(), rawPage.size()),
                new CaptureManifestV2.StoredRef(normalized.key(), normalized.sha256()),
                new CaptureManifestV2.StoredRef(markdown.key(), markdown.sha256()), List.copyOf(links), metadata.extra());
        return new CapturedGuide(entry, Map.copyOf(errors));
    }
}
