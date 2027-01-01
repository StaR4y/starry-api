package tech.starryapi.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tech.starryapi.model.DefaultModelCatalogProvider;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.proxy.ProxyFacade.ResponseMode;
import tech.starryapi.proxy.ProxyFacade.UpstreamRoute;

class ProxyRouteResolverTest {

    private final ProxyRouteResolver routes = new ProxyRouteResolver(new DefaultModelCatalogProvider(), () -> null);

    @Test
    void gptModelsTakeTheOpenAiRoute() {
        assertThat(routes.routeFor("gpt-5.4", ResponseMode.OPENAI_CHAT)).isEqualTo(UpstreamRoute.OPENAI);
        assertThat(routes.routeFor("openai/gpt-5.4", ResponseMode.ANTHROPIC_MESSAGES)).isEqualTo(UpstreamRoute.OPENAI);
    }

    @Test
    void claudeOnMessagesTakesAnthropicAndOtherwiseKiro() {
        assertThat(routes.routeFor("claude-sonnet-4.5", ResponseMode.ANTHROPIC_MESSAGES)).isEqualTo(UpstreamRoute.ANTHROPIC);
        assertThat(routes.routeFor("claude-sonnet-4.5", ResponseMode.OPENAI_CHAT)).isEqualTo(UpstreamRoute.KIRO);
    }

    @Test
    void deepSeekModelsAreRecognizedOnTheOpenAiRoute() {
        assertThat(routes.isDeepSeekRouteModel(UpstreamRoute.OPENAI, "deepseek-chat")).isTrue();
        assertThat(routes.isDeepSeekRouteModel(UpstreamRoute.OPENAI, "gpt-5.4")).isFalse();
        assertThat(routes.isOpenAiCompatibleModel("glm-4.5")).isTrue();
    }

    @Test
    void pluginModelsAlwaysTakeTheOpenAiRoute() {
        PluginVendorRouting plugins = new PluginVendorRouting(null, null) {
            @Override
            public Optional<String> vendorOf(String model) {
                return "workbuddy/demo".equals(model) ? Optional.of("WorkBuddy") : Optional.empty();
            }
        };
        ProxyRouteResolver pluginRoutes = new ProxyRouteResolver(emptyCatalog(), () -> plugins);

        assertThat(pluginRoutes.routeFor("workbuddy/demo", ResponseMode.OPENAI_CHAT)).isEqualTo(UpstreamRoute.OPENAI);
        assertThat(pluginRoutes.pluginVendorOf("workbuddy/demo")).contains("WorkBuddy");
    }

    private static ModelCatalogProvider emptyCatalog() {
        return new ModelCatalogProvider() {
            @Override
            public List<ModelDtos.ModelSpec> models() {
                return List.of();
            }

            @Override
            public Optional<String> targetFor(String modelId) {
                return Optional.empty();
            }
        };
    }
}
