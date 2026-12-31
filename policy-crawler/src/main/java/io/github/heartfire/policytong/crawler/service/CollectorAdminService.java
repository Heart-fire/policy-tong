package io.github.heartfire.policytong.crawler.service;

import io.github.heartfire.policytong.crawler.service.command.CollectorCommandService;
import io.github.heartfire.policytong.crawler.service.query.CollectorQueryService;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 采集管理 API 的统一入口。 */
@Service
public class CollectorAdminService {
    public record StartRequest(String siteCode, Integer limit, String batchId, String triggerType) { }

    private final CollectorCommandService commands;
    private final CollectorQueryService queries;

    public CollectorAdminService(CollectorCommandService commands, CollectorQueryService queries) {
        this.commands = commands;
        this.queries = queries;
    }

    public Map<String, Object> start(StartRequest request) {
        return commands.start(new CollectorCommandService.StartRequest(request.siteCode(), request.limit(),
                request.batchId(), request.triggerType()));
    }

    public Map<String, Object> manifest(Long runId) {
        return queries.manifest(runId);
    }

    public List<Map<String, Object>> listSites() {
        return queries.listSites();
    }

    public Map<String, Object> createSite(Map<String, Object> body) {
        return commands.createSite(body);
    }

    public Map<String, Object> updateSite(String siteCode, Map<String, Object> body) {
        return commands.updateSite(siteCode, body);
    }

    public Map<String, Object> siteBatches(String siteCode, int limit, int offset) {
        return queries.siteBatches(siteCode, limit, offset);
    }

    public Map<String, Object> batchDetail(String siteCode, Long id) {
        return queries.batchDetail(siteCode, id);
    }

    public Map<String, Object> siteOverview(String siteCode, int policyLimit, int policyOffset) {
        return queries.siteOverview(siteCode, policyLimit, policyOffset);
    }

    public List<Map<String, Object>> listRuns(String siteCode, String status, int limit, int offset) {
        return queries.listRuns(siteCode, status, limit, offset);
    }

    public Map<String, Object> runDetail(Long id) {
        return queries.runDetail(id);
    }

    public Map<String, Object> scheduleConfig() {
        return queries.scheduleConfig();
    }

    public Map<String, Object> updateSchedule(ScheduleConfigService.UpdateRequest request) {
        return commands.updateSchedule(request);
    }

    public Map<String, Object> triggerVector(String siteCode, Long id) {
        return commands.triggerVector(siteCode, id);
    }

    public Map<String, Object> stop(Long id) {
        return commands.stop(id);
    }

    public Map<String, Object> resume(Long id) {
        return commands.resume(id);
    }

    public Map<String, Object> guidesPage(String siteCode, Long runId, String changeType, String keyword, int limit, int offset) {
        return queries.guidesPage(siteCode, runId, changeType, keyword, limit, offset);
    }

    public Map<String, Object> guideDetail(Long id) {
        return queries.guideDetail(id);
    }

    public List<Map<String, Object>> listErrors(Long runId, String stage, int limit, int offset) {
        return queries.listErrors(runId, stage, limit, offset);
    }

    public byte[] object(String key) {
        return queries.object(key);
    }
}
