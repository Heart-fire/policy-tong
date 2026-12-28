package io.github.heartfire.policytong.crawler.site;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 站点适配器注册表：按 siteCode 分派，新增站点只需注册一个 SiteAdapter Bean。 */
@Component
public class SiteAdapterRegistry {
    private final Map<String, SiteAdapter> adapters;

    public SiteAdapterRegistry(List<SiteAdapter> adapters) {
        Map<String, SiteAdapter> map = new LinkedHashMap<>();
        for (SiteAdapter adapter : adapters) {
            SiteAdapter previous = map.put(adapter.siteCode(), adapter);
            if (previous != null) {
                throw new IllegalStateException("站点适配器重复注册：" + adapter.siteCode());
            }
        }
        this.adapters = Collections.unmodifiableMap(map);
    }

    public SiteAdapter require(String siteCode) {
        SiteAdapter adapter = siteCode == null ? null : adapters.get(siteCode);
        if (adapter == null) {
            throw new IllegalArgumentException("不支持的站点：" + siteCode + "，可用站点：" + adapters.keySet());
        }
        return adapter;
    }

    public Optional<SiteAdapter> find(String siteCode) {
        return siteCode == null ? Optional.empty() : Optional.ofNullable(adapters.get(siteCode));
    }

    public boolean supports(String siteCode) {
        return siteCode != null && adapters.containsKey(siteCode);
    }

    public Collection<SiteAdapter> all() {
        return adapters.values();
    }
}
