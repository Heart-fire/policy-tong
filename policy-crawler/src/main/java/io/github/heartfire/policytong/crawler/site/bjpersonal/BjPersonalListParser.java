package io.github.heartfire.policytong.crawler.site.bjpersonal;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.List;

/** 解析北京个人服务栏目页：8 个分类下的 li.item-link，区分普通弹框项与「一件事」直达项。 */
public final class BjPersonalListParser {
    public List<BjPersonalModels.SubjectItem> parse(String html) {
        Document doc = Jsoup.parse(html == null ? "" : html);
        List<BjPersonalModels.SubjectItem> items = new ArrayList<>();
        for (Element box : doc.select("div.bs-box")) {
            Element catEl = box.selectFirst("h1 span");
            String category = catEl == null ? "" : catEl.text().trim();
            if (category.isEmpty()) {
                Element h1 = box.selectFirst("h1");
                if (h1 != null) category = h1.text().trim();
            }
            for (Element li : box.select("li.item-link")) {
                String title = li.attr("title").trim();
                if (title.isEmpty()) title = li.text().trim();
                if (title.isEmpty()) continue;
                String taskName = li.attr("taskName").trim();
                if (taskName.isEmpty()) taskName = title;
                String directUrl = li.attr("hre").trim();
                if (directUrl.isEmpty() && li.classNames().contains("direct-link")) directUrl = "";
                items.add(new BjPersonalModels.SubjectItem(category, title, taskName,
                        li.attr("systemid").trim(), directUrl));
            }
        }
        return items;
    }

    public List<BjPersonalModels.SubjectItem> filterCategory(List<BjPersonalModels.SubjectItem> items,
                                                             List<String> categories) {
        if (categories == null || categories.isEmpty()) return items;
        List<BjPersonalModels.SubjectItem> result = new ArrayList<>();
        for (var item : items) {
            if (categories.contains(item.category())) result.add(item);
        }
        return result;
    }
}
