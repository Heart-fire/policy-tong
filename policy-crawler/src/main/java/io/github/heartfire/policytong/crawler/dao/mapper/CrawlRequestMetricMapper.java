package io.github.heartfire.policytong.crawler.dao.mapper;

import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface CrawlRequestMetricMapper {
    int insertBatch(@Param("list") List<CrawlModels.RequestMetric> list);
}
