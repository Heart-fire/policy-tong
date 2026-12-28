-- 新增站点：北京个人服务（栏目页 + banshi 指南查询接口）
INSERT INTO policy_crawl.crawl_site (site_code, source_id, site_type, name, home_url, list_url)
VALUES ('bjpersonal', 'beijing-personal-service', '市级', '北京个人服务',
        'https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html',
        'https://banshi.beijing.gov.cn/subject/minshengfuwu/minshengfuwu.html')
ON CONFLICT (site_code) DO NOTHING;
