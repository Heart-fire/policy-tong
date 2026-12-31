package io.github.heartfire.policytong.policy.config;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import io.github.heartfire.policytong.config.ChatModelProperties;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import io.github.heartfire.policytong.policy.model.PolicyModelRouter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatModelRegistryTest {
    @Test void classifiesStreamingUpstreamFailuresForFailover() {
        assertTrue(PolicyModelRouter.retryable(WebClientResponseException.create(503, "Service Unavailable", null, null, null)));
        assertTrue(PolicyModelRouter.retryable(WebClientResponseException.create(429, "Too Many Requests", null, null, null)));
        assertFalse(PolicyModelRouter.retryable(WebClientResponseException.create(400, "Bad Request", null, null, null)));
    }

    private static ChatModelProperties.Model model(String id) {
        var m = new ChatModelProperties.Model(); m.setId(id); m.setLabel(id); return m;
    }
    private static ChatModelProperties.Provider provider(String id, String label, String route, String... models) {
        var p = new ChatModelProperties.Provider();
        p.setId(id); p.setLabel(label); p.setRoute(route);
        for (String m : models) p.getModels().add(model(m));
        return p;
    }
    private static ChatModelProperties props() {
        var props = new ChatModelProperties();
        props.setDefaultModel("deepseek-flash");
        props.setProviders(List.of(
                provider("qwen", "通义千问", "dashscope", "qwen3.8-max", "qwen3.8-flash", "qwen3.7-flash", "qwen3.7-plus", "qwen3.7-max"),
                provider("deepseek", "DeepSeek", "deepseek", "deepseek-flash")));
        return props;
    }
    private static ChatModelRegistry registry(ChatModel dash, ChatModel deep) {
        return new ChatModelRegistry(props(), Map.of("dashscope", dash, "deepseek", deep));
    }

    @Test void listsConfiguredProvidersAndDefaultsToDeepSeekFlash() {
        ChatModel dash = mock(ChatModel.class), deep = mock(ChatModel.class);
        when(dash.getDefaultOptions()).thenReturn(new DashScopeChatOptions());
        when(deep.getDefaultOptions()).thenReturn(new DeepSeekChatOptions());
        var view = registry(dash, deep).view();
        assertEquals("deepseek-flash", view.defaultModel());
        assertEquals(List.of("qwen", "deepseek"), view.providers().stream().map(ChatModelRegistry.ProviderView::id).toList());
        assertEquals(List.of("qwen3.8-max", "qwen3.8-flash", "qwen3.7-flash", "qwen3.7-plus", "qwen3.7-max"),
                view.providers().getFirst().models().stream().map(ChatModelRegistry.ModelOption::id).toList());
        assertEquals(List.of("deepseek-flash"), view.providers().get(1).models().stream().map(ChatModelRegistry.ModelOption::id).toList());
    }

    @Test void resolvesModelIdAndCopiesOptionsWithoutMutatingSharedDefaults() {
        var dashDefaults = new DashScopeChatOptions(); dashDefaults.setModel("qwen-base"); dashDefaults.setMultiModel(true);
        var deepDefaults = new DeepSeekChatOptions(); deepDefaults.setModel("deepseek-chat");
        ChatModel dash = mock(ChatModel.class), deep = mock(ChatModel.class);
        when(dash.getDefaultOptions()).thenReturn(dashDefaults);
        when(deep.getDefaultOptions()).thenReturn(deepDefaults);
        var registry = registry(dash, deep);

        var defaultResolution = registry.resolve(null);
        assertEquals("deepseek-flash", defaultResolution.id());
        assertSame(deep, defaultResolution.chatModel());
        assertInstanceOf(DeepSeekChatOptions.class, defaultResolution.options());
        assertEquals("deepseek-flash", ((DeepSeekChatOptions) defaultResolution.options()).getModel());
        assertEquals("deepseek-chat", deepDefaults.getModel());

        var qwen = registry.resolve("qwen3.8-flash");
        assertEquals("qwen3.8-flash", qwen.id());
        assertSame(dash, qwen.chatModel());
        var dashOptions = (DashScopeChatOptions) qwen.options();
        assertEquals("qwen3.8-flash", dashOptions.getModel());
        assertTrue(dashOptions.getMultiModel());
        assertEquals("qwen-base", dashDefaults.getModel());
    }

    @Test void keepsLegacyProviderAliasesAndRejectsUnknownModels() {
        ChatModel dash = mock(ChatModel.class), deep = mock(ChatModel.class);
        when(dash.getDefaultOptions()).thenReturn(new DashScopeChatOptions());
        when(deep.getDefaultOptions()).thenReturn(new DeepSeekChatOptions());
        var registry = registry(dash, deep);
        assertEquals("deepseek-flash", registry.resolve("deepseek").id());
        assertEquals("qwen3.8-max", registry.resolve("dashscope").id());
        var error = assertThrows(IllegalArgumentException.class, () -> registry.resolve("not-a-model"));
        assertTrue(error.getMessage().contains("所选模型不存在"));
    }

    @Test void rejectsInvalidConfigurationAtStartup() {
        var props = props(); props.setDefaultModel("missing-model");
        assertThrows(IllegalStateException.class, () -> new ChatModelRegistry(props,
                Map.of("dashscope", mock(ChatModel.class), "deepseek", mock(ChatModel.class))));
        var duplicate = props(); duplicate.setDefaultModel("deepseek-flash");
        duplicate.getProviders().get(1).getModels().add(model("qwen3.8-max"));
        assertThrows(IllegalStateException.class, () -> new ChatModelRegistry(duplicate,
                Map.of("dashscope", mock(ChatModel.class), "deepseek", mock(ChatModel.class))));
    }
}
