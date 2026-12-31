package io.github.heartfire.policytong.crawler.cli;

import io.github.heartfire.policytong.crawler.PolicyCrawlerApplication;
import io.github.heartfire.policytong.crawler.service.CrawlPipeline;
import io.github.heartfire.policytong.crawler.service.CrawlRunService;
import io.github.heartfire.policytong.crawler.service.command.CollectorCommandService;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.LocalDate;

/**
 * 抓取模块 CLI：与 Web 管理页共用 CrawlRunService。
 * 用法：migrate | run --site bjpolicy --limit 100 [--batch-id xxx] | resume --run-id <id> |
 * status --run-id <id> | stop --run-id <id> | list [--site bjpolicy]
 */
public final class PolicyCrawlerCli {
    private PolicyCrawlerCli() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("用法：migrate | run --site bjpolicy --limit 100 [--batch-id <id>] | resume --run-id <uuid> | status --run-id <uuid> | stop --run-id <uuid> | list [--site <siteCode>]");
            return;
        }
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(PolicyCrawlerApplication.class)
                .web(WebApplicationType.NONE).logStartupInfo(false).run()) {
            CrawlRunService service = context.getBean(CrawlRunService.class);
            CrawlPipeline pipeline = context.getBean(CrawlPipeline.class);
            CollectorCommandService commands = context.getBean(CollectorCommandService.class);
            switch (args[0]) {
                case "run" -> {
                    String site = commands.resolveSite(option(args, "--site"));
                    String limitText = option(args, "--limit");
                    int limit = limitText == null ? 100 : Integer.parseInt(limitText);
                    String batchId = option(args, "--batch-id");
                    String dateFrom = option(args, "--date-from");
                    String dateTo = option(args, "--date-to");
                    var result = pipeline.run(new CrawlRunService.StartRunRequest(site, batchId, "MANUAL", limit,
                            dateFrom == null ? null : LocalDate.parse(dateFrom),
                            dateTo == null ? null : LocalDate.parse(dateTo), "cli"));
                    System.out.println(view(result));
                }
                case "resume" -> {
                    Long runId = requireRunId(service, commands, args);
                    System.out.println(view(pipeline.resume(runId)));
                }
                case "migrate" -> System.out.println("policy_crawl Flyway 迁移已应用（应用启动时自动执行）");
                case "status" -> {
                    Long runId = requireRunId(service, commands, args);
                    var run = service.findRun(runId).orElseThrow(() -> new IllegalArgumentException("任务不存在：" + runId));
                    System.out.println("runId=" + run.id() + " site=" + run.siteCode() + " batch=" + run.batchId()
                            + " stage=" + run.stage() + " status=" + run.status()
                            + " root=" + run.rootCount() + " index=" + run.indexCount()
                            + " guide=" + run.guideCount() + " success=" + run.successCount()
                            + " failed=" + run.failedCount() + " skipped=" + run.skippedCount()
                            + " attachments=" + run.attachmentCount());
                }
                case "stop" -> {
                    Long runId = requireRunId(service, commands, args);
                    System.out.println("stopRequested=" + service.requestStop(runId));
                }
                case "list" -> {
                    String site = option(args, "--site");
                    for (var run : service.listRuns(site, null, 50, 0)) {
                        System.out.println(run.id() + " | " + run.siteCode() + " | " + run.batchId() + " | "
                                + run.stage() + " | " + run.status() + " | " + run.createdAt());
                    }
                }
                default -> throw new IllegalArgumentException("命令不存在或尚未在本批次接入：" + args[0]);
            }
        }
    }

    private static String view(CrawlPipeline.CrawlResult result) {
        return "runId=" + result.runId() + " status=" + result.status() + " total=" + result.total()
                + " success=" + result.success() + " failed=" + result.failed()
                + " attachments=" + result.attachments()
                + (result.manifestKey() == null ? "" : " manifest=" + result.manifestKey())
                + (result.message() == null || result.message().isBlank() ? "" : " message=" + result.message());
    }

    private static Long requireRunId(CrawlRunService service, CollectorCommandService commands, String[] args) {
        String value = option(args, "--id");
        if (value == null) value = option(args, "--run-id");
        if (value != null) return Long.parseLong(value);
        String batchId = option(args, "--batch-id");
        if (batchId != null && !batchId.isBlank()) {
            String resolvedSite = commands.resolveSite(option(args, "--site"));
            return service.findRunBySiteAndBatch(resolvedSite, batchId)
                    .orElseThrow(() -> new IllegalArgumentException("未找到批次：" + resolvedSite + "/" + batchId)).id();
        }
        throw new IllegalArgumentException("缺少任务编号：--id <数字> 或 --batch-id <批次号>");
    }

    private static String option(String[] args, String name) {
        for (int i = 1; i < args.length; i++) {
            if (name.equals(args[i]) && i + 1 < args.length) return args[i + 1];
            if (args[i].startsWith(name + "=")) return args[i].substring(name.length() + 1);
        }
        return null;
    }
}
