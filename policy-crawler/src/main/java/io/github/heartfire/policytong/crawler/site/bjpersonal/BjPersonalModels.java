package io.github.heartfire.policytong.crawler.site.bjpersonal;

import java.util.List;
import java.util.Map;

/** 北京个人服务站点解析模型。 */
public final class BjPersonalModels {
    private BjPersonalModels() { }

    /** 栏目页中的一条事项；directUrl 非空表示「一件事」专题直达入口。 */
    public record SubjectItem(String category, String title, String taskName, String systemId, String directUrl) {
        public boolean direct() {
            return directUrl != null && !directUrl.isBlank();
        }
    }

    /** 指南页面中的附件链接（流程图、样表等）。 */
    public record AttachmentRef(String id, String name, String url, String relationHint) { }

    /** 单篇指南解析结果：同时产出 Markdown 与规范化 HTML，供抓取侧保存与主应用解析。 */
    public record ParsedGuide(String title, String source, String markdown, String normalizedHtml,
                              List<AttachmentRef> attachments, Map<String, Object> metadata) { }
}
