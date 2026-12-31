package io.github.heartfire.policytong.crawler.service.command;

import io.github.heartfire.policytong.crawler.service.CrawlPipeline;
import io.github.heartfire.policytong.crawler.service.CrawlRunService;
import io.github.heartfire.policytong.crawler.service.ScheduleConfigService;
import io.github.heartfire.policytong.crawler.service.VectorTriggerService;
import io.github.heartfire.policytong.crawler.service.query.CollectorQueryService;
import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteAdapterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/** 处理站点配置、抓取任务命令和调度更新。 */
@Service
public class CollectorCommandService {
    private static final Logger log = LoggerFactory.getLogger(CollectorCommandService.class);

    public record StartRequest(String siteCode, Integer limit, String batchId, String triggerType) { }

    private final CrawlRunService runs;
    private final CrawlPipeline pipeline;
    private final ExecutorService executor;
    private final ScheduleConfigService schedule;
    private final VectorTriggerService vectorTrigger;
    private final SiteAdapterRegistry adapters;
    private final JdbcTemplate jdbc;
    private final CollectorQueryService queries;
    private final String defaultSite;

    public CollectorCommandService(CrawlRunService runs, CrawlPipeline pipeline, ExecutorService executor,
                                   ScheduleConfigService schedule, VectorTriggerService vectorTrigger,
                                   SiteAdapterRegistry adapters, JdbcTemplate jdbc, CollectorQueryService queries,
                                   @Value("${crawler.default-site}") String defaultSite) {
        this.runs = runs;
        this.pipeline = pipeline;
        this.executor = executor;
        this.schedule = schedule;
        this.vectorTrigger = vectorTrigger;
        this.adapters = adapters;
        this.jdbc = jdbc;
        this.queries = queries;
        this.defaultSite = defaultSite;
    }

    /** 新增站点：持久化到 crawl_site；是否支持自动抓取由适配器注册表决定。 */
    public Map<String, Object> createSite(Map<String, Object> body) {
        if (body == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点信息不能为空");
        String siteCode = str(body.get("siteCode"));
        String name = str(body.get("name"));
        if (!siteCode.matches("[A-Za-z0-9_-]{1,64}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点编码需为 1-64 位字母、数字、下划线或中划线");
        if (name.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点名称不能为空");
        if (name.length() > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点名称不能超过 100 字符");
        String sourceId = str(body.get("sourceId"));
        if (sourceId.isBlank()) sourceId = adapters.find(siteCode).map(SiteAdapter::sourceId).orElse(siteCode);
        if (!sourceId.matches("[A-Za-z0-9_-]{1,100}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据源标识格式无效");
        String siteType = str(body.get("siteType"));
        if (siteType.isBlank()) siteType = "市级";
        String homeUrl = validateHttpUrl(str(body.get("homeUrl")), "官网地址", true);
        String listUrl = validateHttpUrl(str(body.get("listUrl")), "列表接口地址", true);
        try {
            Integer exists = jdbc.queryForObject("SELECT count(*) FROM policy_crawl.crawl_site WHERE site_code=?",
                    Integer.class, siteCode);
            if (exists != null && exists > 0)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "站点编码已存在：" + siteCode);
            jdbc.update("""
                    INSERT INTO policy_crawl.crawl_site(site_code, source_id, site_type, name, home_url, list_url)
                    VALUES(?,?,?,?,?,?)
                    """, siteCode, sourceId, siteType, name, homeUrl, listUrl);
        } catch (ResponseStatusException e) { throw e;
        } catch (RuntimeException e) { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "新增站点失败"); }
        return queries.siteDetail(siteCode);
    }

    /** 编辑站点：可修改名称、类型、官网地址、数据源标识；站点编码与列表接口地址不可改。 */
    public Map<String, Object> updateSite(String siteCode, Map<String, Object> body) {
        var existing = queries.requireSite(siteCode);
        if (body == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点信息不能为空");
        String name = body.containsKey("name") ? str(body.get("name")) : existing.name();
        if (name.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点名称不能为空");
        if (name.length() > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "站点名称不能超过 100 字符");
        String sourceId = body.containsKey("sourceId") ? str(body.get("sourceId")) : existing.sourceId();
        if (sourceId.isBlank()) sourceId = existing.sourceId();
        if (!sourceId.matches("[A-Za-z0-9_-]{1,100}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据源标识格式无效");
        String siteType = body.containsKey("siteType") ? str(body.get("siteType")) : existing.siteType();
        if (siteType.isBlank()) siteType = existing.siteType().isBlank() ? "市级" : existing.siteType();
        String homeUrl = body.containsKey("homeUrl")
                ? validateHttpUrl(str(body.get("homeUrl")), "官网地址", true) : existing.homeUrl();
        String listUrl = body.containsKey("listUrl")
                ? validateHttpUrl(str(body.get("listUrl")), "列表接口地址", true) : existing.listUrl();
        try {
            jdbc.update("""
                    UPDATE policy_crawl.crawl_site
                    SET name=?, site_type=?, home_url=?, list_url=?, source_id=?, updated_at=clock_timestamp()
                    WHERE site_code=?
                    """, name, siteType, homeUrl, listUrl, sourceId, siteCode);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存站点信息失败");
        }
        return queries.siteDetail(siteCode);
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String validateHttpUrl(String value, String label, boolean allowBlank) {
        if (value == null || value.isBlank()) {
            if (allowBlank) return "";
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "不能为空");
        }
        try {
            java.net.URI uri = java.net.URI.create(value.trim());
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null) return uri.toString();
        } catch (IllegalArgumentException ignored) { }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "需为 http/https 地址");
    }

    public String resolveSite(String siteCode) {
        if (siteCode != null && !siteCode.isBlank()) return siteCode.strip();
        if (adapters.supports(defaultSite)) return defaultSite;
        return adapters.all().stream().findFirst().map(SiteAdapter::siteCode).orElse(defaultSite);
    }

    public Map<String, Object> start(StartRequest request) {
        return queries.runDetail(startRun(request));
    }

    private Long startRun(StartRequest request) {
        String site = resolveSite(request.siteCode());
        if (!adapters.supports(site)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前仅支持站点：" + adapters.all().stream()
                    .map(SiteAdapter::siteCode).toList());
        }
        int limit = request.limit() == null ? 100 : request.limit();
        if (limit < 1 || limit > 10_000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit 需为 1 至 10000");
        String batchId = request.batchId() == null ? null : request.batchId().strip();
        String trigger = request.triggerType() == null || request.triggerType().isBlank() ? "API" : request.triggerType();
        var created = runs.start(new CrawlRunService.StartRunRequest(site, batchId, trigger, limit, null, null, "web"));
        Long runId = created.id();
        if ("PENDING".equals(created.status())) {
            submit(runId, false);
        }
        return runId;
    }

    /** 定时任务触发全量抓取入口：trigger_type 固定为 SCHEDULE。 */
    public Long startScheduled(int limit) {
        return startRun(new StartRequest(null, limit, null, "SCHEDULE"));
    }

    public Map<String, Object> updateSchedule(ScheduleConfigService.UpdateRequest request) {
        return schedule.toView(schedule.update(request));
    }

    /** 手动触发向量更新：仅已完成批次可触发，异步调用主应用入库接口。 */
    public Map<String, Object> triggerVector(String siteCode, Long id) {
        queries.requireSite(siteCode);
        var run = runs.findRun(id).filter(item -> siteCode.equals(item.siteCode()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取批次不存在"));
        vectorTrigger.triggerManual(run);
        return queries.batchDetail(siteCode, id);
    }

    public Map<String, Object> stop(Long id) {
        runs.findRun(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取任务不存在"));
        if (!runs.requestStop(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取任务不存在");
        return queries.runDetail(id);
    }

    public Map<String, Object> resume(Long id) {
        var run = runs.findRun(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "抓取任务不存在"));
        if ("RUNNING".equals(run.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务正在运行，不能重复续抓");
        }
        if ("SUCCESS".equals(run.status()) && "DONE".equals(run.stage())) {
            return queries.runDetail(id);
        }
        submit(id, true);
        return queries.runDetail(id);
    }

    private void submit(Long runId, boolean resume) {
        try {
            executor.submit(() -> {
                try {
                    if (resume) pipeline.resume(runId);
                    else pipeline.executeRun(runId);
                } catch (Exception e) {
                    log.error("【后台抓取异常】runId={} error={}", runId, e.toString());
                }
            });
        } catch (RejectedExecutionException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "抓取执行器繁忙，请稍后重试");
        }
    }
}
