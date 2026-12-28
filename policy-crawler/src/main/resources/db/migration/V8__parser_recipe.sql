-- 解析配方版本：站点解析器版本化，支持站点改版后的追溯与回归
ALTER TABLE policy_crawl.crawl_guide
    ADD COLUMN IF NOT EXISTS parser_recipe TEXT;
