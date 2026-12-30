package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.kb.KbScope;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PolicyAgentEngineTest {
    private static final ToolContext CONTEXT = new ToolContext(KbScope.defaultPolicy(), LocalDate.of(2026, 12, 23), "问题", null);

    private static final class ScriptedModel implements ChatModel {
        final ArrayDeque<ChatResponse> responses = new ArrayDeque<>();
        final List<Prompt> prompts = new ArrayList<>();
        ScriptedModel(Object... scripts) {
            for (Object script : scripts) {
                if (script instanceof String text) responses.add(response(new AssistantMessage(text)));
                else if (script instanceof AssistantMessage message) responses.add(response(message));
            }
        }
        static ChatResponse response(AssistantMessage message) { return new ChatResponse(List.of(new Generation(message))); }
        static AssistantMessage toolCall(String id, String name, String args) {
            return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, args))).build();
        }
        @Override public ChatResponse call(Prompt request) {
            prompts.add(request);
            return responses.isEmpty() ? response(new AssistantMessage("{}")) : responses.removeFirst();
        }
        @Override public Flux<ChatResponse> stream(Prompt request) { return Flux.just(response(new AssistantMessage("final"))); }
    }

    private static AgentTool echoTool(String name, AtomicInteger calls, String docId) {
        return new AgentTool() {
            @Override public String name() { return name; }
            @Override public String description() { return "测试工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                calls.incrementAndGet();
                return ToolResult.ok("结果：" + args.path("query").asText(),
                        List.of(new Document(docId, "政策正文 " + docId, Map.of("title", "测试政策"))),
                        Map.of("kind", "search_knowledge", "count", 1));
            }
        };
    }

    @Test void executesToolAndFeedsResultBackToModel() {
        var calls = new AtomicInteger();
        var registry = new ToolRegistry(List.of(echoTool("search_knowledge", calls, "chunk-1")));
        var model = new ScriptedModel(ScriptedModel.toolCall("call-1", "search_knowledge", "{\"query\":\"社保补贴\"}"), "证据足够");
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统提示", "问题", List.<Message>of(), model, null, registry, CONTEXT).collectList().block();
        assertNotNull(events);
        assertEquals(1, calls.get());
        var starts = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolStart).map(e -> (PolicyAgentEngine.ToolStart) e).toList();
        var ends = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolEnd).map(e -> (PolicyAgentEngine.ToolEnd) e).toList();
        assertEquals(1, starts.size());
        assertEquals(starts.getFirst().step().id(), ends.getFirst().step().id());
        assertEquals("COMPLETED", ends.getFirst().step().status());
        assertEquals("search_knowledge", ends.getFirst().step().details().get("kind"));
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals(1, finished.documents().size());
        assertEquals(1, finished.stats().rounds());
        assertEquals("natural_stop", finished.stats().stopReason());
        var second = model.prompts.get(1);
        assertTrue(second.getInstructions().stream().anyMatch(m -> m instanceof ToolResponseMessage msg
                && msg.getResponses().getFirst().responseData().contains("结果：社保补贴")));
        var options = (ToolCallingChatOptions) second.getOptions();
        assertFalse(options.getInternalToolExecutionEnabled());
        assertEquals(1, options.getToolCallbacks().size());
    }

    @Test void emitsThinkingStepWhenModelProvidesPlanTextWithToolCalls() {
        var calls = new AtomicInteger();
        var planCall = AssistantMessage.builder().content("先检索海淀区补贴原文核对材料。")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "search_knowledge", "{\"query\":\"海淀补贴\"}")))
                .build();
        var model = new ScriptedModel(planCall, "证据足够");
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(echoTool("search_knowledge", calls, "doc-1"))), CONTEXT)
                .collectList().block();
        var thoughts = events.stream().filter(e -> e instanceof PolicyAgentEngine.ThinkingStep)
                .map(e -> ((PolicyAgentEngine.ThinkingStep) e).step()).toList();
        assertEquals(1, thoughts.size());
        assertEquals("agent-thought", thoughts.getFirst().name());
        assertTrue(thoughts.getFirst().outputSummary().contains("先检索海淀区补贴原文"));
    }

    @Test void toolFailureIsReturnedToModelAndLoopContinues() {
        AtomicInteger calls = new AtomicInteger();
        AgentTool failing = new AgentTool() {
            @Override public String name() { return "web_fetch"; }
            @Override public String description() { return "失败工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                calls.incrementAndGet();
                throw new IllegalStateException("页面 404");
            }
        };
        var model = new ScriptedModel(
                ScriptedModel.toolCall("call-1", "web_fetch", "{\"url\":\"https://example.com\"}"),
                ScriptedModel.toolCall("call-2", "web_fetch", "{\"url\":\"https://example.com/ok\"}"), "结束");
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null, new ToolRegistry(List.of(failing)), CONTEXT).collectList().block();
        var ends = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolEnd).map(e -> (PolicyAgentEngine.ToolEnd) e).toList();
        assertEquals(2, ends.size());
        assertEquals("FAILED", ends.getFirst().step().status());
        assertEquals(2, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals(2, finished.stats().failedToolCalls());
        assertTrue(model.prompts.get(1).getInstructions().stream().anyMatch(m -> m instanceof ToolResponseMessage msg
                && msg.getResponses().getFirst().responseData().contains("工具执行失败：页面 404")));
    }

    @Test void duplicateToolCallIsRejectedWithoutReExecution() {
        var calls = new AtomicInteger();
        var model = new ScriptedModel(
                ScriptedModel.toolCall("call-1", "search_knowledge", "{\"query\":\"同一问题\"}"),
                ScriptedModel.toolCall("call-2", "search_knowledge", "{\"query\":\"同一问题\"}"), "结束");
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(echoTool("search_knowledge", calls, "c1"))), CONTEXT).collectList().block();
        assertEquals(1, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals(2, finished.stats().toolCalls());
        assertEquals(1, finished.stats().duplicateCalls());
        assertEquals(1, finished.stats().failedToolCalls());
        assertTrue(model.prompts.get(2).getInstructions().stream().anyMatch(m -> m instanceof ToolResponseMessage msg
                && msg.getResponses().getFirst().responseData().contains("已调用过")));
    }

    @Test void stopsAtMaxIterationsAndKeepsCollectedEvidence() {
        var calls = new AtomicInteger();
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"q2\"}"),
                ScriptedModel.toolCall("c3", "search_knowledge", "{\"query\":\"q3\"}"));
        var config = new AgentConfig(2, 10_000, 10_000, 4_000, 4, 2);
        var events = new PolicyAgentEngine(config)
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(echoTool("search_knowledge", calls, "c1"))), CONTEXT).collectList().block();
        assertEquals(2, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals("max_iterations", finished.stats().stopReason());
        assertEquals(2, finished.stats().rounds());
        assertEquals(1, finished.documents().size());
    }

    @Test void readOnlyToolsRunInParallelWithinRound() {
        var latch = new CountDownLatch(2);
        var model = new ScriptedModel(
                AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("c1", "function", "search_knowledge", "{\"query\":\"a\"}"),
                        new AssistantMessage.ToolCall("c2", "function", "read_document_chunk", "{\"chunkId\":\"b\"}")
                )).build(), "结束");
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(parallelTool("search_knowledge", latch), parallelTool("read_document_chunk", latch))),
                        CONTEXT).collectList().block();
        var ends = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolEnd).map(e -> (PolicyAgentEngine.ToolEnd) e).toList();
        assertEquals(2, ends.size());
        assertTrue(ends.stream().allMatch(e -> e.success()));
    }

    @Test void stopsAfterTwoRoundsWithoutNewEvidence() {
        var calls = new AtomicInteger();
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"q2\"}"),
                ScriptedModel.toolCall("c3", "search_knowledge", "{\"query\":\"q3\"}"));
        // echoTool 始终返回同一个文档 id，后两轮没有新增证据。
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(echoTool("search_knowledge", calls, "same-doc"))), CONTEXT)
                .collectList().block();
        // 第 1 轮新增证据算进展，第 2、3 轮连续没有新增后停止。
        assertEquals(3, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals("no_new_evidence", finished.stats().stopReason());
        assertEquals(3, finished.stats().rounds());
    }

    @Test void stopsWhenToolBudgetIsExhausted() {
        var calls = new AtomicInteger();
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"q2\"}"),
                ScriptedModel.toolCall("c3", "search_knowledge", "{\"query\":\"q3\"}"));
        var config = new AgentConfig(6, 10_000, 10_000, 4_000, 4, 2, 2, 60_000, 2);
        final int[] docSeq = {0};
        AgentTool uniqueTool = new AgentTool() {
            @Override public String name() { return "search_knowledge"; }
            @Override public String description() { return "测试工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(ToolContext ctx, com.fasterxml.jackson.databind.JsonNode args) {
                calls.incrementAndGet();
                return ToolResult.ok("ok", List.of(Document.builder().id("doc-" + (++docSeq[0])).text("证据").build()));
            }
        };
        var events = new PolicyAgentEngine(config)
                .run("系统", "问题", List.of(), model, null, new ToolRegistry(List.of(uniqueTool)), CONTEXT)
                .collectList().block();
        assertEquals(2, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals("tool_budget", finished.stats().stopReason());
        assertEquals(2, finished.stats().toolCalls());
    }

    @Test void stopsWhenEvidenceGapsAreCovered() {
        var calls = new AtomicInteger();
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"q2\"}"));
        EvidenceGapPolicy policy = new EvidenceGapPolicy() {
            @Override public int gapCount() { return 1; }
            @Override public int coveredGaps(List<Document> documents) {
                return documents.stream().anyMatch(d -> "same-doc".equals(d.getId())) ? 1 : 0;
            }
        };
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(echoTool("search_knowledge", calls, "same-doc"))), CONTEXT, policy)
                .collectList().block();
        assertEquals(1, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals("evidence_complete", finished.stats().stopReason());
        assertEquals(1, finished.stats().rounds());
    }

    @Test void gapPolicyAllowsSwitchingToWebSearchAfterEmptyKnowledgeRounds() {
        var kbCalls = new AtomicInteger();
        var webCalls = new AtomicInteger();
        AgentTool emptyKnowledge = new AgentTool() {
            @Override public String name() { return "search_knowledge"; }
            @Override public String description() { return "空知识库检索"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                kbCalls.incrementAndGet();
                return ToolResult.ok("未检索到政策片段。", List.of());
            }
        };
        AgentTool webSearch = new AgentTool() {
            @Override public String name() { return "web_search"; }
            @Override public String description() { return "联网搜索"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                webCalls.incrementAndGet();
                return ToolResult.ok("找到官方指南",
                        List.of(Document.builder().id("web-doc").text("申请材料：身份证").build()));
            }
        };
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"q2\"}"),
                ScriptedModel.toolCall("c3", "web_search", "{\"query\":\"西湖区 灵活就业 补贴 材料\"}"),
                "结束");
        EvidenceGapPolicy policy = new EvidenceGapPolicy() {
            @Override public int gapCount() { return 1; }
            @Override public int coveredGaps(List<Document> documents) {
                return documents.stream().anyMatch(d -> "web-doc".equals(d.getId())) ? 1 : 0;
            }
        };
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(emptyKnowledge, webSearch)), CONTEXT, policy)
                .collectList().block();
        assertEquals(2, kbCalls.get());
        assertEquals(1, webCalls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertTrue(finished.stats() != null);
        assertEquals("evidence_complete", finished.stats().stopReason());
    }

    @Test void stopsWhenTimeBudgetIsExhausted() {
        var calls = new AtomicInteger();
        final int[] responses = {0};
        ChatModel slowSecond = new ChatModel() {
            @Override public ChatResponse call(Prompt request) {
                responses[0]++;
                if (responses[0] == 1) return ScriptedModel.response(
                        ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"));
                try { Thread.sleep(2_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return ScriptedModel.response(new AssistantMessage("结束"));
            }
            @Override public Flux<ChatResponse> stream(Prompt request) { return Flux.just(call(request)); }
        };
        var config = new AgentConfig(4, 10_000, 10_000, 4_000, 4, 2, 8, 150, 2);
        var events = new PolicyAgentEngine(config)
                .run("系统", "问题", List.of(), slowSecond, null,
                        new ToolRegistry(List.of(echoTool("search_knowledge", calls, "doc-1"))), CONTEXT)
                .collectList().block();
        assertEquals(1, calls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals("time_budget", finished.stats().stopReason());
        assertTrue(finished.stats().degraded());
    }

    private static AgentTool parallelTool(String name, CountDownLatch latch) {
        return new AgentTool() {
            @Override public String name() { return name; }
            @Override public String description() { return "并行工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) throws Exception {
                latch.countDown();
                if (!latch.await(2, TimeUnit.SECONDS)) return ToolResult.fail("未并行执行");
                return ToolResult.ok("ok");
            }
        };
    }

    @Test void readOnlyToolTimeoutAbandonsWithoutInterruptingWorker() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicBoolean completed = new AtomicBoolean();
        AgentTool slowReadOnly = new AgentTool() {
            @Override public String name() { return "search_knowledge"; }
            @Override public String description() { return "慢查询工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public long timeoutMs() { return 100L; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) throws Exception {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                    completed.set(true);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted");
                } finally {
                    finished.countDown();
                }
                return ToolResult.ok("late", List.of(), Map.of());
            }
        };
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q\"}"), "结束");
        var config = new AgentConfig(2, 2_000, 5_000, 8_000, 2, 0, 4, 5_000, 1);
        var events = new PolicyAgentEngine(config)
                .run("系统", "问题", List.of(), model, null,
                        new ToolRegistry(List.of(slowReadOnly)), CONTEXT)
                .collectList().block();
        assertTrue(started.await(1, TimeUnit.SECONDS));
        var ends = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolEnd)
                .map(e -> (PolicyAgentEngine.ToolEnd) e).toList();
        assertEquals(1, ends.size());
        assertEquals("FAILED", ends.getFirst().step().status());
        assertTrue(ends.getFirst().step().outputSummary().contains("工具执行超时"));
        assertFalse(interrupted.get(), "只读工具超时不应中断仍在执行 JDBC/HTTP 的线程");
        release.countDown();
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        assertTrue(completed.get());
        assertFalse(interrupted.get());
    }

    private static AgentTool digestTool(String name, AtomicInteger calls, String chunkPrefix) {
        return new AgentTool() {
            @Override public String name() { return name; }
            @Override public String description() { return "返回结构化摘要的工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                int seq = calls.incrementAndGet();
                String query = args.path("query").asText();
                String full = "完整原文-" + query + "：" + "政策正文内容".repeat(800);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("chunkId", chunkPrefix + "-" + seq);
                item.put("documentId", "doc-" + chunkPrefix);
                item.put("title", "测试政策文件");
                item.put("location", "第" + seq + "条");
                item.put("region", "海淀区");
                item.put("validityStatus", "VALID");
                item.put("snippet", "摘要：" + query + " 需提交身份证。");
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("kind", "search_knowledge");
                details.put("query", query);
                details.put("count", 1);
                details.put("items", List.of(item));
                return ToolResult.ok(full, List.of(Document.builder().id(chunkPrefix + "-" + seq).text(full)
                        .metadata(Map.of("title", "测试政策文件")).build()), details);
            }
        };
    }

    private static List<ToolResponseMessage> toolMessages(Prompt prompt) {
        return prompt.getInstructions().stream().filter(m -> m instanceof ToolResponseMessage)
                .map(m -> (ToolResponseMessage) m).toList();
    }

    @Test void toolResultsReplayAsDigestWithHandlesWhileEvidencePoolKeepsFullText() {
        var calls = new AtomicInteger();
        var tool = digestTool("search_knowledge", calls, "chunk");
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q1\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"q2\"}"),
                "结束");
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null, new ToolRegistry(List.of(tool)), CONTEXT)
                .collectList().block();
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals(2, finished.documents().size());

        List<ToolResponseMessage> round1 = toolMessages(model.prompts.get(1));
        assertEquals(1, round1.size());
        String firstReply = round1.getFirst().getResponses().getFirst().responseData();
        assertTrue(firstReply.contains("chunkId=chunk-1"), "工具结果回放为带句柄的摘要");
        assertTrue(firstReply.contains("需提交身份证"));
        assertFalse(firstReply.contains("政策正文内容政策正文内容"), "完整正文不在多轮上下文中重复发送");
        assertEquals("c1", round1.getFirst().getResponses().getFirst().id(), "工具响应保持与调用 id 一一配对");

        List<ToolResponseMessage> round2 = toolMessages(model.prompts.get(2));
        assertEquals(2, round2.size());
        String latest = round2.get(1).getResponses().getFirst().responseData();
        assertTrue(latest.contains("chunkId=chunk-2"));
        assertFalse(latest.contains("政策正文内容政策正文内容"));
        assertTrue(finished.documents().getFirst().getText().contains("完整原文-q1"),
                "证据池保留完整原文，不受消息压缩影响");
        var ends = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolEnd)
                .map(e -> (PolicyAgentEngine.ToolEnd) e).toList();
        assertTrue(ends.stream().allMatch(PolicyAgentEngine.ToolEnd::success));
    }

    @Test void sourcePlanFirstRoundUsesDigestInUserMessageInsteadOfJson() {
        var webCalls = new AtomicInteger();
        String page = "完整网页正文-首轮：" + "网页内容".repeat(1000);
        AgentTool webSearch = new AgentTool() {
            @Override public String name() { return "web_search"; }
            @Override public String description() { return "联网搜索"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                webCalls.incrementAndGet();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", 1);
                row.put("title", "官方办事指南");
                row.put("url", "https://www.beijing.gov.cn/a.html");
                row.put("site", "首都之窗");
                row.put("publishedAt", "2026-01-05");
                row.put("summary", "首轮摘要：需提交身份证。");
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("kind", "web_search");
                details.put("query", "q1");
                details.put("count", 1);
                details.put("items", List.of(row));
                return ToolResult.ok(page, List.of(Document.builder().id("web-1").text(page)
                        .metadata(Map.of("title", "官方办事指南")).build()), details);
            }
        };
        var kbCalls = new AtomicInteger();
        AgentTool knowledge = digestTool("search_knowledge", kbCalls, "kb");
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"q2\"}"),
                "结束");
        var sourcePlan = new PolicyAgentEngine.SourcePlan("web_search", "q1", "q1", docs -> false);
        var events = new PolicyAgentEngine(AgentConfig.defaults())
                .run("系统", "问题", List.of(), model, null, new ToolRegistry(List.of(webSearch, knowledge)),
                        CONTEXT, null, sourcePlan).collectList().block();
        assertNotNull(events);
        assertEquals(1, webCalls.get());
        assertEquals(1, kbCalls.get());
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertTrue(finished.documents().stream().anyMatch(doc -> page.equals(doc.getText())),
                "首轮抓取的完整正文保留在证据池");

        var firstPrompt = model.prompts.get(0).getInstructions();
        String firstUserText = firstPrompt.stream().filter(m -> m instanceof UserMessage)
                .map(m -> ((UserMessage) m).getText()).findFirst().orElse("");
        assertTrue(firstUserText.contains("https://www.beijing.gov.cn/a.html"));
        assertTrue(firstUserText.contains("首轮摘要"));
        assertFalse(firstUserText.contains("网页内容网页内容网页内容"),
                "服务端首轮查证结果以句柄+摘要进入模型上下文");
        assertTrue(firstPrompt.stream().noneMatch(m -> m instanceof AssistantMessage assistant
                        && assistant.getToolCalls() != null && !assistant.getToolCalls().isEmpty()),
                "不注入没有 reasoning_content 的伪造 assistant tool_calls 消息");

        List<ToolResponseMessage> nextTools = toolMessages(model.prompts.get(1));
        assertEquals(1, nextTools.size());
        String reply = nextTools.getFirst().getResponses().getFirst().responseData();
        assertTrue(reply.contains("chunkId=kb-1"), "模型工具结果也以句柄+摘要回放");
        assertFalse(reply.contains("政策正文内容政策正文内容"));
    }

    @Test void toolOutputsAreCompactedOnlyInPromptCopyWithExplicitMarker() {
        String big = "工具正文".repeat(1_500);
        AgentTool largeTool = new AgentTool() {
            @Override public String name() { return "search_knowledge"; }
            @Override public String description() { return "大输出工具"; }
            @Override public String inputSchema() { return "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}"; }
            @Override public ToolResult execute(ToolContext context, com.fasterxml.jackson.databind.JsonNode args) {
                String query = args.path("query").asText();
                return ToolResult.ok("结果 " + query + "：" + big,
                        List.of(new Document("doc-" + query, "证据 " + query, Map.of("title", "测试政策"))),
                        Map.of("kind", "search_knowledge"));
            }
        };
        var model = new ScriptedModel(
                ScriptedModel.toolCall("c1", "search_knowledge", "{\"query\":\"old\"}"),
                ScriptedModel.toolCall("c2", "search_knowledge", "{\"query\":\"new\"}"), "结束");
        var config = new AgentConfig(4, 10_000, 10_000, 1_200, 2, 0, 4, 5_000, 2);
        var events = new PolicyAgentEngine(config)
                .run("系统", "问题", List.of(), model, null, new ToolRegistry(List.of(largeTool)), CONTEXT)
                .collectList().block();
        assertNotNull(events);
        var finished = (PolicyAgentEngine.Finished) events.getLast();
        assertEquals(2, finished.documents().size(), "裁剪只影响发给模型的副本，不影响证据池文档");
        assertEquals(2, finished.stats().toolCalls());
        var toolMessages = model.prompts.get(2).getInstructions().stream()
                .filter(m -> m instanceof ToolResponseMessage).map(m -> (ToolResponseMessage) m).toList();
        assertEquals(2, toolMessages.size());
        String first = toolMessages.get(0).getResponses().getFirst().responseData();
        String second = toolMessages.get(1).getResponses().getFirst().responseData();
        assertTrue(first.contains("工具结果已压缩"), "超出预算的旧结果应变为显式压缩标记");
        assertFalse(first.contains(big), "旧结果不应完整进入模型上下文");
        assertTrue(second.contains("工具结果预览已省略"), "最新结果应优先获得预算并保留头尾预览");
        assertTrue(second.length() < big.length());
        var ends = events.stream().filter(e -> e instanceof PolicyAgentEngine.ToolEnd)
                .map(e -> (PolicyAgentEngine.ToolEnd) e).toList();
        assertTrue(ends.stream().allMatch(PolicyAgentEngine.ToolEnd::success));
    }
}
