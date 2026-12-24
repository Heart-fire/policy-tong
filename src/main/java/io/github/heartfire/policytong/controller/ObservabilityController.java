package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.observability.RunMetricsRecorder;
import io.github.heartfire.policytong.policy.observability.RuntimeObservabilityService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 运行观测统计（需登录）；数据来自 Redis 计数键 policy:metrics:*。 */
@RestController
@RequestMapping("/ai/observability")
public class ObservabilityController {
    private final RunMetricsRecorder metrics;
    private final RuntimeObservabilityService runtime;

    public ObservabilityController(RunMetricsRecorder metrics, RuntimeObservabilityService runtime) {
        this.metrics = metrics;
        this.runtime = runtime;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>(metrics.stats());
        out.put("runtime", runtime.snapshot());
        return out;
    }

    @GetMapping("/runtime")
    public Map<String, Object> runtime() { return runtime.snapshot(); }
}
