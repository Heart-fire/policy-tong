package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.rag.QueryRewriter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 外部 MCP 工具结果不得进入政策证据池：不占 [E#] 编号、不占证据预算、引用抽屉不展示原始 JSON。 */
class ExternalToolResultSeparationTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 28);

    private static PolicyEvidenceService service() {
        return new PolicyEvidenceService(mock(VectorStore.class), mock(QueryRewriter.class), 5, 0.6);
    }

    private static Document policyDoc() {
        return Document.builder().id("chunk-policy").text("北京市政务服务中心办公时间为工作日 8:30-17:30。")
                .metadata(Map.of("title", "北京市政务服务场所管理办法", "source_kind", "HTML",
                        "validity_status", "VALID", "region", "北京市")).build();
    }

    private static Document mcpDoc() {
        return Document.builder().id("mcp:1").text("{\"city\":\"北京市\",\"forecasts\":[{\"dayweather\":\"晴\"}]}")
                .metadata(Map.of("title", "外部 MCP 工具：amap-maps / maps_weather", "source_kind", "MCP_TOOL",
                        "mcp_service", "amap-maps", "mcp_tool", "maps_weather",
                        "fetched_at", "2026-12-28T10:35:04Z", "validity_status", "UNKNOWN")).build();
    }

    @Test void mcpOutputsAreSeparatedFromEvidenceAndNotNumberedAsCitations() {
        var bundle = service().assembleAgentEvidence("北京市政务服务中心位置和天气", "北京市政务服务中心位置和天气",
                DAY, List.of(policyDoc(), mcpDoc()), 5, null, new LinkedHashMap<>());
        assertEquals(1, bundle.evidence().size(), "外部 MCP 结果不进入政策证据列表");
        assertEquals("E1", bundle.evidence().getFirst().id());
        assertEquals("北京市政务服务场所管理办法", bundle.evidence().getFirst().title());
        assertEquals(1, bundle.externalResults().size());
        var external = bundle.externalResults().getFirst();
        assertEquals("amap-maps", external.service());
        assertEquals("maps_weather", external.tool());
        assertTrue(external.text().contains("forecasts"));
        assertEquals(1, bundle.diagnostics().get("externalToolResultCount"));

        String context = bundle.context();
        assertTrue(context.contains("【文件】北京市政务服务场所管理办法"));
        assertTrue(context.contains("[E1]"));
        assertTrue(context.contains("【外部工具查询结果（非政策原文，不是检索证据）】"));
        assertTrue(context.contains("[外部工具 amap-maps/maps_weather]"));
        assertTrue(context.contains("不得给它们编造 [E#] 引用编号"));
        assertFalse(context.contains("[E2]"), "外部结果不得获得 E 编号");
        assertTrue(context.indexOf("[外部工具 amap-maps/maps_weather]") > context.indexOf("北京市政务服务场所管理办法"));
        // 外部文本不参与政策证据预算统计
        assertTrue(((Number) bundle.diagnostics().get("evidenceChars")).intValue()
                < policyDoc().getText().length() + mcpDoc().getText().length());
    }

    @Test void externalOnlyResultsStillReachContextWhenNoPolicyEvidence() {
        var bundle = service().assembleAgentEvidence("北京今天天气", "北京今天天气",
                DAY, List.of(mcpDoc()), 5, null, new LinkedHashMap<>());
        assertTrue(bundle.evidence().isEmpty());
        assertEquals(1, bundle.externalResults().size());
        String context = bundle.context();
        assertTrue(context.contains("[外部工具 amap-maps/maps_weather]"));
        assertFalse(context.contains("[E1]"));
    }
}
