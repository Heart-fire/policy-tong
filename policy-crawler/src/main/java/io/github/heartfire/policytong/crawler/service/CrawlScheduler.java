package io.github.heartfire.policytong.crawler.service;

import io.github.heartfire.policytong.crawler.site.SiteAdapter;
import io.github.heartfire.policytong.crawler.site.SiteAdapterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

/** 定时全量抓取：每 30 秒检查一次配置，每天到达执行时间后触发一次。 */
@Component
public class CrawlScheduler {
    private static final Logger log = LoggerFactory.getLogger(CrawlScheduler.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ScheduleConfigService schedule;
    private final CollectorAdminService admin;
    private final SiteAdapterRegistry adapters;

    public CrawlScheduler(ScheduleConfigService schedule, CollectorAdminService admin, SiteAdapterRegistry adapters) {
        this.schedule = schedule;
        this.admin = admin;
        this.adapters = adapters;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 15_000)
    public void tick() {
        try {
            var config = schedule.current();
            if (!config.scheduledEnabled()) return;
            LocalDateTime now = LocalDateTime.now(ZONE);
            var today = now.toLocalDate();
            if (config.lastScheduledDate() != null && !config.lastScheduledDate().isBefore(today)) return;
            LocalTime target = LocalTime.parse(config.scheduleTime());
            if (now.toLocalTime().isBefore(target)) return;

            int limit = config.fullCrawlPages() * ScheduleConfigService.PAGE_SIZE;
            try {
                String site = adapters.supports("bjpolicy") ? "bjpolicy"
                        : adapters.all().stream().findFirst().map(SiteAdapter::siteCode).orElse("bjpolicy");
                var run = admin.startScheduled(site, limit);
                Long runId = run.get("id") instanceof Number n ? n.longValue() : null;
                schedule.markScheduled(today, runId);
                log.info("【定时抓取】已触发 runId={} limit={}", runId, limit);
            } catch (IllegalStateException busy) {
                // 同站点已有运行中任务：不记录本次日期，30 秒后重试，避免当天整次丢失
                log.warn("【定时抓取】暂未触发：{}", busy.getMessage());
            } catch (Exception e) {
                log.error("【定时抓取】触发失败，今日不再重试", e);
                schedule.markScheduled(today, null);
            }
        } catch (Exception e) {
            log.error("【定时抓取】调度检查异常", e);
        }
    }
}
